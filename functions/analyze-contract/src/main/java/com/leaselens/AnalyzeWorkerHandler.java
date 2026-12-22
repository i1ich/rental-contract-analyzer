package com.leaselens;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leaselens.model.AnalysisResult;
import com.leaselens.service.AnalysisJobStore;
import com.leaselens.service.ContractAnalysisService;
import com.leaselens.service.ExtractTextInvoker;
import com.leaselens.service.FindingNormalizer;
import com.leaselens.service.ExtractTextResult;
import com.leaselens.service.LambdaExtractTextInvoker;
import com.leaselens.service.LicenseStore;
import com.leaselens.service.QuoteVerifier;
import com.leaselens.service.LlmAnalysisService;
import com.leaselens.service.ServiceException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;

/**
 * The actual analysis pipeline, run in the background: fetch extracted text (via the extract-text
 * Lambda), analyze it with an LLM, cache the structured result in DynamoDB keyed by a hash of the
 * contract *text* (not the S3 object key, and not the raw document itself — per the product's
 * privacy design, identical contract text uploaded under any S3 key hits the same cache entry,
 * and this handler stores only the structured analysis result, never the PDF or its text; the
 * transcription of a scan is kept for 48h by extract-text, see PRIV-3 in spec/invariants.md).
 *
 * <p>This code used to run inside {@link AnalyzeContractHandler} on the synchronous request path.
 * It was moved here unchanged in substance because a real analysis takes ~83-92s and API Gateway
 * caps a REST integration at a hard 29s, so every cache-miss request 504'd on the client while
 * this work quietly succeeded server-side. Now {@code POST /analyze} only accepts the job and this
 * handler is invoked asynchronously ({@code InvocationType.EVENT}), reporting progress through
 * {@link AnalysisJobStore} instead of an HTTP response.
 *
 * <p>Invoked Lambda-to-Lambda with {@code {"jobId": "...", "objectKey": "..."}}; it is not exposed
 * through API Gateway and returns nothing meaningful to its caller (an EVENT invocation has no
 * listener). **Every** outcome, success or failure, must therefore be written to the job record —
 * an unrecorded crash would leave a client polling PENDING forever.
 */
public class AnalyzeWorkerHandler implements RequestHandler<Map<String, Object>, String> {

    // Analyses are reusable (the same contract text always yields the same analysis) rather
    // than time-sensitive like a photo listing, so we cache them for a relatively long window.
    private static final int RESULTS_CACHE_TTL_DAYS = 30;

    // Below this length, extracted text is very unlikely to be an actual rental contract
    // (e.g. a mostly-blank page or an unrelated short document) — bail out early with a
    // friendly message rather than sending near-empty input to the LLM.
    private static final int MIN_CONTRACT_TEXT_LENGTH = 200;

    // T13 cost/abuse guard: caps LLM input size regardless of source. A real Uruguayan rental
    // contract with this checklist is a few thousand words; 60,000 chars (~15K tokens) leaves
    // generous headroom for a long contract with attachments while bounding the worst case of a
    // pathological/malicious upload (e.g. a text-layer PDF stuffed with megabytes of embedded
    // text) from blowing up OpenRouter cost. extract-text's own MAX_OCR_PAGES guard covers the
    // scanned-document side of this same concern.
    private static final int MAX_CONTRACT_TEXT_LENGTH = 60_000;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String tableName;
    private final ExtractTextInvoker extractTextInvoker;
    private final DynamoDbClient dynamoDb;
    private final ContractAnalysisService analysisService;
    private final AnalysisJobStore jobStore;
    private final LicenseStore licenseStore;

    /** No-arg constructor used by the Lambda runtime: wires up real AWS clients. */
    public AnalyzeWorkerHandler() {
        this(new LambdaExtractTextInvoker(), DynamoDbClient.create(), new LlmAnalysisService());
    }

