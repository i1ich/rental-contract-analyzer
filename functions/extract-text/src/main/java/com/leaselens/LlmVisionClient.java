package com.leaselens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.leaselens.llm.LlmProvider;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Transcribes scanned/photographed contract pages via a vision-capable LLM — the replacement for
 * AWS Textract (T6), which has no regional endpoint in {@code sa-east-1}.
 *
 * <p>Platform and model are configuration ({@link LlmProvider}), chosen independently of the
 * analysis step ({@code LLM_VISION_PROVIDER}): transcription and structured JSON analysis have
 * different cost/quality tradeoffs.
 */
public class LlmVisionClient implements VisionTranscriptionClient {

    private static final int MAX_TOKENS = 8000;
    // StepFun's reasoning tokens count against max_tokens.
    private static final int STEPFUN_MAX_TOKENS = 16000;

    private static final String TRANSCRIBE_INSTRUCTION = """
            Transcribí TEXTUALMENTE todo el texto visible en las siguientes imágenes, que son \
            páginas escaneadas o fotografiadas (en orden) de un contrato de alquiler en español. \
            No traduzcas, no resumas, no corrijas errores ni completes texto que no se vea con \
            claridad — si una palabra es realmente ilegible, escribí [ilegible] en su lugar. \
            Respondé ÚNICAMENTE con el texto transcripto de todas las páginas en orden, sin \
            comentarios, encabezados ni marcas de página adicionales.
            """;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Cached per setting name for the lifetime of the execution environment.
    private static final Map<String, String> SETTINGS = new ConcurrentHashMap<>();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    public String transcribe(List<byte[]> pageImagesPng) {
        LlmProvider provider = LlmProvider.parse(
                setting("LLM_VISION_PROVIDER", LlmProvider.OPENROUTER.id()));
        String model = setting(provider.name() + "_VISION_MODEL", provider.defaultVisionModel());
        String baseUrl = setting(provider.name() + "_BASE_URL", provider.defaultBaseUrl());
        String requestBody;
        try {
            requestBody = buildRequestBody(pageImagesPng, provider, model);
        } catch (IOException e) {
            throw new RuntimeException("Failed to build vision request", e);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.replaceAll("/+$", "") + "/chat/completions"))
                .timeout(Duration.ofSeconds(provider.visionTimeoutSeconds()))
                .header("Authorization", "Bearer " + apiKey(provider))
                .header("Content-Type", "application/json")
                // Optional attribution headers used by OpenRouter; harmless if ignored.
                .header("HTTP-Referer", "https://github.com/i1ich/rental-contract-analyzer")
                .header("X-Title", "LeaseLens")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response;
        // Same reasoning as the analysis client: latency and status of the external dependency,
        // so a degradation is distinguishable from a defect in this code.
        long calledAt = System.currentTimeMillis();
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.warn("vision_http_failed", "durationMs", System.currentTimeMillis() - calledAt,
                    "exceptionClass", e.getClass().getName());
            throw new RuntimeException("Vision request failed: " + e.getMessage());
        } catch (IOException e) {
            Log.warn("vision_http_failed", "durationMs", System.currentTimeMillis() - calledAt,
                    "exceptionClass", e.getClass().getName());
            throw new RuntimeException("Vision request failed: " + e.getMessage());
        }

        Log.event("vision_http_completed",
                "status", response.statusCode(),
                "provider", provider.id(),
                "model", model,
                "durationMs", System.currentTimeMillis() - calledAt,
                "pages", pageImagesPng == null ? 0 : pageImagesPng.size(),
                // Body size, never body content: the response is the transcribed contract.
                "responseBytes", response.body() == null ? 0 : response.body().length());

        if (response.statusCode() != 200) {
            // Do not leak image/contract content into error messages/logs — only the status code.
            Log.warn("vision_http_error", "status", response.statusCode());
            throw new RuntimeException("Vision API error: HTTP " + response.statusCode());
        }

        return parseTranscription(response.body());
    }

    /** Builds the OpenAI-compatible multimodal chat-completion request body for the given pages. */
    static String buildRequestBody(List<byte[]> pageImagesPng, LlmProvider provider, String model)
            throws IOException {
        ObjectNode textBlock = MAPPER.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", TRANSCRIBE_INSTRUCTION);

        ArrayNode contentBlocks = MAPPER.createArrayNode();
        contentBlocks.add(textBlock);
        for (byte[] pageImage : pageImagesPng) {
            ObjectNode imageBlock = MAPPER.createObjectNode();
            imageBlock.put("type", "image_url");
            ObjectNode imageUrl = MAPPER.createObjectNode();
            imageUrl.put("url", "data:image/png;base64," + Base64.getEncoder().encodeToString(pageImage));
            // StepFun defaults to "low" detail, which is too coarse to read a page of small print.
            if (provider == LlmProvider.STEPFUN) imageUrl.put("detail", "high");
            imageBlock.set("image_url", imageUrl);
            contentBlocks.add(imageBlock);
        }

        ObjectNode userMessage = MAPPER.createObjectNode();
        userMessage.put("role", "user");
        userMessage.set("content", contentBlocks);

        ArrayNode messages = MAPPER.createArrayNode();
        messages.add(userMessage);

        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", provider == LlmProvider.STEPFUN ? STEPFUN_MAX_TOKENS : MAX_TOKENS);
        if (provider == LlmProvider.STEPFUN) body.put("reasoning_effort", "low");
        // Transcription should be as deterministic as possible: analyze-contract caches by a
        // hash of the extracted text, so a differently-worded transcription of the exact same
        // scanned page defeats that cache and forces a full re-analysis every time. temperature=0
        // doesn't guarantee bit-for-bit identical output, but reduces run-to-run drift a lot.
        body.put("temperature", 0);
        body.set("messages", messages);

        return MAPPER.writeValueAsString(body);
    }

    /** Extracts the assistant's transcribed text from a chat-completions response body. */
    static String parseTranscription(String responseBody) {
        try {
            JsonNode root = MAPPER.readTree(responseBody);
            JsonNode firstChoice = root.path("choices").path(0);
            String text = firstChoice.path("message").path("content").asText(null);
            if (text == null) {
                throw new IllegalStateException("Vision response missing message content");
            }
            return text;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse vision response envelope: " + e.getMessage());
        }
    }

    private static String apiKey(LlmProvider provider) {
        String name = provider.name() + "_API_KEY";
        return SETTINGS.computeIfAbsent(name, n -> {
            String key = System.getenv(n);
            if (key != null && !key.isBlank()) return key;
            String paramName = System.getenv(n + "_PARAM");
            if (paramName == null || paramName.isBlank()) {
                throw new IllegalStateException(n + "_PARAM env var not set");
            }
            try (SsmClient ssm = SsmClient.create()) {
                key = ssm.getParameter(GetParameterRequest.builder()
                                .name(paramName).withDecryption(true).build())
                        .parameter().value();
            }
            if (key == null || key.isBlank()) {
                throw new IllegalStateException("LLM API key SSM param is empty: " + paramName);
            }
            return key;
        });
    }

    private static String setting(String name, String fallback) {
        return SETTINGS.computeIfAbsent(name,
                n -> LlmProvider.setting(n, fallback, System::getenv, LlmVisionClient::readSsmString));
    }

    /** Reads a plain-String SSM parameter; returns null on any error. */
    private static String readSsmString(String paramName) {
        try (SsmClient ssm = SsmClient.create()) {
            return ssm.getParameter(GetParameterRequest.builder()
                            .name(paramName).withDecryption(false).build())
                    .parameter().value();
        } catch (Exception e) {
            // Optional parameters usually don't exist — use the default.
            return null;
        }
    }
}
