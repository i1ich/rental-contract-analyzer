package com.leaselens;

import software.amazon.awscdk.Duration;
import software.amazon.awscdk.Stack;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.services.apigateway.*;
import software.amazon.awscdk.services.iam.PolicyStatement;
import software.amazon.awscdk.services.lambda.*;
import software.amazon.awscdk.services.lambda.Runtime;
import software.constructs.Construct;

import java.util.List;
import java.util.Map;

/**
 * Exposes the analysis pipeline over HTTP: {@code POST /upload-url} (presigned S3 PUT, T4),
 * {@code POST /analyze} (accept a job, T8/T9), {@code GET /analyze/{jobId}} (poll for the
 * result) and {@code POST /license-status} (remaining uses and expiry of a key).
 *
 * <p>Analysis is asynchronous because it has to be: API Gateway's REST integration timeout is a
 * hard, unconfigurable 29 seconds and a real analysis takes ~83-92s, so the synchronous version of
 * this API returned 504 on every cache miss. Three Lambdas are involved — the public
 * accept/poll handler, the analyze-worker it fires in the background, and extract-text.
 */
public class LeaseLensApiStack extends Stack {

    /**
     * SSM parameter holding the OpenRouter API key. Created OUTSIDE CloudFormation
     * (see docs/DEPLOYMENT.md) as a {@code SecureString}, so CDK never sees or overwrites it.
     * OpenRouter is a single-key router in front of many providers' models (Anthropic, OpenAI,
     * free community models, etc.) — see {@code OpenRouterAnalysisService}.
     */
    private static final String OPENROUTER_API_KEY_PARAM = "/leaselens/openrouter-api-key";

    /** Plain-String SSM parameter for the OpenRouter model id — changeable without redeploying. */
    private static final String OPENROUTER_MODEL_PARAM = "/leaselens/openrouter-model";

    /**
     * Plain-String SSM parameter for the OpenRouter *vision* model id, used by extract-text's
     * T6 OCR fallback ({@code OpenRouterVisionClient}) — independent from {@code
     * OPENROUTER_MODEL_PARAM} since transcription and structured JSON analysis have different
     * cost/quality tradeoffs. Shares the same API key.
     */
    private static final String OPENROUTER_VISION_MODEL_PARAM = "/leaselens/openrouter-vision-model";

    // Switchable LLM provider (docs/LLM_PROVIDERS.md). All created outside CloudFormation and all
    // optional: without them both steps go to OpenRouter.
    private static final String LLM_PROVIDER_PARAM = "/leaselens/llm-provider";
    private static final String LLM_VISION_PROVIDER_PARAM = "/leaselens/llm-vision-provider";
    /** SecureString. */
    private static final String STEPFUN_API_KEY_PARAM = "/leaselens/stepfun-api-key";
    private static final String STEPFUN_BASE_URL_PARAM = "/leaselens/stepfun-base-url";
    private static final String STEPFUN_MODEL_PARAM = "/leaselens/stepfun-model";
    private static final String STEPFUN_VISION_MODEL_PARAM = "/leaselens/stepfun-vision-model";
    private static final String STEPFUN_REASONING_EFFORT_PARAM = "/leaselens/stepfun-reasoning-effort";