    /** Package-private constructor for tests: allows injecting fakes for all AWS-touching seams. */
    AnalyzeWorkerHandler(ExtractTextInvoker extractTextInvoker,
                         DynamoDbClient dynamoDb,
                         ContractAnalysisService analysisService) {
        this.tableName = System.getenv("TABLE_NAME");
        this.extractTextInvoker = extractTextInvoker;
        this.dynamoDb = dynamoDb;
        this.analysisService = analysisService;
        this.jobStore = new AnalysisJobStore(dynamoDb, this.tableName);
        this.licenseStore = new LicenseStore(dynamoDb, this.tableName);
    }

    @Override
    public String handleRequest(Map<String, Object> event, Context context) {
        String jobId = stringField(event, "jobId");
        String objectKey = stringField(event, "objectKey");
        // Present only when the API handler enforced licensing and already validated the key.
        String licenseKey = stringField(event, "licenseKey");

        // Lambda reuses threads across invocations, so never inherit the previous job's id.
        Log.clearCorrelationId();

        if (jobId == null || jobId.isBlank()) {
            // Nothing to report progress against — fail loudly in the logs instead of silently.
            throw new IllegalArgumentException("jobId is required");
        }

        // The same id the API handler stamps its lines with: one analysis is one query.
        Log.setCorrelationId(jobId);
        long startedAt = System.currentTimeMillis();
        String keyPrefix = LicenseStore.keyPrefix(licenseKey);

        // Asynchronous events are delivered at least once. Only the first delivery does the work.
        if (!jobStore.claim(jobId)) {
            Log.warn("duplicate_delivery_ignored", "keyPrefix", keyPrefix);
            return "ignored";
        }
        // Which key asked, and for which model, is what makes a test run on a non-default model
        // attributable. The prefix is the issuing label only — never the secret part of the key.
        String model = null;
        LicenseStore.License license = null;
        if (licenseKey != null) {
            try {
                license = licenseStore.find(licenseKey);
                model = license == null ? null : license.model();
            } catch (Exception e) {
                // A lookup failure must not fail the analysis: fall back to the default model.
                Log.warn("license_model_lookup_failed", "keyPrefix", keyPrefix);
            }
        }
        Log.event("analysis_started", "objectKey", objectKey, "keyPrefix", keyPrefix,
                "model", model == null ? "default" : model);

        try {
            if (objectKey == null || objectKey.isBlank()) {
                Log.warn("analysis_failed", "status", 400, "reason", "objectKey is required",
                        "durationMs", System.currentTimeMillis() - startedAt);
                jobStore.markFailed(jobId, 400, "objectKey is required");
                return "failed";
            }

            // Another job may have taken the last use since this one was accepted. Checking again
            // here costs nothing (the record is already read) and saves a model call nobody can pay for.
            if (license != null && !license.isChargeable()) {
                return refuseLicense(jobId, license, startedAt);
            }

            AnalysisResult result = analyze(objectKey.trim(), model);
            // T18: the one place a license use is spent — after success, never on acceptance or
            // failure, so a model error or timeout costs the user nothing. A cache hit still
            // counts: the user got a result. The charge and the result are one transaction.
            String resultJson = MAPPER.writeValueAsString(result);
            Integer remainingUses = null;
            boolean recorded;
            if (licenseKey == null) {
                recorded = jobStore.markDone(jobId, resultJson);
            } else {
                AnalysisJobStore.Completion completion =
                        jobStore.markDoneAndCharge(jobId, resultJson, licenseStore, licenseKey);
                if (completion.charge() == AnalysisJobStore.Charge.REFUSED) {
                    return refuseLicense(jobId, completion.license(), startedAt);
                }
                recorded = completion.charge() == AnalysisJobStore.Charge.CHARGED;
                remainingUses = recorded ? completion.remainingUses() : null;
            }
            if (!recorded) {
                // The status poll had already given this job up as dead. Nothing was charged, and
                // the analysis is cached, so trying again is quick.
                Log.warn("result_discarded", "reason", "already_settled",
                        "durationMs", System.currentTimeMillis() - startedAt);
                return "ignored";
            }
            // cachedAt is set only when the result came back from the cache (the fresh path
            // explicitly nulls it), so it doubles as the cache-hit flag without new state.
            Log.event("analysis_completed",
                    "durationMs", System.currentTimeMillis() - startedAt,
                    "cacheHit", result.getCachedAt() != null,
                    "keyPrefix", keyPrefix,
                    "licenseRemaining", remainingUses,
                    "findings", result.getFindings() == null ? 0 : result.getFindings().size());
            return "done";
        } catch (UnusableTextException e) {
            Log.warn("analysis_failed", "status", 422, "reason", "unusable_text",
                    "durationMs", System.currentTimeMillis() - startedAt);
            jobStore.markFailed(jobId, 422, e.getMessage());
            return "failed";
        } catch (ServiceException e) {
            // e.getMessage() names providers and Lambdas: for the log, not for the user.
            Log.warn("analysis_failed", "status", 502, "reason", e.getMessage(),
                    "durationMs", System.currentTimeMillis() - startedAt);
            jobStore.markFailed(jobId, 502, "El servicio de análisis no respondió bien. "
                    + "No se descontó ningún uso de tu clave: probá de nuevo en unos minutos.");
            return "failed";
        } catch (Exception e) {
            // Never leak raw contract text into logs or stored error messages: exception class,
            // message and a compacted one-line stack only.
            Log.error("analysis_failed", e, "status", 500,
                    "durationMs", System.currentTimeMillis() - startedAt);
            try {
                jobStore.markFailed(jobId, 500, "Error interno del servidor");
            } catch (Exception storeFailure) {
                // If even recording the failure fails, let Lambda log the original problem —
                // but don't mask it with the secondary one. This line is the one that explains
                // a client stuck polling PENDING forever, so it is worth its own event name.
                Log.error("job_failure_not_recorded", storeFailure);
            }
            return "failed";
        }
    }

