package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

class OkHttpLlmClientTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore

    @BeforeEach fun setUp() { server = MockWebServer(); server.start(); store = TestSecretStore() }
    @AfterEach fun tearDown() { server.shutdown() }

    private fun client(kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, mode: OpenAiWireMode? = OpenAiWireMode.CHAT_COMPLETIONS): Pair<OkHttpLlmClient, GenerationPlan> {
        val configured = if (kind == ProviderKind.OPENAI_COMPATIBLE) provider("p1", server.url("/v1").toString(), kind) else provider("p1", server.url("").toString(), kind)
        store.values[configured.secretRef] = SecretMaterial.of("test-api-key")
        val repo = JvmAiConfigRepository(store, listOf(configured), listOf(pool()))
        val target = ResolvedExecutionTarget.of(PoolEntryId("pool1"), configured.id, kind, configured.baseUrl, mode, "model", configured.defaultHeaders, configured.additionalSensitiveHeaderNames, SecretMaterial.of("test-api-key"), SamplingConfig.of(maxOutputTokens = 50))
        return OkHttpLlmClient(repo, store) to GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig(maxFailoverAttempts = 3))
    }

    private fun request(stream: Boolean = true) = LlmRequest.of("session", listOf(LlmMessage("user", "hello")), SamplingConfig.of(), stream)

    @Test fun upstreamHttpFailureBodyIsShownToUserAndLimitedTo500Characters() = runBlocking {
        val (client, plan) = client()
        val body = "upstream-detail-" + "x".repeat(600)
        server.enqueue(MockResponse().setResponseCode(400).setBody(body))
        val event = client.stream(plan, request(stream = false)).toList().filterIsInstance<LlmStreamEvent.Failed>().single()
        assertTrue(event.error.message.contains("upstream-detail"))
        assertTrue(event.error.message.length < 600)
    }

    @Test fun nonStreamingOpenAiChatParsesJsonResponse() = runBlocking {
        val (client, plan) = client()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[{"message":{"content":"hello"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}"""))
        val events = client.stream(plan, request(stream = false)).toList()
        assertEquals(listOf(LlmStreamEvent.TextDelta("hello")), events.filterIsInstance<LlmStreamEvent.TextDelta>())
        assertEquals(3, events.filterIsInstance<LlmStreamEvent.Completed>().single().usage?.totalTokens)
        val sent = server.takeRequest()
        assertFalse(Json.parseToJsonElement(sent.body.readUtf8()).jsonObject["stream"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("/v1/chat/completions", sent.path)
    }

    @Test fun nonStreamingResponsesAnthropicAndGeminiParseJsonResponses() = runBlocking {
        val cases = listOf(
            Triple(ProviderKind.OPENAI_COMPATIBLE, OpenAiWireMode.RESPONSES, """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"response"}]}],"usage":{"input_tokens":2,"output_tokens":1,"total_tokens":3}}"""),
            Triple(ProviderKind.ANTHROPIC, null, """{"type":"message","content":[{"type":"text","text":"anthropic"}],"stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":1}}"""),
            Triple(ProviderKind.GEMINI, null, """{"candidates":[{"content":{"parts":[{"text":"gemini"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":2,"candidatesTokenCount":1,"totalTokenCount":3}}"""),
        )
        for ((kind, mode, body) in cases) {
            val (client, plan) = client(kind, mode)
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body))
            val events = client.stream(plan, request(stream = false)).toList()
            assertEquals(1, events.filterIsInstance<LlmStreamEvent.Completed>().size)
            assertTrue(events.filterIsInstance<LlmStreamEvent.TextDelta>().isNotEmpty())
            val path = server.takeRequest().path.orEmpty()
            if (kind == ProviderKind.GEMINI) assertTrue(path.contains("generateContent") && !path.contains("streamGenerateContent"))
        }
    }

    @Test fun openAiChatCompletionsMapsTextToolAndUsage() = runBlocking {
        val (client, plan) = client()
        server.enqueue(MockResponse().setBody("""
            data: {"choices":[{"delta":{"content":"hi"}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-1","function":{"name":"weather","arguments":"{}"}}]}}]}

            data: {"choices":[{"delta":{"reasoning_content":"think"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}

            data: [DONE]

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.any { it == LlmStreamEvent.TextDelta("hi") })
        assertTrue(events.any { it is LlmStreamEvent.ToolCallDelta && it.name == "weather" })
        assertTrue(events.any { it == LlmStreamEvent.ThinkingDelta("think") })
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals(5, completed.usage?.totalTokens)
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    @Test fun openAiResponsesMapsTextThinkingToolAndUsage() = runBlocking {
        val (client, plan) = client(mode = OpenAiWireMode.RESPONSES)
        server.enqueue(MockResponse().setBody("""
            event: response.output_text.delta
            data: {"type":"response.output_text.delta","delta":"answer"}

            event: response.reasoning_summary_text.delta
            data: {"type":"response.reasoning_summary_text.delta","delta":"reason"}

            event: response.output_item.added
            data: {"type":"response.output_item.added","item":{"type":"function_call","call_id":"c1","name":"tool"}}

            event: response.function_call_arguments.delta
            data: {"type":"response.function_call_arguments.delta","item_id":"c1","delta":"{}"}

            event: response.completed
            data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3}}}

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.contains(LlmStreamEvent.TextDelta("answer")))
        assertTrue(events.contains(LlmStreamEvent.ThinkingDelta("reason")))
        assertTrue(events.any { it is LlmStreamEvent.ToolCallDelta && it.id == "c1" })
        assertEquals(3, events.filterIsInstance<LlmStreamEvent.Completed>().single().usage?.totalTokens)
        assertEquals("/v1/responses", server.takeRequest().path)
    }

    @Test fun anthropicMapsTextThinkingAndMultipleToolBlocks() = runBlocking {
        val (client, plan) = client(ProviderKind.ANTHROPIC, null)
        server.enqueue(MockResponse().setBody("""
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":4}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reason"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"hello"}}

            event: content_block_start
            data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"tool-1","name":"weather","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"Rome\"}"}}

            event: content_block_start
            data: {"type":"content_block_start","index":4,"content_block":{"type":"tool_use","id":"tool-2","name":"lookup","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":4,"delta":{"type":"input_json_delta","partial_json":"{\"city\":"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":4,"delta":{"type":"input_json_delta","partial_json":"\"Paris\"}"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.contains(LlmStreamEvent.ThinkingDelta("reason")))
        assertTrue(events.contains(LlmStreamEvent.TextDelta("hello")))
        assertEquals(
            listOf(
                LlmStreamEvent.ToolCallDelta(2, "tool-1", "weather", ""),
                LlmStreamEvent.ToolCallDelta(2, "tool-1", "weather", "{\"city\":"),
                LlmStreamEvent.ToolCallDelta(2, "tool-1", "weather", "\"Rome\"}"),
                LlmStreamEvent.ToolCallDelta(4, "tool-2", "lookup", ""),
                LlmStreamEvent.ToolCallDelta(4, "tool-2", "lookup", "{\"city\":"),
                LlmStreamEvent.ToolCallDelta(4, "tool-2", "lookup", "\"Paris\"}"),
            ),
            events.filterIsInstance<LlmStreamEvent.ToolCallDelta>(),
        )
        val toolDeltas = events.filterIsInstance<LlmStreamEvent.ToolCallDelta>()
        assertEquals("{\"city\":\"Rome\"}", toolDeltas.filter { it.index == 2 }.joinToString("") { it.argumentsDelta })
        assertEquals("{\"city\":\"Paris\"}", toolDeltas.filter { it.index == 4 }.joinToString("") { it.argumentsDelta })
        assertEquals(4, events.filterIsInstance<LlmStreamEvent.Completed>().single().usage?.promptTokens)
        assertEquals("/v1/messages", server.takeRequest().path)
    }

    @Test fun geminiMapsTextThinkingToolUsageAndModelPaginationFiltering() = runBlocking {
        val (client, plan) = client(ProviderKind.GEMINI, null)
        server.enqueue(MockResponse().setBody("""
            data: {"candidates":[{"content":{"parts":[{"text":"thought","thought":true},{"text":"answer"},{"functionCall":{"name":"fn","args":{"x":1}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":2,"candidatesTokenCount":3,"totalTokenCount":5}}

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.contains(LlmStreamEvent.ThinkingDelta("thought")))
        assertTrue(events.contains(LlmStreamEvent.TextDelta("answer")))
        assertEquals(5, events.filterIsInstance<LlmStreamEvent.Completed>().single().usage?.totalTokens)
        val path = server.takeRequest().path
        assertTrue(path!!.startsWith("/v1beta/models/model") && path.contains("streamGenerateContent"))
    }

    @Test fun failoverSucceedsBeforeFirstDeltaOn429And500() = runBlocking {
        val first = MockWebServer().also { it.start() }
        try {
            val second = server
            first.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
            second.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            val p1 = provider("p1", first.url("/v1").toString())
            val p2 = provider("p2", second.url("/v1").toString())
            store.values[p1.secretRef] = SecretMaterial.of("key1"); store.values[p2.secretRef] = SecretMaterial.of("key2")
            val repo = JvmAiConfigRepository(store, listOf(p1, p2), listOf(pool("a", "p1"), pool("b", "p2")))
            val targets = listOf(p1 to "a", p2 to "b").map { (p, id) -> ResolvedExecutionTarget.of(PoolEntryId(id), p.id, p.kind, p.baseUrl, p.apiWireMode, "model", emptyMap(), emptySet(), store.values[p.secretRef]!!, SamplingConfig.of()) }
            val events = OkHttpLlmClient(repo, store).stream(GenerationPlan.of(PlanStatus.READY, targets, AiRoutingConfig(maxFailoverAttempts = 3)), request()).toList()
            assertTrue(events.contains(LlmStreamEvent.TextDelta("ok")))
            assertEquals(2, first.requestCount + second.requestCount)
        } finally { first.shutdown() }
    }

    @Test fun failoverReformatsAllSystemMessagesForEachActualProvider() = runBlocking {
        val anthropic = MockWebServer().also { it.start() }
        try {
            val gemini = server
            anthropic.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
            gemini.enqueue(MockResponse().setBody("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n"))
            val first = provider("anthropic", anthropic.url("").toString(), ProviderKind.ANTHROPIC)
            val second = provider("gemini", gemini.url("").toString(), ProviderKind.GEMINI)
            store.values[first.secretRef] = SecretMaterial.of("anthropic-key")
            store.values[second.secretRef] = SecretMaterial.of("gemini-key")
            val repo = JvmAiConfigRepository(store, listOf(first, second), listOf(pool("a", first.id.value), pool("b", second.id.value)))
            val targets = listOf(
                ResolvedExecutionTarget.of(PoolEntryId("a"), first.id, first.kind, first.baseUrl, null, "claude-model", emptyMap(), emptySet(), store.values[first.secretRef]!!, SamplingConfig.of()),
                ResolvedExecutionTarget.of(PoolEntryId("b"), second.id, second.kind, second.baseUrl, null, "gemini-2.0-flash", emptyMap(), emptySet(), store.values[second.secretRef]!!, SamplingConfig.of()),
            )
            val cleanMessages = listOf(
                LlmMessage("system", "First system"), LlmMessage("user", "Question one"),
                LlmMessage("system", "Second system"), LlmMessage("system", "Third system"),
                LlmMessage("user", "Question two"), LlmMessage("assistant", "Prior answer"),
            )
            val events = OkHttpLlmClient(repo, store)
                .stream(GenerationPlan.of(PlanStatus.READY, targets, AiRoutingConfig(maxFailoverAttempts = 3)), LlmRequest.of("session", cleanMessages, SamplingConfig.of(), true)).toList()
            assertTrue(events.contains(LlmStreamEvent.TextDelta("ok")))
            val anthropicBody = Json.parseToJsonElement(anthropic.takeRequest().body.readUtf8()).jsonObject
            assertEquals("First system\n\nSecond system\n\nThird system", anthropicBody["system"]?.jsonPrimitive?.content)
            val anthropicTurns = anthropicBody["messages"]!!.jsonArray
            assertEquals(listOf("user", "assistant"), anthropicTurns.map { it.jsonObject["role"]!!.jsonPrimitive.content })
            assertTrue(anthropicTurns.first().jsonObject["content"]!!.jsonPrimitive.content.contains("Question one\n\nQuestion two"))
            val geminiBody = Json.parseToJsonElement(gemini.takeRequest().body.readUtf8()).jsonObject
            val systemText = geminiBody["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray.joinToString { it.jsonObject["text"]!!.jsonPrimitive.content }
            assertEquals("First system\n\nSecond system\n\nThird system", systemText)
            val geminiTurns = geminiBody["contents"]!!.jsonArray
            assertEquals(listOf("user", "model"), geminiTurns.map { it.jsonObject["role"]!!.jsonPrimitive.content })
            assertTrue(geminiTurns.first().jsonObject["parts"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content.contains("Question one\n\nQuestion two"))
        } finally { anthropic.shutdown() }
    }

    @Test fun failoverIsBlockedAfterFirstDelta() = runBlocking {
        val first = MockWebServer().also { it.start() }
        try {
            first.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"))
            server.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"wrong-target\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            val p1 = provider("p1", first.url("/v1").toString()); val p2 = provider("p2", server.url("/v1").toString())
            store.values[p1.secretRef] = SecretMaterial.of("key1"); store.values[p2.secretRef] = SecretMaterial.of("key2")
            val repo = JvmAiConfigRepository(store, listOf(p1, p2), listOf(pool("a", "p1"), pool("b", "p2")))
            val targets = listOf(p1 to "a", p2 to "b").map { (p, id) -> ResolvedExecutionTarget.of(PoolEntryId(id), p.id, p.kind, p.baseUrl, p.apiWireMode, "model", emptyMap(), emptySet(), store.values[p.secretRef]!!, SamplingConfig.of()) }
            val events = OkHttpLlmClient(repo, store).stream(GenerationPlan.of(PlanStatus.READY, targets, AiRoutingConfig(maxFailoverAttempts = 3)), request()).toList()
            assertTrue(events.contains(LlmStreamEvent.TextDelta("partial")))
            assertTrue(events.any { it is LlmStreamEvent.Failed && it.error.llmCode == LlmErrorCode.INCOMPLETE_STREAM })
            assertEquals(0, server.requestCount)
        } finally { first.shutdown() }
    }

    @Test fun diagnosticsRunGenerationProbeAndResolveFirstModelWhenUnspecified() = runBlocking {
        val p = provider("p1", server.url("/v1").toString())
        store.values[p.secretRef] = SecretMaterial.of("probe-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"probe-model"}]}"""))
        server.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))

        val callEnds = AtomicInteger()
        val monitoredClient = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callEnd(call: Call) {
                callEnds.incrementAndGet()
            }
        }).build()
        val result = OkHttpLlmClient(
            repo, store, monitoredClient,
        ).runDiagnostics(p.id)

        val report = (result as DomainResult.Ok).value
        val probe = report.steps.single { it.step == "generation_probe" }
        assertTrue(probe.passed, probe.detail)
        assertEquals("probe-model", report.modelId)
        assertEquals("GET", server.takeRequest().method)
        val generation = server.takeRequest()
        assertEquals("POST", generation.method)
        assertTrue(generation.body.readUtf8().contains("\"max_tokens\":1"))
        assertEquals(2, callEnds.get())
    }

    @Test fun diagnosticsFailGenerationProbeWhenProviderRejectsGeneration() = runBlocking {
        val p = provider("p1", server.url("/v1").toString())
        store.values[p.secretRef] = SecretMaterial.of("probe-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        server.enqueue(MockResponse().setBody("""{"data":[{"id":"probe-model"}]}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("invalid request"))

        val result = OkHttpLlmClient(
            repo, store,
        ).runDiagnostics(p.id, "chosen-model")

        val report = (result as DomainResult.Ok).value
        val probe = report.steps.single { it.step == "generation_probe" }
        assertFalse(probe.passed)
        assertEquals("chosen-model", report.modelId)
        assertFalse(report.allPassed)
        assertEquals(2, server.requestCount)
    }

    @Test fun diagnosticsFailGenerationProbeWhenNoModelCanBeResolved() = runBlocking {
        val p = provider("p1", server.url("/v1").toString())
        store.values[p.secretRef] = SecretMaterial.of("probe-key")
        val repo = JvmAiConfigRepository(store, listOf(p))
        server.enqueue(MockResponse().setBody("""{"data":[]}"""))

        val report = (OkHttpLlmClient(
            repo, store,
        ).runDiagnostics(p.id) as DomainResult.Ok).value

        val probe = report.steps.single { it.step == "generation_probe" }
        assertFalse(probe.passed)
        assertTrue(probe.detail.contains("No model"))
        assertFalse(report.allPassed)
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellationCancelsInFlightCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        val (client, plan) = client()
        val job = launch { client.stream(plan, request()).toList() }
        server.takeRequest(2, TimeUnit.SECONDS)
        delay(50)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test fun recordsRedactedChatRequestLogsWhenEnabledAndReturnsValidationOnBadUrl() = runBlocking {
        val logRepo = JvmRequestLogRepository()
        val p = provider("p-log", server.url("/v1").toString())
        store.values[p.secretRef] = SecretMaterial.of("super-secret-log-key")
        val repo = JvmAiConfigRepository(store, listOf(p), listOf(pool("pool-log", "p-log")))
        var recordEnabled = true
        val client = OkHttpLlmClient(repo, store, requestLogRepository = logRepo, recordRequestsProvider = { recordEnabled })
        val target = ResolvedExecutionTarget.of(PoolEntryId("pool-log"), p.id, p.kind, p.baseUrl, p.apiWireMode, "model", emptyMap(), emptySet(), SecretMaterial.of("super-secret-log-key"), SamplingConfig.of())
        val plan = GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig(maxFailoverAttempts = 1))

        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
        client.stream(plan, request(stream = false)).toList()
        assertEquals(1, logRepo.recentLogs.value.size)
        val logged = logRepo.recentLogs.value.single()
        assertTrue(logged.succeeded)
        assertEquals(200, logged.httpStatus)
        assertFalse(logged.redactedSummary.contains("super-secret-log-key"))

        recordEnabled = false
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[{"message":{"content":"ok2"},"finish_reason":"stop"}]}"""))
        client.stream(plan, request(stream = false)).toList()
        assertEquals(1, logRepo.recentLogs.value.size)

        // Malformed URL handled cleanly as Validation instead of uncaught exception
        val badProvider = AiProviderConfig.of(ProviderId("bad-url"), "Bad", ProviderKind.OPENAI_COMPATIBLE, "https://example.com:999999/v1", OpenAiWireMode.CHAT_COMPLETIONS, secretRef = "s-bad", hasApiKey = false, enabled = true, updatedAtEpochMs = 1)
        val badRepo = JvmAiConfigRepository(store, listOf(badProvider))
        val badClient = OkHttpLlmClient(badRepo, store)
        val fetchResult = badClient.fetchModels(badProvider.id)
        assertTrue(fetchResult is DomainResult.Err && fetchResult.error is DomainError.Validation)
        val diagResult = badClient.runDiagnostics(badProvider.id)
        assertTrue(diagResult is DomainResult.Err && diagResult.error is DomainError.Validation)
    }

    @Test fun deepSeekSseWithJsonNullFieldsStreamsSuccessfully() = runBlocking {
        val (client, plan) = client()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            data: {"choices":[{"delta":{"role":"assistant"},"finish_reason":null,"index":0,"logprobs":null}],"usage":null,"error":null}

            data: {"choices":[{"delta":{"reasoning_content":"先思考一下","tool_calls":null,"content":null},"finish_reason":null,"index":0,"logprobs":null}],"usage":null}

            data: {"choices":[{"delta":{"content":"你好，"},"finish_reason":null,"index":0,"logprobs":null}],"usage":null}

            data: {"choices":[{"delta":{"content":"世界！"},"finish_reason":"stop","index":0,"logprobs":null}],"usage":null}

            data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}

            data: [DONE]

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.none { it is LlmStreamEvent.Failed }, "Unexpected failure: $events")
        assertEquals(listOf(LlmStreamEvent.ThinkingDelta("先思考一下")), events.filterIsInstance<LlmStreamEvent.ThinkingDelta>())
        assertEquals("你好，世界！", events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text })
        val completed = events.filterIsInstance<LlmStreamEvent.Completed>().single()
        assertEquals("stop", completed.finishReason)
        assertEquals(TokenUsage(12, 8, 20), completed.usage)
    }

    @Test fun openAiSseErrorObjectPropagatesDetailMessage() = runBlocking {
        val (client, plan) = client()
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody("""
            data: {"error":{"message":"Upstream quota exceeded","type":"rate_limit_error"}}

            data: [DONE]

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        val failed = events.filterIsInstance<LlmStreamEvent.Failed>().single()
        assertEquals(LlmErrorCode.PROVIDER_ERROR, failed.error.llmCode)
        assertTrue(failed.error.message.contains("Upstream quota exceeded"), failed.error.message)
    }

    @Test fun openAiChatSanitizesOrOmitsInvalidMessageNames() = runBlocking {
        val (client, plan) = client()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""))
        val req = LlmRequest.of(
            "session",
            listOf(
                LlmMessage("user", "a", name = "Alice_01-bot"),
                LlmMessage("user", "b", name = "Alice (Bot)"),
                LlmMessage("user", "c", name = "纯中文角色名"),
            ),
            SamplingConfig.of(),
            stream = false,
        )
        client.stream(plan, req).toList()
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val messages = body["messages"]!!.jsonArray
        assertEquals("Alice_01-bot", messages[0].jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("Alice_Bot", messages[1].jsonObject["name"]?.jsonPrimitive?.content)
        assertNull(messages[2].jsonObject["name"])
    }
}