    public LeaseLensApiStack(final Construct scope, final String id, final StackProps props,
                              final LeaseLensStorageStack storageStack) {
        super(scope, id, props);

        // Lambda: extract-text — internal only, invoked Lambda-to-Lambda by analyze-contract,
        // never exposed via API Gateway. Timeout/memory sized for the T6 vision-model OCR
        // fallback (PDF page rendering + one OpenRouter HTTP call, itself timed out at 60s
        // client-side), not just the text-layer path.
        Function extractTextFn = Function.Builder.create(this, "ExtractTextFn")
                .functionName("leaselens-extract-text")
                .runtime(Runtime.JAVA_21)
                .handler("com.leaselens.ExtractTextHandler::handleRequest")
                .code(Code.fromAsset("../functions/extract-text/target/extract-text.jar"))
                .memorySize(1536)
                .timeout(Duration.seconds(90))
                .environment(Map.ofEntries(
                        Map.entry("BUCKET_NAME", storageStack.getContractUploadsBucket().getBucketName()),
                        // Shares analyze-contract's DynamoDB table: OcrTextCache stores OCR'd
                        // text keyed by the S3 object's own ETag (an "ocr#"-prefixed partition
                        // key, distinguished from analyze-contract's raw content-hash keys) so a
                        // retry of the exact same upload reuses the same transcription instead
                        // of risking a different one from the non-deterministic vision model.
                        Map.entry("TABLE_NAME", storageStack.getAnalysesTable().getTableName()),
                        // Secret (SecureString) — fetched at runtime via SSM SDK, never in plain env vars.
                        Map.entry("OPENROUTER_API_KEY_PARAM", OPENROUTER_API_KEY_PARAM),
                        // Model config (String) — fetched at runtime so it's changeable without redeploy.
                        Map.entry("OPENROUTER_VISION_MODEL_PARAM", OPENROUTER_VISION_MODEL_PARAM),
                        Map.entry("LLM_VISION_PROVIDER_PARAM", LLM_VISION_PROVIDER_PARAM),
                        Map.entry("STEPFUN_API_KEY_PARAM", STEPFUN_API_KEY_PARAM),
                        Map.entry("STEPFUN_BASE_URL_PARAM", STEPFUN_BASE_URL_PARAM),
                        Map.entry("STEPFUN_VISION_MODEL_PARAM", STEPFUN_VISION_MODEL_PARAM)
                ))
                .build();

        storageStack.getContractUploadsBucket().grantRead(extractTextFn);
        storageStack.getAnalysesTable().grantReadWriteData(extractTextFn);

        // T6: extract-text's OCR fallback (OpenRouterVisionClient) needs to read the OpenRouter
        // API key and vision-model config from SSM — same grant shape as analyze-contract below.
        // No Textract IAM here: Textract has no regional endpoint in sa-east-1, where this stack
        // is deployed, so OCR goes through OpenRouter's vision models instead of an AWS OCR
        // service (see the plan doc's T6 status note for the full rationale).
        String extractTextSsmBase = "arn:aws:ssm:" + getRegion() + ":" + getAccount() + ":parameter";
        extractTextFn.addToRolePolicy(PolicyStatement.Builder.create()
                .actions(List.of("ssm:GetParameter"))
                .resources(List.of(
                        extractTextSsmBase + OPENROUTER_API_KEY_PARAM,
                        extractTextSsmBase + OPENROUTER_VISION_MODEL_PARAM,
                        extractTextSsmBase + LLM_VISION_PROVIDER_PARAM,
                        extractTextSsmBase + STEPFUN_API_KEY_PARAM,
                        extractTextSsmBase + STEPFUN_BASE_URL_PARAM,
                        extractTextSsmBase + STEPFUN_VISION_MODEL_PARAM
                ))
                .build());
        extractTextFn.addToRolePolicy(PolicyStatement.Builder.create()
                .actions(List.of("kms:Decrypt", "kms:GenerateDataKey"))
                .resources(List.of("arn:aws:kms:" + getRegion() + ":" + getAccount() + ":alias/aws/ssm"))
                .build());

        // Lambda: generate-upload-url — public entry point for browsers to get a presigned S3
        // PUT URL (T4), so uploads never proxy bytes through the backend.
        Function generateUploadUrlFn = Function.Builder.create(this, "GenerateUploadUrlFn")
                .functionName("leaselens-generate-upload-url")
                .runtime(Runtime.JAVA_21)
                .handler("com.leaselens.GenerateUploadUrlHandler::handleRequest")
                .code(Code.fromAsset("../functions/generate-upload-url/target/generate-upload-url.jar"))
                .memorySize(512)
                .timeout(Duration.seconds(10))
                .environment(Map.of(
                        "BUCKET_NAME", storageStack.getContractUploadsBucket().getBucketName(),
                        // Same gate as /analyze: no presigned URL without a valid license key and
                        // an accepted disclaimer. Read-only table access (see grant below).
                        "TABLE_NAME", storageStack.getAnalysesTable().getTableName(),
                        "LICENSE_REQUIRED", "true"
                ))
                .build();

        // The presigned URL is signed with this Lambda's own credentials, so S3 checks this
        // grant (not the browser's) when the presigned PUT actually happens.
        storageStack.getContractUploadsBucket().grantPut(generateUploadUrlFn);
        // Only reads license records; the use is charged by the worker, never here.
        storageStack.getAnalysesTable().grantReadData(generateUploadUrlFn);

        // Lambda: analyze-worker — the actual analysis pipeline, never exposed via API Gateway.
        // Invoked asynchronously (InvocationType.EVENT) by the API handler below, which is the
        // whole point: a real analysis takes ~83-92s on the model that passes the T12 quality gate
        // (measured live 2026-08-16), while API Gateway caps a REST integration at a hard,
        // unconfigurable 29s. Running this work behind a job id is the only way to keep it inside
        // the platform's limits — no model is fast enough (the quickest quality-tested candidate,
        // claude-haiku-4.5, still needed 29.5-38.6s and failed the gate on quote fidelity).
        Function analyzeWorkerFn = Function.Builder.create(this, "AnalyzeWorkerFn")
                .functionName("leaselens-analyze-worker")
                .runtime(Runtime.JAVA_21)
                .handler("com.leaselens.AnalyzeWorkerHandler::handleRequest")
                .code(Code.fromAsset("../functions/analyze-contract/target/analyze-contract.jar"))
                .memorySize(512)
                // Covers a full scanned-contract chain: Lambda-to-Lambda call to extract-text
                // (up to its own 90s timeout for the T6 vision-OCR fallback) plus this Lambda's
                // own OpenRouter analysis call (client-side timeout 60s), with headroom. No longer
                // constrained by anything on the HTTP side, since nobody is waiting on the socket.
                .timeout(Duration.seconds(300))
                // An EVENT invocation is retried by Lambda on failure; the worker records its own
                // terminal failures in the job record and returns normally, so a retry here would
                // only ever repeat a genuine crash — and repeating a crashed LLM call costs money.
                .retryAttempts(0)
                .environment(Map.ofEntries(
                        Map.entry("TABLE_NAME", storageStack.getAnalysesTable().getTableName()),
                        Map.entry("EXTRACT_TEXT_FUNCTION_NAME", extractTextFn.getFunctionName()),
                        // Secret (SecureString) — fetched at runtime via SSM SDK, never in plain env vars.
                        Map.entry("OPENROUTER_API_KEY_PARAM", OPENROUTER_API_KEY_PARAM),
                        // Model config (String) — fetched at runtime so it's changeable without redeploy.
                        Map.entry("OPENROUTER_MODEL_PARAM", OPENROUTER_MODEL_PARAM),
                        Map.entry("LLM_PROVIDER_PARAM", LLM_PROVIDER_PARAM),
                        Map.entry("STEPFUN_API_KEY_PARAM", STEPFUN_API_KEY_PARAM),
                        Map.entry("STEPFUN_BASE_URL_PARAM", STEPFUN_BASE_URL_PARAM),
                        Map.entry("STEPFUN_MODEL_PARAM", STEPFUN_MODEL_PARAM),
                        Map.entry("STEPFUN_REASONING_EFFORT_PARAM", STEPFUN_REASONING_EFFORT_PARAM)
                ))
                .build();

        storageStack.getAnalysesTable().grantReadWriteData(analyzeWorkerFn);
        extractTextFn.grantInvoke(analyzeWorkerFn);

        // Allow analyze-worker to read the externally-managed SecureString OpenRouter key and
        // decrypt it, plus the plain-String model config parameter. Note this grant lives only on
        // the worker now — the public-facing Lambda below never calls an LLM, so it has no
        // business holding the API key.
        String ssmBase = "arn:aws:ssm:" + getRegion() + ":" + getAccount() + ":parameter";
        analyzeWorkerFn.addToRolePolicy(PolicyStatement.Builder.create()
                .actions(List.of("ssm:GetParameter"))
                .resources(List.of(
                        ssmBase + OPENROUTER_API_KEY_PARAM,
                        ssmBase + OPENROUTER_MODEL_PARAM,
                        ssmBase + LLM_PROVIDER_PARAM,
                        ssmBase + STEPFUN_API_KEY_PARAM,
                        ssmBase + STEPFUN_BASE_URL_PARAM,
                        ssmBase + STEPFUN_MODEL_PARAM,
                        ssmBase + STEPFUN_REASONING_EFFORT_PARAM
                ))
                .build());
        analyzeWorkerFn.addToRolePolicy(PolicyStatement.Builder.create()
                .actions(List.of("kms:Decrypt", "kms:GenerateDataKey"))
                .resources(List.of("arn:aws:kms:" + getRegion() + ":" + getAccount() + ":alias/aws/ssm"))
                .build());

        // Lambda: analyze-contract — the public entry point. Only accepts jobs and reports their
        // status; it does no analysis itself, so it stays fast and its timeout can be short.
        Function analyzeContractFn = Function.Builder.create(this, "AnalyzeContractFn")
                .functionName("leaselens-analyze-contract")
                .runtime(Runtime.JAVA_21)
                .handler("com.leaselens.AnalyzeContractHandler::handleRequest")
                .code(Code.fromAsset("../functions/analyze-contract/target/analyze-contract.jar"))
                .memorySize(512)
                // A DynamoDB write plus an async Lambda invoke; the only slow part is a Java cold
                // start. Well inside API Gateway's 29s cap, which is the point of the redesign.
                .timeout(Duration.seconds(30))
                .environment(Map.of(
                        "TABLE_NAME", storageStack.getAnalysesTable().getTableName(),
                        "ANALYZE_WORKER_FUNCTION_NAME", analyzeWorkerFn.getFunctionName(),
                        // T18: POST /analyze requires a usage-limited license key (see
                        // scripts/new-license-key.ps1). The worker needs no flag — it charges
                        // whatever key the API handler validated and handed over.
                        "LICENSE_REQUIRED", "true"
                ))
                .build();

        storageStack.getAnalysesTable().grantReadWriteData(analyzeContractFn);
        analyzeWorkerFn.grantInvoke(analyzeContractFn);

        // API Gateway with CORS preflight for the browser PWA.
        RestApi api = RestApi.Builder.create(this, "LeaseLensApi")
                .restApiName("leaselens-api")
                .description("LeaseLens rental contract analyzer REST API")
                .defaultCorsPreflightOptions(CorsOptions.builder()
                        .allowOrigins(Cors.ALL_ORIGINS)
                        // GET is needed for the analysis-status polling route below.
                        .allowMethods(List.of("GET", "POST", "OPTIONS"))
                        .allowHeaders(List.of("Content-Type"))
                        .build())
                // T13 abuse guard: caps request rate across the whole API (both routes share
                // this account-wide-per-stage limit, since there's no auth to throttle per-user
                // by). Sized well above any real single user's usage, but low enough to blunt a
                // scripted flood that would otherwise run up OpenRouter/Lambda cost. 5 req/s
                // sustained, bursts up to 10 -- generous for the "one person, one contract"
                // anonymous-tool usage pattern this product targets.
                .deployOptions(StageOptions.builder()
                        .throttlingRateLimit(5)
                        .throttlingBurstLimit(10)
                        .build())
                .build();

        Resource uploadUrlResource = api.getRoot().addResource("upload-url");
        uploadUrlResource.addMethod("POST", new LambdaIntegration(generateUploadUrlFn));

        // Read-only key balance lookup; served by the analyze-contract Lambda, which already has
        // the table access and LicenseStore.
        api.getRoot().addResource("license-status")
                .addMethod("POST", new LambdaIntegration(analyzeContractFn));

        Resource analyzeResource = api.getRoot().addResource("analyze");
        analyzeResource.addMethod("POST", new LambdaIntegration(analyzeContractFn));
        // Polling route: the client gets a jobId from POST /analyze and reads progress here until
        // the analysis is done. Same Lambda as the POST, so repeated polls reuse a warm execution
        // environment instead of paying a Java cold start each time.
        analyzeResource.addResource("{jobId}")
                .addMethod("GET", new LambdaIntegration(analyzeContractFn));
    }
}