    /** Fails the job because its key can't pay for it, saying which of the possible reasons it is. */
    private String refuseLicense(String jobId, LicenseStore.License license, long startedAt) {
        String reason;
        String message;
        if (license == null) {
            reason = "unknown";
            message = "La clave de acceso no es válida.";
        } else if (license.status() == LicenseStore.Status.REVOKED) {
            reason = "revoked";
            message = "Esta clave de acceso ya no está activa.";
        } else {
            reason = "exhausted";
            message = "Esta clave de acceso ya usó todos sus análisis.";
        }
        Log.warn("analysis_failed", "status", 403, "reason", "license_" + reason,
                "durationMs", System.currentTimeMillis() - startedAt);
        jobStore.markFailed(jobId, 403, message);
        return "failed";
    }

    private AnalysisResult analyze(String objectKey, String model) {
        // extract-text already falls back to vision-model OCR (T6) when there's no native text
        // layer, so "text too short" is the single signal here for "couldn't get usable text" —
        // whether that's because it's not a contract, a blank page, or OCR came up empty on a
        // low-quality scan.
        long extractStartedAt = System.currentTimeMillis();
        ExtractTextResult extracted = extractTextInvoker.extractText(objectKey);
        Log.event("text_extracted",
                "durationMs", System.currentTimeMillis() - extractStartedAt,
                "source", extracted.getSource(),
                "pageCount", extracted.getPageCount(),
                "hasTextLayer", extracted.isHasTextLayer(),
                // Length only, never content — the same rule that governs every line in here.
                "textLength", extracted.getText() == null ? 0 : extracted.getText().length());

        String contractText = extracted.getText() == null ? "" : extracted.getText().trim();
        if (contractText.length() < MIN_CONTRACT_TEXT_LENGTH) {
            Log.warn("text_unusable", "textLength", contractText.length(),
                    "minLength", MIN_CONTRACT_TEXT_LENGTH, "source", extracted.getSource());
            throw new UnusableTextException(
                    "No pudimos extraer suficiente texto de este documento (incluso probando "
                            + "reconocimiento óptico para escaneos). Verificá que sea un contrato "
                            + "de alquiler en formato PDF legible.");
        }
        boolean truncated = contractText.length() > MAX_CONTRACT_TEXT_LENGTH;
        if (truncated) {
            // Never log the truncated-off content itself — just the fact and the length.
            Log.warn("text_truncated", "originalLength", contractText.length(),
                    "maxLength", MAX_CONTRACT_TEXT_LENGTH);
            contractText = contractText.substring(0, MAX_CONTRACT_TEXT_LENGTH);
        }

        // A key pinned to a specific model (or a switched default provider) must not be served
        // another model's cached analysis, so it is part of the cache key.
        String namespace = analysisService.cacheNamespace(model);
        String contentHash = sha256Hex(namespace == null ? contractText : namespace + "\n" + contractText);

        long cacheStartedAt = System.currentTimeMillis();
        AnalysisResult cached = loadFromCache(contentHash);
        Log.event("cache_lookup",
                "hit", cached != null,
                "durationMs", System.currentTimeMillis() - cacheStartedAt);
        if (cached != null) {
            // Entries cached before these guards existed go through them too.
            FindingNormalizer.normalize(cached);
            cached.setTruncated(truncated);
            return cached;
        }

        long modelStartedAt = System.currentTimeMillis();
        AnalysisResult result = analysisService.analyze(contractText, model);
        // The dominant cost of a cache miss, and the number the async rewrite exists because of:
        // this is what has to stay well clear of the Lambda timeout.
        Log.event("analysis_model_completed",
                "durationMs", System.currentTimeMillis() - modelStartedAt,
                "textLength", contractText.length(),
                "findings", result.getFindings() == null ? 0 : result.getFindings().size());
        // Before caching: nothing leaves here quoting words the contract doesn't contain.
        QuoteVerifier.Report quotes = QuoteVerifier.verify(contractText, result);
        Log.event("quotes_verified",
                "exact", quotes.exact(), "repaired", quotes.repaired(), "removed", quotes.removed());
        int severitiesReplaced = FindingNormalizer.normalize(result);
        if (severitiesReplaced > 0) {
            Log.warn("severity_replaced", "count", severitiesReplaced);
        }
        result.setTruncated(truncated);
        result.setCachedAt(null);
        saveToCache(contentHash, result);
        return result;
    }

