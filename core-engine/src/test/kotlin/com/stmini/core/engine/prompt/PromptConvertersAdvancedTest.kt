package com.stmini.core.engine.prompt

import com.stmini.core.model.AnthropicPromptCachingConfig
import com.stmini.core.model.GeminiHarmCategory
import com.stmini.core.model.LlmToolDefinition
import com.stmini.core.model.ToolChoiceMode
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PromptConvertersAdvancedTest {
    private val names = PromptNames("Bot", "User")
    private fun msg(role: String, content: String, name: String? = null) = PromptMessage(role, JsonPrimitive(content), name)

    private fun countCacheControl(element: JsonElement): Int = when (element) {
        is JsonObject -> element.entries.sumOf { (key, value) -> (if (key == "cache_control") 1 else 0) + countCacheControl(value) }
        is JsonArray -> element.sumOf { countCacheControl(it) }
        else -> 0
    }

    private fun allCacheControlBlocks(prompt: ClaudePrompt): List<JsonObject> {
        val blocks = mutableListOf<JsonObject>()
        fun walk(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    if (element.containsKey("cache_control")) blocks += element
                    element.values.forEach { walk(it) }
                }
                is JsonArray -> element.forEach { walk(it) }
                else -> Unit
            }
        }
        prompt.systemPrompt.forEach { walk(it) }
        prompt.messages.forEach { walk(it.content) }
        return blocks
    }

    @Test fun claudeCachingAddsSystemAndDepthBreakpointsWithTtlAndRespectsFourLimit() {
        val caching = AnthropicPromptCachingConfig(enabled = true, cacheSystemPrompt = true, cacheDepth = 1, ttl = "1h")
        val result = PromptConverters.convertClaudeMessages(
            listOf(
                msg("system", "System prompt"),
                msg("user", "U1"), msg("assistant", "A1"),
                msg("user", "U2"), msg("assistant", "A2"),
                msg("user", "U3"), msg("assistant", "A3"),
                msg("user", "U4"),
            ),
            useSystemPrompt = true,
            names = names,
            caching = caching,
        )
        val systemCache = result.systemPrompt.last()["cache_control"]!!.jsonObject
        assertEquals("ephemeral", systemCache["type"]!!.jsonPrimitive.content)
        assertEquals("1h", systemCache["ttl"]!!.jsonPrimitive.content)
        val cacheCount = countCacheControl(JsonArray(result.messages.map { it.content })) +
            result.systemPrompt.sumOf { countCacheControl(it) }
        assertEquals(3, cacheCount)
        assertTrue(cacheCount <= 4)
        val cachedTexts = allCacheControlBlocks(result)
            .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
        assertEquals(setOf("System prompt", "A2", "A3"), cachedTexts.toSet())
        allCacheControlBlocks(result).forEach { block ->
            val control = block["cache_control"]!!.jsonObject
            assertEquals("ephemeral", control["type"]!!.jsonPrimitive.content)
            assertEquals("1h", control["ttl"]!!.jsonPrimitive.content)
        }
    }

    @Test fun claudeCachingHandlesDisabledConfigAndOptionalTtlAndNoSystemCache() {
        val disabled = PromptConverters.convertClaudeMessages(
            listOf(msg("system", "Sys"), msg("user", "Hello")),
            useSystemPrompt = true, names = names,
        )
        assertEquals(0, disabled.systemPrompt.sumOf { countCacheControl(it) } + disabled.messages.sumOf { countCacheControl(it.content) })

        val historyOnly = PromptConverters.convertClaudeMessages(
            listOf(
                msg("system", "Sys"),
                msg("user", "U1"), msg("assistant", "A1"), msg("user", "U2"),
            ),
            useSystemPrompt = true, names = names,
            caching = AnthropicPromptCachingConfig(enabled = true, cacheSystemPrompt = false, cacheDepth = 0, ttl = null),
        )
        assertFalse(historyOnly.systemPrompt.last().containsKey("cache_control"))
        val cached = allCacheControlBlocks(historyOnly)
        assertTrue(cached.isNotEmpty())
        cached.forEach { block -> assertEquals(JsonObject(mapOf("type" to JsonPrimitive("ephemeral"))), block["cache_control"]!!.jsonObject) }
    }

    @Test fun geminiConversionPreservesToolCallsResponsesThoughtSignatureAndDeclarations() {
        val call = buildJsonObject {
            put("id", "tc1")
            put("thoughtSignature", "sig-call")
            put("function", buildJsonObject {
                put("name", "weather")
                put("arguments", "{\"city\":\"Rome\"}")
            })
        }
        val result = PromptConverters.convertGooglePrompt(
            listOf(
                msg("system", "Sys"),
                msg("user", "Weather?"),
                PromptMessage("assistant", JsonPrimitive(""), toolCalls = JsonArray(listOf(call))),
                PromptMessage("tool", JsonPrimitive("sunny"), name = "weather", toolCallId = "tc1"),
                PromptMessage("assistant", JsonPrimitive("answer"), extra = buildJsonObject { put("thoughtSignature", "sig-text") }),
            ),
            "gemini-2.0-flash",
            names = names,
            tools = listOf(
                LlmToolDefinition(
                    name = "weather",
                    description = "Get weather",
                    parameters = buildJsonObject {
                        put("$" + "schema", "https://example.test/schema")
                        put("type", "object")
                        put("properties", buildJsonObject { put("city", buildJsonObject { put("type", "string") }) })
                    },
                ),
            ),
            toolChoiceMode = ToolChoiceMode.NAMED,
            toolChoiceName = "weather",
        )
        val parts = result.contents.flatMap { it["parts"]!!.jsonArray }.map { it.jsonObject }
        val callPart = parts.first { it["functionCall"] != null }
        assertEquals("weather", callPart["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("Rome", callPart["functionCall"]!!.jsonObject["args"]!!.jsonObject["city"]!!.jsonPrimitive.content)
        assertEquals("sig-call", callPart["thoughtSignature"]!!.jsonPrimitive.content)
        val responsePart = parts.first { it["functionResponse"] != null }
        assertEquals("weather", responsePart["functionResponse"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("sunny", responsePart["functionResponse"]!!.jsonObject["response"]!!.jsonObject["content"]!!.jsonPrimitive.content)
        val textPart = parts.first { it["text"]?.jsonPrimitive?.content == "answer" }
        assertEquals("sig-text", textPart["thoughtSignature"]!!.jsonPrimitive.content)
        val declaration = result.tools[0].jsonObject["functionDeclarations"]!!.jsonArray.single().jsonObject
        assertEquals("weather", declaration["name"]!!.jsonPrimitive.content)
        assertFalse(declaration["parameters"]!!.jsonObject.containsKey("$" + "schema"))
        assertEquals("ANY", result.toolConfig!!["functionCallingConfig"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        assertEquals("weather", result.toolConfig!!["functionCallingConfig"]!!.jsonObject["allowedFunctionNames"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("weather", result.functionDeclarations.single()["name"]!!.jsonPrimitive.content)
    }

    @Test fun geminiConversionKeepsLegacyShapeWithoutTools() {
        val result = PromptConverters.convertGooglePrompt(
            listOf(msg("system", "Sys"), msg("user", "Hi")),
            "gemini-2.0-flash",
            useSystemPrompt = true,
            names = names,
        )
        assertTrue(result.tools.isEmpty())
        assertNull(result.toolConfig)
        assertTrue(result.functionDeclarations.isEmpty())
        assertEquals("Sys", result.systemInstruction["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
    }
}
