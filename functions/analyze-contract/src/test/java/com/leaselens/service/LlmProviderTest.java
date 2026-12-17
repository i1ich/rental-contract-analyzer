package com.leaselens.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leaselens.llm.LlmProvider;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmProviderTest {

    @Test
    void blankProviderMeansOpenRouterAndATypoIsRejected() {
        assertEquals(LlmProvider.OPENROUTER, LlmProvider.parse(null));
        assertEquals(LlmProvider.STEPFUN, LlmProvider.parse(" StepFun "));
        assertThrows(IllegalArgumentException.class, () -> LlmProvider.parse("stepfnu"));
    }

    @Test
    void licenseOverrideSelectsProviderAndModel() {
        assertNull(LlmProvider.parseOverride(" ", LlmProvider.STEPFUN));
        assertEquals(new LlmProvider.Target(LlmProvider.STEPFUN, "step-5"),
                LlmProvider.parseOverride("stepfun:step-5", LlmProvider.OPENROUTER));
        // Keys issued before providers were switchable keep going to OpenRouter.
        assertEquals(new LlmProvider.Target(LlmProvider.OPENROUTER, "anthropic/claude-haiku-5.5"),
                LlmProvider.parseOverride("anthropic/claude-haiku-5.5", LlmProvider.STEPFUN));
        assertEquals(new LlmProvider.Target(LlmProvider.OPENROUTER, "vendor/model:free"),
                LlmProvider.parseOverride("vendor/model:free", LlmProvider.STEPFUN));
        assertEquals(new LlmProvider.Target(LlmProvider.STEPFUN, "step-3.7-flash"),
                LlmProvider.parseOverride("step-3.7-flash", LlmProvider.STEPFUN));
    }

    @Test
    void settingPrefersEnvThenSsmThenDefault() {
        Map<String, String> env = Map.of("A", "from-env", "A_PARAM", "/a", "B_PARAM", "/b", "C_PARAM", "/missing");
        Map<String, String> ssm = Map.of("/a", "ignored", "/b", "from-ssm");

        assertEquals("from-env", LlmProvider.setting("A", "d", env::get, ssm::get));
        assertEquals("from-ssm", LlmProvider.setting("B", "d", env::get, ssm::get));
        assertEquals("d", LlmProvider.setting("C", "d", env::get, ssm::get));
    }

    @Test
    void onlyStepFunGetsTheExtraRequestParameters() throws IOException {
        ObjectMapper mapper = new ObjectMapper();

        JsonNode openRouter = mapper.readTree(LlmAnalysisService.buildRequestBody(
                "texto", new LlmProvider.Target(LlmProvider.OPENROUTER, "a/b"), null));
        JsonNode stepFun = mapper.readTree(LlmAnalysisService.buildRequestBody(
                "texto", new LlmProvider.Target(LlmProvider.STEPFUN, "step-5"), "medium"));

        assertTrue(openRouter.path("response_format").isMissingNode());
        assertEquals(12000, openRouter.path("max_tokens").asInt());
        assertEquals("json_object", stepFun.path("response_format").path("type").asText());
        assertEquals("medium", stepFun.path("reasoning_effort").asText());
        assertEquals("step-5", stepFun.path("model").asText());
    }
}