    /** Signals "we couldn't get usable text out of this document" — maps to a 422 for the client. */
    private static class UnusableTextException extends RuntimeException {
        UnusableTextException(String message) {
            super(message);
        }
    }

    private static String stringField(Map<String, Object> event, String name) {
        if (event == null) return null;
        Object value = event.get(name);
        return value instanceof String s ? s : null;
    }

    private AnalysisResult loadFromCache(String contentHash) {
        requireTable();

        var item = dynamoDb.getItem(GetItemRequest.builder()
                        .tableName(tableName)
                        .key(Map.of("contentHash", AttributeValue.builder().s(contentHash).build()))
                        .build())
                .item();

        if (item == null || item.isEmpty()) {
            return null;
        }

        AttributeValue ttlAttr = item.get("ttl");
        AttributeValue resultAttr = item.get("resultJson");
        if (ttlAttr == null || resultAttr == null || resultAttr.s() == null) {
            return null;
        }

        long ttlEpoch = Long.parseLong(ttlAttr.n());
        if (ttlEpoch <= Instant.now().getEpochSecond()) {
            return null;
        }

        try {
            AnalysisResult result = MAPPER.readValue(resultAttr.s(), AnalysisResult.class);
            result.setCachedAt(Instant.now().toString());
            return result;
        } catch (Exception e) {
            throw new RuntimeException("Failed to deserialize cached result", e);
        }
    }

    private void saveToCache(String contentHash, AnalysisResult result) {
        requireTable();

        String resultJson;
        try {
            resultJson = MAPPER.writeValueAsString(result);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize analysis result", e);
        }

        long ttlEpoch = Instant.now().plus(RESULTS_CACHE_TTL_DAYS, ChronoUnit.DAYS).getEpochSecond();

        dynamoDb.putItem(PutItemRequest.builder()
                .tableName(tableName)
                .item(Map.of(
                        "contentHash", AttributeValue.builder().s(contentHash).build(),
                        "ttl", AttributeValue.builder().n(String.valueOf(ttlEpoch)).build(),
                        "resultJson", AttributeValue.builder().s(resultJson).build()))
                .build());
    }

    private void requireTable() {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalStateException("TABLE_NAME environment variable is not set");
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
