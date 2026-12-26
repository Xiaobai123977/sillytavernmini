package com.stmini.core.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LlmAdvancedModelsTest {
    @Test fun advancedSamplingDefaultsAndNormalization() {
        val defaults = SamplingConfig.of()
        assertFalse(defaults.logprobs)
        assertNull(defaults.topLogprobs)
        assertTrue(defaults.logitBias.isEmpty())
        assertNull(defaults.reasoningEffort)
        assertFalse(defaults.anthropicPromptCaching.enabled)
        assertEquals(GeminiSafetyLevel.OFF, defaults.geminiSafety.defaultLevel)
        assertTrue(defaults.toolCallingEnabled)

        val configured = SamplingConfig.of(
            logitBias = mapOf("token" to 500.0, "other" to -500.0),
            logprobs = true,
            topLogprobs = 4,
            reasoningEffort = " HIGH ",
            anthropicPromptCaching = AnthropicPromptCachingConfig(enabled = true, cacheDepth = 3, ttl = "1h"),
        )
        assertEquals(100.0, configured.logitBias["token"])
        assertEquals(-100.0, configured.logitBias["other"])
        assertEquals("high", configured.reasoningEffort)
        assertEquals(4, configured.topLogprobs)
        val cache = configured.anthropicPromptCaching.cacheControlJson()
        assertEquals("ephemeral", cache["type"]!!.jsonPrimitive.content)
        assertEquals("1h", cache["ttl"]!!.jsonPrimitive.content)
        assertNull(AnthropicPromptCachingConfig(ttl = "forever").normalizedTtl)
        assertNull(AnthropicPromptCachingConfig(ttl = "forever").cacheControlJson()["ttl"])
    }

    @Test fun geminiSafetyResolvesAllFiveCategoriesWithOverrides() {
        val config = GeminiSafetyConfig(
            defaultLevel = GeminiSafetyLevel.BLOCK_ONLY_HIGH,
            categoryThresholds = mapOf(GeminiHarmCategory.HARM_CATEGORY_CIVIC_INTEGRITY to GeminiSafetyLevel.OFF),
        )
        val resolved = config.resolvedThresholds()
        assertEquals(5, resolved.size)
        assertEquals(GeminiSafetyLevel.BLOCK_ONLY_HIGH, resolved[GeminiHarmCategory.HARM_CATEGORY_HARASSMENT])
        assertEquals(GeminiSafetyLevel.BLOCK_ONLY_HIGH, resolved[GeminiHarmCategory.HARM_CATEGORY_HATE_SPEECH])
        assertEquals(GeminiSafetyLevel.BLOCK_ONLY_HIGH, resolved[GeminiHarmCategory.HARM_CATEGORY_SEXUALLY_EXPLICIT])
        assertEquals(GeminiSafetyLevel.BLOCK_ONLY_HIGH, resolved[GeminiHarmCategory.HARM_CATEGORY_DANGEROUS_CONTENT])
        assertEquals(GeminiSafetyLevel.OFF, resolved[GeminiHarmCategory.HARM_CATEGORY_CIVIC_INTEGRITY])
        assertEquals(GeminiSafetyLevel.BLOCK_NONE, GeminiSafetyConfig.uniform(GeminiSafetyLevel.BLOCK_NONE).defaultLevel)
        assertEquals(
            listOf("BLOCK_NONE", "BLOCK_ONLY_HIGH", "BLOCK_MEDIUM_AND_ABOVE", "BLOCK_LOW_AND_ABOVE", "OFF"),
            GeminiSafetyLevel.entries.map { it.wireName },
        )
    }

    @Test fun toolMessageSupportsToolCallsAndResultsWithBackwardCompatibleToString() {
        val call = LlmToolCall("call_1", "weather", "{\"city\":\"Rome\"}", thoughtSignature = "sig")
        val assistant = LlmMessage("assistant", "", toolCalls = listOf(call))
        assertEquals(1, assistant.toolCalls.size)
        assertTrue(assistant.toString().contains("toolCalls"))
        val copy = assistant.copy(content = "calling")
        assertEquals("calling", copy.content)
        assertEquals(listOf(call), copy.toolCalls)
        val result = LlmMessage("tool", "sunny", name = "weather", toolCallId = "call_1")
        assertEquals("call_1", result.toolCallId)
        val legacy = LlmMessage("user", "hello", "n")
        assertEquals("LlmMessage(role=user, content=hello, name=n, attachments=[])", legacy.toString())
        assertNotEquals(assistant, legacy)

        val tool = LlmToolDefinition("weather", "desc", buildJsonObject { put("type", "object") })
        val request = LlmRequest.of(
            "session", listOf(legacy), SamplingConfig.of(), true,
            tools = listOf(tool), toolChoiceMode = ToolChoiceMode.NAMED, toolChoiceName = "weather", reasoningEffort = " LOW ",
        )
        assertEquals(listOf(tool), request.tools)
        assertEquals(ToolChoiceMode.NAMED, request.toolChoiceMode)
        assertEquals("weather", request.toolChoiceName)
        assertEquals("low", request.reasoningEffort)
    }

    @Test fun usageAliasAndCompletedLogprobsRemainBackwardCompatible() {
        val legacy = TokenUsage(12, 8, 20)
        assertEquals(null, legacy.cacheCreationInputTokens)
        assertEquals(null, legacy.cacheReadInputTokens)
        val usage: LlmUsage = LlmUsage(12, 8, 20, cacheCreationInputTokens = 4, cacheReadInputTokens = 6)
        assertEquals(4, usage.cacheCreationInputTokens)
        assertEquals(6, usage.cacheReadInputTokens)
        val logprob = LlmTokenLogprob("hi", -0.5, listOf(104), listOf(LlmTopLogprob("hi", -0.5)))
        val event = LlmStreamEvent.Completed(
            ProviderId("p"), PoolEntryId("e"), "model", "stop", usage, logprobs = listOf(logprob),
        )
        assertEquals(listOf(logprob), event.logprobs)
        assertTrue(LlmStreamEvent.Completed(ProviderId("p"), PoolEntryId("e"), "model", "stop", null).logprobs.isEmpty())
        val delta = LlmStreamEvent.ToolCallDelta(0, "id", "name", "{}")
        assertNull(delta.thoughtSignature)
        assertEquals(LlmStreamEvent.ToolCallDelta(0, "id", "name", "{}", "sig"), LlmStreamEvent.ToolCallDelta(0, "id", "name", "{}", "sig"))
        val response = LlmResponse(text = "x", usage = usage, logprobs = listOf(logprob), toolCalls = listOf(LlmToolCall("1", "t")))
        assertEquals(1, response.toolCalls.size)
    }
}
