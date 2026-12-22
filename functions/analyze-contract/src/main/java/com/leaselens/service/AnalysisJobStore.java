package com.leaselens.service;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks the state of an in-flight analysis so {@code POST /analyze} can answer immediately
 * instead of holding the HTTP connection open for the length of an LLM call.
 *
 * <p>This exists because API Gateway's REST integration timeout is a hard, unconfigurable 29
 * seconds, while a real analysis takes far longer — measured 2026-08-16 in production: ~83-92s on
 * {@code claude-sonnet-5}. Every cache-miss request used to 504 even though the Lambda finished
 * and cached the result seconds later. Swapping models does not fix it: {@code claude-haiku-4.5},
 * the fastest candidate that was quality-tested, still needed 29.5-38.6s and failed the T12 gate
 * on quote fidelity anyway.
 *
 * <p>Shares the {@code leaselens-analyses} DynamoDB table with the final-result cache and
 * extract-text's OCR cache, distinguished by a {@code "job#"}-prefixed partition key — the same
 * convention {@code OcrTextCache} uses for {@code "ocr#"}, and equally collision-free since a raw
 * SHA-256 hex string never starts with {@code "job#"}.
 *
 * <p>A job moves {@code PENDING -> DONE | FAILED} once. Every write after {@link #createPending} is
 * conditional on the record still being {@code PENDING}, so a second delivery of the same event, or
 * a worker that outlived its deadline, can neither overwrite an outcome nor charge a key twice.
 * Spec: {@code spec/invariants.md} (JOB-*, LIC-2, LIC-3), modeled in {@code spec/model/job_license.qnt}.
 */
public class AnalysisJobStore {

    static final String KEY_PREFIX = "job#";

    /**
     * Job records are transient progress state, not the analysis itself — the result is separately
     * cached for 30 days under its content hash. A day is far longer than any client will keep
     * polling and long enough that a user who leaves a tab open over lunch still gets an answer.
     */
    private static final int TTL_HOURS = 24;

    /**
     * A job still {@code PENDING} this long after it was started (or accepted, if it never started)
     * is dead: the worker's Lambda timeout is 300s (LeaseLensApiStack), and a timeout or
     * out-of-memory kill writes nothing.
     */
    static final int STALE_AFTER_SECONDS = 330;

    /** Attempts at {@link #markDoneAndCharge} when other jobs on the same key finish at the same moment. */
    private static final int MAX_CHARGE_ATTEMPTS = 8;

    private static final String PENDING_CONDITION = "jobStatus = :pending";

    public enum Status { PENDING, DONE, FAILED }

    /** How {@link #markDoneAndCharge} ended. */
    public enum Charge {
        /** The result is recorded and one use is spent. */
        CHARGED,
        /** The key can't pay for it any more. Nothing was written; {@link Completion#license} says why. */
        REFUSED,
        /** The job already had an outcome. Nothing was written. */
        ALREADY_SETTLED
    }

    /** {@code license} is the key as last read; {@code null} if it no longer exists. */
    public record Completion(Charge charge, int remainingUses, LicenseStore.License license) {}

    /**
     * Immutable snapshot of a job record as read back from DynamoDB.
     *
     * <p>{@code activeSince} is when the worker started it, or when it was accepted; {@code null} on
     * records written before that was tracked.
     *
     * <p>{@code remainingUses} is the license balance after this job was charged, or {@code null}
     * when no license was involved — carried on the job so the status poll can show it without a
     * second lookup.
     */
    public record Job(Status status, String resultJson, String errorMessage, int errorStatusCode,
                      Integer remainingUses, Instant activeSince) {
        public boolean isPending() {
            return status == Status.PENDING;
        }

        /** Pending for longer than a worker can live: no outcome is coming. */
        public boolean isStale(Instant now) {
            return isPending() && activeSince != null
                    && now.isAfter(activeSince.plusSeconds(STALE_AFTER_SECONDS));
        }
    }

    private final DynamoDbClient dynamoDb;
    private final String tableName;

    public AnalysisJobStore(DynamoDbClient dynamoDb, String tableName) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
    }

    /** Records a newly accepted job so the very first status poll finds something to report. */
    public void createPending(String jobId) {
        requireTable();
        Map<String, AttributeValue> item = item(jobId, Status.PENDING, null, null, 0, null);
        item.put("createdAt", number(Instant.now().getEpochSecond()));
        dynamoDb.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
    }

    /**
     * Takes the job for this worker run. False if it was already taken, already has an outcome or
     * doesn't exist: Lambda delivers asynchronous events at least once, and the second delivery must
     * not pay for a second analysis. Nothing retries a crashed worker, so a claim is never released.
     */
    public boolean claim(String jobId) {
        requireTable();
        try {
            dynamoDb.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(key(jobId))
                    .updateExpression("SET startedAt = :now")
                    .conditionExpression(PENDING_CONDITION + " AND attribute_not_exists(startedAt)")
                    .expressionAttributeValues(Map.of(
                            ":now", number(Instant.now().getEpochSecond()),
                            ":pending", string(Status.PENDING.name())))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException e) {
            return false;
        }
    }

    /**
     * Stores the finished analysis, as already-serialized JSON, when no license is involved. False
     * if the job already had an outcome, which is left alone.
     */
    public boolean markDone(String jobId, String resultJson) {
        return settle(item(jobId, Status.DONE, resultJson, null, 0, null));
    }

    /**
     * Stores the finished analysis and spends one use of {@code licenseKey}, both or neither. Two
     * separate writes would leave a window where a crash keeps the charge and loses the result.
     */
    public Completion markDoneAndCharge(String jobId, String resultJson, LicenseStore licenses, String licenseKey) {
        requireTable();
        for (int attempt = 1; attempt <= MAX_CHARGE_ATTEMPTS; attempt++) {
            LicenseStore.License license = licenses.find(licenseKey);
            if (license == null || !license.isChargeable()) {
                return new Completion(Charge.REFUSED, 0, license);
            }
            int left = license.remainingUses() - 1;
            try {
                dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder().transactItems(
                        TransactWriteItem.builder().put(Put.builder()
                                .tableName(tableName)
                                .item(item(jobId, Status.DONE, resultJson, null, 0, left))
                                .conditionExpression(PENDING_CONDITION)
                                .expressionAttributeValues(Map.of(":pending", string(Status.PENDING.name())))
                                .build()).build(),
                        licenses.spendOne(licenseKey, license.remainingUses())).build());
                return new Completion(Charge.CHARGED, left, license);
            } catch (TransactionCanceledException e) {
                List<CancellationReason> reasons = e.cancellationReasons();
                if (!reasons.isEmpty() && "ConditionalCheckFailed".equals(reasons.get(0).code())) {
                    return new Completion(Charge.ALREADY_SETTLED, 0, license);
                }
                // Another job on this key finished between the read and the write: read it again.
                pause(attempt);
            }
        }
        throw new IllegalStateException("license record is too contended to charge");
    }

    /**
     * Records a terminal failure. {@code statusCode} is the HTTP status the synchronous endpoint
     * would have returned (422 for unusable text, 502 for an upstream LLM error, ...) so the
     * status endpoint can reproduce it and the frontend's existing error handling still applies.
     * {@code message} is shown to the user, so it must never contain contract text or internals.
     * False if the job already had an outcome, which is left alone.
     */
    public boolean markFailed(String jobId, int statusCode, String message) {
        return settle(item(jobId, Status.FAILED, null, message, statusCode, null));
    }

    /** Returns the job, or {@code null} if it does not exist or has expired. */
    public Job get(String jobId) {
        requireTable();
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                        .tableName(tableName)
                        .key(key(jobId))
                        .build())
                .item();

        if (item == null || item.isEmpty()) {
            return null;
        }
        AttributeValue statusAttr = item.get("jobStatus");
        AttributeValue ttlAttr = item.get("ttl");
        if (statusAttr == null || statusAttr.s() == null || ttlAttr == null) {
            return null;
        }
        // DynamoDB's TTL sweeper is best-effort and can lag by hours, so an expired item may still
        // be readable — treat it as gone rather than serving state the user was told had lapsed.
        if (Long.parseLong(ttlAttr.n()) <= Instant.now().getEpochSecond()) {
            return null;
        }

        AttributeValue resultAttr = item.get("resultJson");
        AttributeValue errorAttr = item.get("errorMessage");
        AttributeValue errorCodeAttr = item.get("errorStatusCode");
        AttributeValue remainingAttr = item.get("remainingUses");
        AttributeValue sinceAttr = item.getOrDefault("startedAt", item.get("createdAt"));
        return new Job(
                Status.valueOf(statusAttr.s()),
                resultAttr == null ? null : resultAttr.s(),
                errorAttr == null ? null : errorAttr.s(),
                errorCodeAttr == null ? 0 : Integer.parseInt(errorCodeAttr.n()),
                remainingAttr == null ? null : Integer.valueOf(remainingAttr.n()),
                sinceAttr == null ? null : Instant.ofEpochSecond(Long.parseLong(sinceAttr.n())));
    }

    /** Writes an outcome if the job doesn't have one yet. */
    private boolean settle(Map<String, AttributeValue> item) {
        requireTable();
        try {
            dynamoDb.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression(PENDING_CONDITION)
                    .expressionAttributeValues(Map.of(":pending", string(Status.PENDING.name())))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException e) {
            return false;
        }
    }

    private static Map<String, AttributeValue> item(String jobId, Status status, String resultJson,
                                                    String errorMessage, int errorStatusCode,
                                                    Integer remainingUses) {
        long ttlEpoch = Instant.now().plus(TTL_HOURS, ChronoUnit.HOURS).getEpochSecond();

        Map<String, AttributeValue> item = new HashMap<>(key(jobId));
        item.put("ttl", number(ttlEpoch));
        item.put("jobStatus", string(status.name()));
        if (resultJson != null) {
            item.put("resultJson", string(resultJson));
        }
        if (errorMessage != null) {
            item.put("errorMessage", string(errorMessage));
        }
        if (errorStatusCode > 0) {
            item.put("errorStatusCode", number(errorStatusCode));
        }
        if (remainingUses != null) {
            item.put("remainingUses", number(remainingUses));
        }
        return item;
    }

    private static Map<String, AttributeValue> key(String jobId) {
        return Map.of("contentHash", string(cacheKey(jobId)));
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue number(long value) {
        return AttributeValue.builder().n(String.valueOf(value)).build();
    }

    private static void pause(int attempt) {
        try {
            Thread.sleep(20L * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while charging a license", e);
        }
    }

    private void requireTable() {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalStateException("TABLE_NAME environment variable is not set");
        }
    }

    static String cacheKey(String jobId) {
        return KEY_PREFIX + jobId;
    }
}
