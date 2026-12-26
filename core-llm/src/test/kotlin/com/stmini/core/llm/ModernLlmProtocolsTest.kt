package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class ModernLlmProtocolsTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore

    @BeforeEach fun setUp() {
        server = MockWebServer()
        server.start()
        store = TestSecretStore()
    }

    @AfterEach fun tearDown() {
        server.shutdown()
    }

    private fun client(
        kind: ProviderKind,
        sampling: SamplingConfig = SamplingConfig.of(maxOutputTokens = 80),
        mode: OpenAiWireMode? = if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null,
    ): Pair<OkHttpLlmClient, GenerationPlan> {
        val base = if (kind == ProviderKind.OPENAI_COMPATIBLE) server.url("/v1").toString() else server.url("").toString()
        val configured = provider("p1", base, kind)
        store.values[configured.secretRef] = SecretMaterial.of("test-api-key")
        val repo = JvmAiConfigRepository(store, listOf(configured), listOf(pool()))
        val target = ResolvedExecutionTarget.of(
            PoolEntryId("pool1"), configured.id, kind, configured.baseUrl, mode, "model",
            emptyMap(), emptySet(), SecretMaterial.of("test-api-key"), sampling,
        )
        return OkHttpLlmClient(repo, store) to GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig(maxFailoverAttempts = 1))
    }

    private fun weatherTool() = LlmToolDefinition(
        name = "weather",
        description = "Get weather",
        parameters = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("city", buildJsonObject { put("type", "string") }) })
            put("required", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("city"))))
        },
    )

    @Test fun openAiChatSerializesToolsLogitBiasLogprobsReasoningAndParsesCacheUsage() = runBlocking {
        val sampling = SamplingConfig.of(
            maxOutputTokens = 100,
            logitBias = mapOf("123" to 5.0, "bad" to 200.0),
            logprobs = true,
            topLogprobs = 3,
            reasoningEffort = "medium",
        )
        val (client, plan) = client(ProviderKind.OPENAI_COMPATIBLE, sampling)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""
            {"choices":[{"message":{"content":"Done","tool_calls":[{"id":"call_2","type":"function","function":{"name":"lookup","arguments":"{\"x\":1}"}}]},"finish_reason":"tool_calls","logprobs":{"content":[{"token":"Done","logprob":-0.2,"bytes":[68],"top_logprobs":[{"token":"Done","logprob":-0.2}]}]}}],"usage":{"prompt_tokens":10,"completion_tokens":4,"total_tokens":14,"prompt_tokens_details":{"cached_tokens":6}}}
        """.trimIndent()))
        val request = LlmRequest.of(
            "session",
            listOf(
                LlmMessage("user", "weather?"),
                LlmMessage("assistant", "", toolCalls = listOf(LlmToolCall("call_1", "weather", "{\"city\":\"Rome\"}"))),
                LlmMessage("tool", "sunny", name = "weather", toolCallId = "call_1"),
                LlmMessage("user", "thanks"),
            ),
            sampling,
            stream = false,
            tools = listOf(weatherTool()),
            toolChoiceMode = ToolChoiceMode.NAMED,
            toolChoiceName = "weather",
            reasoningEffort = "high",
        )
        val events = client.stream(plan, request).toList()
        assertTrue(events.contains(LlmStreamEvent.TextDelta("Done")))
        val toolDelta = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>().single()
        assertEquals(0, toolDelta.index)
        assertEquals("call_2", toolDelta.id)
        assertEquals("lookup", toolDelta.name)
        assertEquals("{\"x\":1}", toolDelta.argumentsDelta)
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(6, completed.usage?.cacheReadInputTokens)
        assertEquals(14, completed.usage?.totalTokens)
        assertEquals(listOf("Done"), completed.logprobs.map { it.token })
        assertEquals(-0.2, completed.logprobs.single().logprob)
        assertEquals(listOf("Done"), completed.logprobs.single().topLogprobs.map { it.token })

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val toolJson = body["tools"]!!.jsonArray.single().jsonObject
        assertEquals("function", toolJson["type"]!!.jsonPrimitive.content)
        val fn = toolJson["function"]!!.jsonObject
        assertEquals("weather", fn["name"]!!.jsonPrimitive.content)
        assertEquals("string", fn["parameters"]!!.jsonObject["properties"]!!.jsonObject["city"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val choice = body["tool_choice"]!!.jsonObject
        assertEquals("function", choice["type"]!!.jsonPrimitive.content)
        assertEquals("weather", choice["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val bias = body["logit_bias"]!!.jsonObject
        assertEquals(5.0, bias["123"]!!.jsonPrimitive.content.toDouble())
        assertEquals(100.0, bias["bad"]!!.jsonPrimitive.content.toDouble())
        assertEquals("true", body["logprobs"]!!.jsonPrimitive.content)
        assertEquals(3, body["top_logprobs"]!!.jsonPrimitive.content.toInt())
        assertEquals("high", body["reasoning_effort"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        val assistant = messages[1].jsonObject
        val call = assistant["tool_calls"]!!.jsonArray.single().jsonObject
        assertEquals("call_1", call["id"]!!.jsonPrimitive.content)
        assertEquals("weather", call["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("{\"city\":\"Rome\"}", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        val toolMessage = messages[2].jsonObject
        assertEquals("tool", toolMessage["role"]!!.jsonPrimitive.content)
        assertEquals("call_1", toolMessage["tool_call_id"]!!.jsonPrimitive.content)
        assertEquals("sunny", toolMessage["content"]!!.jsonPrimitive.content)
    }

    @Test fun openAiStreamsFragmentedToolCallsAndCachedPromptTokenDetails() = runBlocking {
        val (client, plan) = client(ProviderKind.OPENAI_COMPATIBLE)
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            data: {"choices":[{"delta":{"reasoning_content":"think"}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"lookup","arguments":"{\"q\":"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"cats\"}"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","function":{"name":"weather","arguments":"{\"city\":\"Rome\"}"}}]}}]}

            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":9,"completion_tokens":5,"total_tokens":14,"prompt_tokens_details":{"cached_tokens":4}}}

            data: [DONE]

        """.trimIndent()))
        val request = LlmRequest.of(
            "session",
            listOf(LlmMessage("user", "hi")),
            SamplingConfig.of(maxOutputTokens = 80),
            stream = true,
            tools = listOf(weatherTool(), LlmToolDefinition("lookup", "Lookup", buildJsonObject { put("type", "object") })),
            toolChoiceMode = ToolChoiceMode.AUTO,
        )
        val events = client.stream(plan, request).toList()
        assertTrue(events.contains(LlmStreamEvent.ThinkingDelta("think")))
        val toolDeltas = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>()
        assertEquals("{\"q\":\"cats\"}", toolDeltas.filter { it.index == 0 }.joinToString("") { it.argumentsDelta })
        assertEquals("call_a", toolDeltas.first { it.index == 0 }.id)
        assertEquals("lookup", toolDeltas.first { it.index == 0 }.name)
        assertEquals("call_b", toolDeltas.first { it.index == 1 }.id)
        assertEquals("weather", toolDeltas.first { it.index == 1 }.name)
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(14, completed.usage?.totalTokens)
        assertEquals(4, completed.usage?.cacheReadInputTokens)
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("auto", body["tool_choice"]!!.jsonPrimitive.content)
        assertEquals(2, body["tools"]!!.jsonArray.size)
    }

    @Test fun anthropicPromptCachingEmitsBetaHeaderBreakpointsAndCacheUsage() = runBlocking {
        val caching = AnthropicPromptCachingConfig(enabled = true, cacheSystemPrompt = true, cacheDepth = 1, ttl = "1h")
        val (client, plan) = client(ProviderKind.ANTHROPIC, SamplingConfig.of(maxOutputTokens = 200, anthropicPromptCaching = caching))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":10,"cache_creation_input_tokens":7,"cache_read_input_tokens":3}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"weather","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"Rome\"}"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}}

            event: message_stop
            data: {"type":"message_stop"}

        """.trimIndent()))
        val request = LlmRequest.of(
            "session",
            listOf(
                LlmMessage("system", "You are a helpful assistant"),
                LlmMessage("user", "U1"),
                LlmMessage("assistant", "A1"),
                LlmMessage("user", "U2"),
                LlmMessage("assistant", "A2"),
                LlmMessage("user", "U3"),
            ),
            SamplingConfig.of(maxOutputTokens = 200, anthropicPromptCaching = caching),
            stream = true,
            tools = listOf(weatherTool()),
            toolChoiceMode = ToolChoiceMode.AUTO,
        )
        val events = client.stream(plan, request).toList()
        val deltas = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>()
        assertEquals(listOf("", "{\"city\":", "\"Rome\"}"), deltas.map { it.argumentsDelta })
        assertTrue(deltas.all { it.id == "toolu_1" && it.name == "weather" })
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(10, completed.usage?.promptTokens)
        assertEquals(7, completed.usage?.cacheCreationInputTokens)
        assertEquals(3, completed.usage?.cacheReadInputTokens)

        val recorded = server.takeRequest()
        val beta = recorded.getHeader("anthropic-beta").orEmpty()
        assertTrue(beta.contains("prompt-caching-2024-07-31"), beta)
        assertTrue(beta.contains("extended-cache-ttl-2025-04-11"), beta)
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val systemBlocks = body["system"]!!.jsonArray
        val systemCache = systemBlocks.last().jsonObject["cache_control"]!!.jsonObject
        assertEquals("ephemeral", systemCache["type"]!!.jsonPrimitive.content)
        assertEquals("1h", systemCache["ttl"]!!.jsonPrimitive.content)
        val tools = body["tools"]!!.jsonArray
        assertTrue(tools.last().jsonObject.containsKey("cache_control"))
        assertEquals("auto", body["tool_choice"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        assertTrue(messages.all { it.jsonObject["content"] is kotlinx.serialization.json.JsonArray })
        var cacheCount = 0
        fun countCaches(element: kotlinx.serialization.json.JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    if (key == "cache_control") cacheCount++
                    countCaches(value)
                }
                is kotlinx.serialization.json.JsonArray -> element.forEach { countCaches(it) }
                else -> Unit
            }
        }
        countCaches(body)
        assertTrue(cacheCount in 2..4, "cache_control breakpoints=$cacheCount")
    }

    @Test fun anthropicSerializesToolUseAndToolResultMessagesAndParsesNonStreamingCacheUsage() = runBlocking {
        val (client, plan) = client(ProviderKind.ANTHROPIC, SamplingConfig.of(maxOutputTokens = 120))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""
            {"type":"message","content":[{"type":"text","text":"checking"},{"type":"tool_use","id":"toolu_9","name":"weather","input":{"city":"Paris"}}],"stop_reason":"tool_use","usage":{"input_tokens":5,"output_tokens":2,"cache_creation_input_tokens":4,"cache_read_input_tokens":1}}
        """.trimIndent()))
        val request = LlmRequest.of(
            "session",
            listOf(
                LlmMessage("user", "weather in Paris?"),
                LlmMessage("assistant", "", toolCalls = listOf(LlmToolCall("toolu_8", "weather", "{\"city\":\"Rome\"}"))),
                LlmMessage("tool", "sunny", name = "weather", toolCallId = "toolu_8"),
            ),
            SamplingConfig.of(maxOutputTokens = 120),
            stream = false,
            tools = listOf(weatherTool()),
            toolChoiceMode = ToolChoiceMode.REQUIRED,
        )
        val events = client.stream(plan, request).toList()
        assertTrue(events.contains(LlmStreamEvent.TextDelta("checking")))
        val toolEvent = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>().single()
        assertEquals("toolu_9", toolEvent.id)
        assertEquals("weather", toolEvent.name)
        assertEquals("{\"city\":\"Paris\"}", toolEvent.argumentsDelta)
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(4, completed.usage?.cacheCreationInputTokens)
        assertEquals(1, completed.usage?.cacheReadInputTokens)
        val recorded = server.takeRequest()
        assertTrue(recorded.getHeader("anthropic-beta").isNullOrEmpty())
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("any", body["tool_choice"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val messages = body["messages"]!!.jsonArray
        val assistantBlocks = messages[1].jsonObject["content"]!!.jsonArray
        val toolUse = assistantBlocks.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tool_use" }.jsonObject
        assertEquals("toolu_8", toolUse["id"]!!.jsonPrimitive.content)
        assertEquals("Rome", toolUse["input"]!!.jsonObject["city"]!!.jsonPrimitive.content)
        val userBlocks = messages[2].jsonObject["content"]!!.jsonArray
        val toolResult = userBlocks.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tool_result" }.jsonObject
        assertEquals("toolu_8", toolResult["tool_use_id"]!!.jsonPrimitive.content)
        assertEquals("sunny", toolResult["content"]!!.jsonPrimitive.content)
    }

    @Test fun geminiEmitsSafetySettingsToolDeclarationsFunctionCallRoundTripAndCacheUsage() = runBlocking {
        val safety = GeminiSafetyConfig(
            defaultLevel = GeminiSafetyLevel.BLOCK_MEDIUM_AND_ABOVE,
            categoryThresholds = mapOf(GeminiHarmCategory.HARM_CATEGORY_CIVIC_INTEGRITY to GeminiSafetyLevel.OFF),
        )
        val (client, plan) = client(ProviderKind.GEMINI, SamplingConfig.of(maxOutputTokens = 90, geminiSafety = safety))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            data: {"candidates":[{"content":{"parts":[{"functionCall":{"name":"weather","args":{"city":"Paris"}},"thoughtSignature":"sig-out"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":2,"totalTokenCount":7,"cachedContentTokenCount":2}}

        """.trimIndent()))
        val toolWithSchema = LlmToolDefinition(
            name = "weather",
            description = "Get weather",
            parameters = buildJsonObject {
                put("$" + "schema", "https://json-schema.org/draft/2020-12/schema")
                put("type", "object")
                put("properties", buildJsonObject { put("city", buildJsonObject { put("type", "string") }) })
            },
        )
        val request = LlmRequest.of(
            "session",
            listOf(
                LlmMessage("system", "System"),
                LlmMessage("user", "Hi"),
                LlmMessage("assistant", "", toolCalls = listOf(LlmToolCall("gemini_call_0", "weather", "{\"city\":\"Rome\"}", thoughtSignature = "sig-123"))),
                LlmMessage("tool", "sunny", name = "weather", toolCallId = "gemini_call_0"),
                LlmMessage("user", "Next"),
            ),
            SamplingConfig.of(maxOutputTokens = 90, geminiSafety = safety),
            stream = true,
            tools = listOf(toolWithSchema),
            toolChoiceMode = ToolChoiceMode.NAMED,
            toolChoiceName = "weather",
        )
        val events = client.stream(plan, request).toList()
        val toolDelta = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>().single()
        assertEquals("weather", toolDelta.name)
        assertEquals("{\"city\":\"Paris\"}", toolDelta.argumentsDelta)
        assertEquals("sig-out", toolDelta.thoughtSignature)
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(7, completed.usage?.totalTokens)
        assertEquals(2, completed.usage?.cacheReadInputTokens)
        val recorded = server.takeRequest()
        assertTrue(recorded.path!!.contains("streamGenerateContent"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val safetySettings = body["safetySettings"]!!.jsonArray.map { it.jsonObject }
        assertEquals(5, safetySettings.size)
        val byCategory = safetySettings.associate { it["category"]!!.jsonPrimitive.content to it["threshold"]!!.jsonPrimitive.content }
        assertEquals("BLOCK_MEDIUM_AND_ABOVE", byCategory["HARM_CATEGORY_HARASSMENT"])
        assertEquals("BLOCK_MEDIUM_AND_ABOVE", byCategory["HARM_CATEGORY_HATE_SPEECH"])
        assertEquals("BLOCK_MEDIUM_AND_ABOVE", byCategory["HARM_CATEGORY_SEXUALLY_EXPLICIT"])
        assertEquals("BLOCK_MEDIUM_AND_ABOVE", byCategory["HARM_CATEGORY_DANGEROUS_CONTENT"])
        assertEquals("OFF", byCategory["HARM_CATEGORY_CIVIC_INTEGRITY"])
        val declaration = body["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray.single().jsonObject
        assertEquals("weather", declaration["name"]!!.jsonPrimitive.content)
        assertFalse(declaration["parameters"]!!.jsonObject.containsKey("$" + "schema"))
        val toolConfig = body["toolConfig"]!!.jsonObject["functionCallingConfig"]!!.jsonObject
        assertEquals("ANY", toolConfig["mode"]!!.jsonPrimitive.content)
        assertEquals("weather", toolConfig["allowedFunctionNames"]!!.jsonArray.single().jsonPrimitive.content)
        val contents = body["contents"]!!.jsonArray.map { it.jsonObject }
        val modelContents = contents.filter { it["role"]!!.jsonPrimitive.content == "model" }
        val callPart = modelContents.flatMap { it["parts"]!!.jsonArray }.map { it.jsonObject }.first { it["functionCall"] != null }
        assertEquals("weather", callPart["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("Rome", callPart["functionCall"]!!.jsonObject["args"]!!.jsonObject["city"]!!.jsonPrimitive.content)
        assertEquals("sig-123", callPart["thoughtSignature"]!!.jsonPrimitive.content)
        val responsePart = contents.flatMap { it["parts"]!!.jsonArray }.map { it.jsonObject }.first { it["functionResponse"] != null }
        assertEquals("weather", responsePart["functionResponse"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("sunny", responsePart["functionResponse"]!!.jsonObject["response"]!!.jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun anthropicDisabledCachingKeepsLegacyShapeWithoutCacheHeaders() = runBlocking {
        val (client, plan) = client(ProviderKind.ANTHROPIC, SamplingConfig.of(maxOutputTokens = 50))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""
            {"type":"message","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":1}}
        """.trimIndent()))
        val request = LlmRequest.of(
            "session",
            listOf(LlmMessage("system", "Sys"), LlmMessage("user", "Hi")),
            SamplingConfig.of(maxOutputTokens = 50),
            stream = false,
        )
        client.stream(plan, request).toList()
        val recorded = server.takeRequest()
        assertNull(recorded.getHeader("anthropic-beta"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("Sys", body["system"]!!.jsonPrimitive.content)
        assertFalse(body.toString().contains("cache_control"))
        assertEquals("Hi", body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content)
    }
}
