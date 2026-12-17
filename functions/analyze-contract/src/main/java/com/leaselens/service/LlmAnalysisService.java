package com.leaselens.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.leaselens.Log;
import com.leaselens.llm.LlmProvider;
import com.leaselens.model.AnalysisResult;
import com.leaselens.model.Finding;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sends rental contract text to an LLM with a checklist of common abusive/risky clauses seen in
 * Uruguayan residential rental contracts, over an OpenAI-compatible chat completions endpoint.
 *
 * Which platform and model is configuration, not code: see {@link LlmProvider}. A license key may
 * pin its own ({@code "stepfun:step-5"}, {@code "anthropic/claude-haiku-5.5"}, ...).
 *
 * Settings are read once from SSM at cold start and cached for the lifetime of the execution
 * environment (mirrors VisionService's caching pattern in photolist-latam).
 */
public class LlmAnalysisService implements ContractAnalysisService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // T7 prompt — checklist grounded in Uruguayan rental law (DL 14.219, Ley 15.056,
    // Ley 19.889/LUC) and validated against the private golden set via
    // GoldenSetValidationGateTest (T12).
    private static final String SYSTEM_PROMPT = """
            Sos un asistente que ayuda a inquilinos en Montevideo, Uruguay, a entender \
            contratos de alquiler de vivienda ANTES de firmarlos o al revisarlos. Recibís el \
            texto completo de un contrato de arrendamiento y devolvés un análisis de cláusulas \
            riesgosas o abusivas para el inquilino, en lenguaje simple. Sos una herramienta \
            educativa, no asesoramiento legal.

            CONTEXTO LEGAL URUGUAYO (usalo para evaluar, citando leyes solo cuando ayude):
            - Decreto-Ley 14.219 (régimen protegido): plazo mínimo de 2 años para vivienda, \
            prórroga legal para el buen pagador, ajuste de precio regulado. Solo aplica a \
            inmuebles con permiso de construcción ANTERIOR al 2/6/1968.
            - Libre contratación (DL 14.219 arts. 2 y 103; Ley 15.056): inmuebles con permiso \
            posterior al 2/6/1968; las partes pactan plazo, precio y ajuste libremente y el \
            inquilino NO tiene las protecciones anteriores. Si el contrato declara este \
            régimen sin indicar la fecha del permiso de construcción, señalalo como punto a \
            verificar.
            - Ley 19.889 (LUC, arrendamiento sin garantía): régimen opcional, solo si consta \
            expresamente y no hay garantía; desalojos más rápidos.
            - Garantías habituales: depósito (tope legal de 5 meses para vivienda bajo \
            14.219), fianza personal, seguro de alquiler (Porto Seguro, Sancor, SBI), ANDA, \
            CGN, Contaduría. Garantías por encima de 5 meses de alquiler son una señal de \
            alerta.
            - Código Civil arts. 1818-1819: las reparaciones por desgaste normal, vicios \
            ocultos y defectos estructurales corresponden al arrendador; el inquilino \
            responde por el mal uso.
            - La mora automática con interés a la tasa máxima del BCU es habitual pero \
            merece mención; un interés rotulado "compensatorio" cuando es punitorio es un \
            error técnico a señalar.

            CHECKLIST DE PROBLEMAS TÍPICOS (buscá cada uno; no inventes los que no estén):
            1. Aceleración de alquileres: pagar "el alquiler restante" del plazo (peor si es \
            "en una sola partida" o "cualquiera sea la causa") al irse antes → ROJO.
            2. Ausencia total de cláusula de salida anticipada en contratos a plazo fijo → \
            ROJO (el inquilino queda atado al plazo completo).
            3. Salida anticipada que depende solo de la voluntad del arrendador \
            ("autorización expresa", inquilino sustituto "aceptable") sin criterio objetivo.
            4. Mantenimiento/reparaciones trasladados al inquilino "en todos los aspectos", \
            por "cualquier deterioro", o desgaste normal / fallas estructurales a su cargo → \
            ROJO.
            5. Arrendador que "no responde" por vicios, defectos o interrupciones de \
            servicios → ROJO.
            6. Tasación de daños o inventario de salida unilateral (administrador, técnico \
            designado por el arrendador, "si el inquilino no coopera").
            7. Trampas de renovación/prórroga: renovación silenciosa si el inquilino no \
            avisa, o pérdida de la opción de prórroga por no avisar dentro de un plazo; \
            renovación condicionada a "no estar en mora" sin umbral mínimo.
            8. Fechas, montos o campos en blanco / sin completar en el documento.
            9. Depósitos o pagos extra atípicos: monto de "últimas facturas" al salir, \
            garantía superior a 5 meses, primera cuota como condición de entrega de llaves \
            sin recibo formal.
            10. Mora automática + interés a tasa máxima BCU sobre "cualquier deuda" \
            (incluyendo reparaciones discutibles).
            11. Responsabilidad solidaria e indivisible entre co-inquilinos (estándar, pero \
            el inquilino debe saberlo).
            12. Acceso del arrendador sin preaviso mínimo para inspección/tasación/venta.
            13. Bienes abandonados que quedan a favor del arrendador (art. 487 C. Civil).
            14. Precio en dólares: riesgo cambiario para quien gana en pesos (legal y común; \
            AMARILLO, no rojo).
            15. Régimen legal declarado ("libre contratación") sin acreditar el supuesto \
            habilitante, o citas legales incorrectas.
            16. Notificaciones asimétricas: el aviso clave del inquilino por canal informal \
            (mail a un tercero) mientras el resto exige telegrama colacionado.

            SEVERIDAD:
            - "red": exposición económica o legal significativa (aceleración de alquileres, \
            renuncia de responsabilidad del arrendador, mantenimiento total al inquilino).
            - "yellow": cláusula desventajosa, ambigua o con plazo/trampa que conviene \
            negociar o agendar.
            - "green": cláusula favorable al inquilino o protección que vale destacar \
            (ej. reparaciones estructurales expresamente a cargo del arrendador).

            CLÁUSULAS AUSENTES: si un problema es la FALTA de una cláusula (ej. sin salida \
            anticipada, sin obligación de reparaciones del arrendador), reportalo igual con \
            "clauseQuote": "" y "location": "ausente en el contrato".

            Respondé ÚNICAMENTE con JSON válido, sin texto adicional ni comentarios, con este \
            formato exacto:
            {
              "summary": "string, 2-3 oraciones en español rioplatense, con el balance general del contrato",
              "findings": [
                {
                  "severity": "red" | "yellow" | "green",
                  "clauseQuote": "texto copiado literalmente del contrato (o \\"\\" si la cláusula está ausente)",
                  "location": "string, ej. sección o cláusula donde aparece",
                  "plainExplanation": "string en español, explicación en lenguaje simple",
                  "whyItMatters": "string en español, por qué le importa al inquilino y qué hacer al respecto"
                }
              ]
            }

            Ordená los findings de mayor a menor severidad. Es OBLIGATORIO que "clauseQuote" \
            sea una cita textual, copiada exactamente del contrato que se te proporciona \
            (misma ortografía, mismos números). Nunca inventes cláusulas ni cites texto que \
            no esté presente en el contrato original. Si el texto no parece un contrato de \
            alquiler, devolvé un summary que lo diga y "findings": [].
            """;

    // Cached per setting name for the lifetime of the execution environment.
    private static final Map<String, String> SETTINGS = new ConcurrentHashMap<>();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    public AnalysisResult analyze(String contractText) {
        return analyze(contractText, null);
    }

    @Override
    public AnalysisResult analyze(String contractText, String modelOverride) {
        LlmProvider.Target target = resolve(modelOverride);
        LlmProvider provider = target.provider();
        String model = target.model();
        String requestBody;
        try {
            requestBody = buildRequestBody(contractText, target, reasoningEffort(provider));
        } catch (IOException e) {
            throw new RuntimeException("Failed to build LLM request", e);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(chatUrl(provider)))
                .timeout(requestTimeout(provider))
                .header("Authorization", "Bearer " + apiKey(provider))
                .header("Content-Type", "application/json")
                // Optional attribution headers used by OpenRouter; harmless if ignored.
                .header("HTTP-Referer", "https://github.com/i1ich/rental-contract-analyzer")
                .header("X-Title", "LeaseLens")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response;
        // Latency and status of the one external dependency this system has. Without these two
        // numbers a degradation of the provider is indistinguishable from a bug in this code.
        long calledAt = System.currentTimeMillis();
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.warn("model_http_failed", "durationMs", System.currentTimeMillis() - calledAt,
                    "exceptionClass", e.getClass().getName());
            throw new ServiceException("LLM API request failed: " + e.getMessage());
        } catch (IOException e) {
            Log.warn("model_http_failed", "durationMs", System.currentTimeMillis() - calledAt,
                    "exceptionClass", e.getClass().getName());
            throw new ServiceException("LLM API request failed: " + e.getMessage());
        }

        Log.event("model_http_completed",
                "status", response.statusCode(),
                "durationMs", System.currentTimeMillis() - calledAt,
                "provider", provider.id(),
                "model", model,
                // Body size, never body content: the response embeds quoted contract text.
                "responseBytes", response.body() == null ? 0 : response.body().length());

        if (response.statusCode() != 200) {
            // Do not leak contract text into error messages/logs — only status code and
            // the (contract-text-free) API error body are included.
            Log.warn("model_http_error", "status", response.statusCode());
            throw new ServiceException("LLM API error: HTTP " + response.statusCode());
        }

        return parseAnalysisResult(response.body());
    }

    @Override
    public String cacheNamespace(String modelOverride) {
        if (modelOverride != null && !modelOverride.isBlank()) return modelOverride;
        LlmProvider provider = defaultProvider();
        // OpenRouter's default keeps the plain text hash, so results cached before providers were
        // switchable stay valid. Any other default gets its own entries.
        return provider == LlmProvider.OPENROUTER ? null : provider.id() + ":" + defaultModel(provider);
    }

    private static LlmProvider.Target resolve(String modelOverride) {
        LlmProvider.Target pinned = LlmProvider.parseOverride(modelOverride, defaultProvider());
        if (pinned != null) return pinned;
        LlmProvider provider = defaultProvider();
        return new LlmProvider.Target(provider, defaultModel(provider));
    }

    private static LlmProvider defaultProvider() {
        return LlmProvider.parse(setting("LLM_PROVIDER", LlmProvider.OPENROUTER.id()));
    }

    private static String defaultModel(LlmProvider provider) {
        return setting(provider.name() + "_MODEL", provider.defaultModel());
    }

    /** Only sent to StepFun; OpenRouter requests are unchanged. */
    private static String reasoningEffort(LlmProvider provider) {
        return provider == LlmProvider.STEPFUN ? setting("STEPFUN_REASONING_EFFORT", "medium") : null;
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
                n -> LlmProvider.setting(n, fallback, System::getenv, LlmAnalysisService::readSsmString));
    }

    /**
     * {@code <PROVIDER>_BASE_URL} overrides the host: a local model server for the golden-set eval
     * (OPENROUTER_BASE_URL), or StepFun's Step Plan endpoint.
     */
    private static String chatUrl(LlmProvider provider) {
        String base = setting(provider.name() + "_BASE_URL", provider.defaultBaseUrl());
        return base.replaceAll("/+$", "") + "/chat/completions";
    }

    /**
     * With the OPENROUTER_BASE_URL env override on (never in Lambda), local models can take minutes
     * per contract, so the timeout comes from OPENROUTER_TIMEOUT_SECONDS (default 600).
     */
    private static Duration requestTimeout(LlmProvider provider) {
        String base = System.getenv("OPENROUTER_BASE_URL");
        if (provider != LlmProvider.OPENROUTER || base == null || base.isBlank()) {
            return Duration.ofSeconds(provider.analysisTimeoutSeconds());
        }
        String seconds = System.getenv("OPENROUTER_TIMEOUT_SECONDS");
        if (seconds == null || seconds.isBlank()) return Duration.ofSeconds(600);
        return Duration.ofSeconds(Long.parseLong(seconds.trim()));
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

    static String buildRequestBody(String contractText, LlmProvider.Target target, String reasoningEffort)
            throws IOException {
        // OpenAI chat-completions shape: system prompt is its own message.
        ObjectNode systemMessage = MAPPER.createObjectNode();
        systemMessage.put("role", "system");
        systemMessage.put("content", SYSTEM_PROMPT);

        ObjectNode userMessage = MAPPER.createObjectNode();
        userMessage.put("role", "user");
        userMessage.put("content", contractText);

        ArrayNode messages = MAPPER.createArrayNode();
        messages.add(systemMessage);
        messages.add(userMessage);

        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", target.model());
        body.put("max_tokens", target.provider().analysisMaxTokens());
        body.set("messages", messages);
        if (target.provider() == LlmProvider.STEPFUN) {
            body.putObject("response_format").put("type", "json_object");
            if (reasoningEffort != null) body.put("reasoning_effort", reasoningEffort);
        }

        return MAPPER.writeValueAsString(body);
    }

    private AnalysisResult parseAnalysisResult(String responseBody) {
        String assistantText;
        try {
            JsonNode root = MAPPER.readTree(responseBody);
            // OpenAI-compatible chat-completions envelope: choices[0].message.content
            // (Anthropic's Messages API used a top-level "content" array instead).
            JsonNode firstChoice = root.path("choices").path(0);
            assistantText = firstChoice.path("message").path("content").asText(null);
            // Token counts are the cost signal, and finish_reason is the one that explains a
            // truncated-JSON failure: "length" means MAX_TOKENS was hit mid-answer, which is
            // exactly how the 4096-token setting failed on the golden set.
            JsonNode usage = root.path("usage");
            Log.event("model_usage",
                    "promptTokens", usage.path("prompt_tokens").asInt(0),
                    "completionTokens", usage.path("completion_tokens").asInt(0),
                    "finishReason", firstChoice.path("finish_reason").asText(""),
                    "contentLength", assistantText == null ? 0 : assistantText.length());
            if (assistantText == null || assistantText.isBlank()) {
                throw new ServiceException("LLM response missing message content");
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            throw new ServiceException("Failed to parse LLM response envelope: " + e.getMessage());
        }

        String json = extractJsonPayload(assistantText);
        try {
            JsonNode node = MAPPER.readTree(json);
            String summary = node.path("summary").asText("");

            List<Finding> findings = new ArrayList<>();
            JsonNode findingsNode = node.path("findings");
            if (findingsNode.isArray()) {
                for (JsonNode f : findingsNode) {
                    Finding finding = new Finding();
                    finding.setSeverity(f.path("severity").asText(null));
                    finding.setClauseQuote(f.path("clauseQuote").asText(null));
                    finding.setLocation(f.path("location").asText(null));
                    finding.setPlainExplanation(f.path("plainExplanation").asText(null));
                    finding.setWhyItMatters(f.path("whyItMatters").asText(null));
                    findings.add(finding);
                }
            }

            return new AnalysisResult(summary, findings);
        } catch (IOException e) {
            // Do not include the raw assistant text (which embeds contract content) in the
            // exception message — only note that parsing failed.
            throw new ServiceException("Failed to parse OpenRouter analysis JSON");
        }
    }

    private static String extractJsonPayload(String content) {
        String trimmed = content.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            int closingFence = trimmed.lastIndexOf("```");
            if (firstNewline >= 0 && closingFence > firstNewline) {
                trimmed = trimmed.substring(firstNewline + 1, closingFence).trim();
            }
        }
        return trimmed;
    }
}
