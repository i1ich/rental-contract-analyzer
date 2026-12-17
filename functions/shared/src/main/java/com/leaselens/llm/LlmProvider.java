package com.leaselens.llm;

import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * The LLM platforms the two model calls (analysis and vision OCR) can go to. Both speak the OpenAI
 * chat-completions shape, so a provider is just data: where to send, which key, which default
 * models, and the few request parameters that differ.
 *
 * <p>Every setting is looked up as env var {@code <NAME>_<SETTING>} first (local runs), then as the
 * SSM parameter named by env var {@code <NAME>_<SETTING>_PARAM}, then the default here. Which
 * provider is active is {@code LLM_PROVIDER} (analysis) and {@code LLM_VISION_PROVIDER} (OCR),
 * looked up the same way. See docs/LLM_PROVIDERS.md.
 *
 * <p>Deliberately free of AWS types: the shared sources are compiled into Lambdas that don't all
 * ship the SSM SDK, so the caller passes the parameter reader in.
 */
public enum LlmProvider {
    OPENROUTER("https://openrouter.ai/api/v1",
            "anthropic/claude-sonnet-5", "google/gemini-2.5-flash-lite", 12000, 60, 60),
    // max tokens are higher because StepFun's reasoning tokens count against them, and the analysis
    // timeout is longer because nothing arrives until a non-streamed completion is finished.
    STEPFUN("https://api.stepfun.ai/v1",
            "step-5", "step-3.7-flash", 32000, 200, 75);

    private final String defaultBaseUrl;
    private final String defaultModel;
    private final String defaultVisionModel;
    private final int analysisMaxTokens;
    private final int analysisTimeoutSeconds;
    private final int visionTimeoutSeconds;

    LlmProvider(String defaultBaseUrl, String defaultModel, String defaultVisionModel,
                int analysisMaxTokens, int analysisTimeoutSeconds, int visionTimeoutSeconds) {
        this.defaultBaseUrl = defaultBaseUrl;
        this.defaultModel = defaultModel;
        this.defaultVisionModel = defaultVisionModel;
        this.analysisMaxTokens = analysisMaxTokens;
        this.analysisTimeoutSeconds = analysisTimeoutSeconds;
        this.visionTimeoutSeconds = visionTimeoutSeconds;
    }

    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }

    public String defaultModel() {
        return defaultModel;
    }

    public String defaultVisionModel() {
        return defaultVisionModel;
    }

    public int analysisMaxTokens() {
        return analysisMaxTokens;
    }

    public int analysisTimeoutSeconds() {
        return analysisTimeoutSeconds;
    }

    public int visionTimeoutSeconds() {
        return visionTimeoutSeconds;
    }

    /**
     * Parses a configured provider name. Blank means OpenRouter; an unknown name throws, so that a
     * typo never silently sends contracts to a different company than the one intended.
     */
    public static LlmProvider parse(String name) {
        if (name == null || name.isBlank()) return OPENROUTER;
        return valueOf(name.trim().toUpperCase(Locale.ROOT));
    }

    /** A provider and a model on it. */
    public record Target(LlmProvider provider, String model) {}

    /**
     * Resolves a license key's model override. {@code stepfun:step-5} or {@code openrouter:vendor/m}
     * names both; a bare id containing "/" is an OpenRouter id (every key issued before providers
     * were switchable); any other bare id goes to the default provider. Returns {@code null} for a
     * blank override.
     */
    public static Target parseOverride(String override, LlmProvider defaultProvider) {
        if (override == null || override.isBlank()) return null;
        String value = override.trim();
        for (LlmProvider provider : values()) {
            String prefix = provider.id() + ":";
            if (value.startsWith(prefix)) return new Target(provider, value.substring(prefix.length()));
        }
        // OpenRouter ids may themselves contain ':' (":free"), hence the known-prefix match above.
        return new Target(value.contains("/") ? OPENROUTER : defaultProvider, value);
    }

    /**
     * Looks up {@code <name>} in the environment, then in the SSM parameter named by
     * {@code <name>_PARAM}, else {@code fallback}.
     *
     * @param env    normally {@code System::getenv}
     * @param ssm    reads a parameter by name; returns null when it is missing or unreadable
     */
    public static String setting(String name, String fallback,
                                 UnaryOperator<String> env, UnaryOperator<String> ssm) {
        String direct = env.apply(name);
        if (direct != null && !direct.isBlank()) return direct.trim();
        String paramName = env.apply(name + "_PARAM");
        if (paramName != null && !paramName.isBlank()) {
            String value = ssm.apply(paramName);
            if (value != null && !value.isBlank()) return value.trim();
        }
        return fallback;
    }
}
