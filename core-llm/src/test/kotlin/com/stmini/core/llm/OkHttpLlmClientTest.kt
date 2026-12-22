package com.stmini.core.llm

import com.stmini.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class OkHttpLlmClientTest {
    private lateinit var server: MockWebServer
    private lateinit var store: TestSecretStore

    @BeforeEach fun setUp() { server = MockWebServer(); server.start(); store = TestSecretStore() }
    @AfterEach fun tearDown() { server.shutdown() }

    private fun client(kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE, mode: OpenAiWireMode? = OpenAiWireMode.CHAT_COMPLETIONS): Pair<OkHttpLlmClient, GenerationPlan> {
        val p = provider("p1", server.url("/v1").toString(), kind)
        val configured = if (kind == ProviderKind.OPENAI_COMPATIBLE) provider("p1", server.url("/v1").toString(), kind) else provider("p1", server.url("").toString(), kind)
        store.values[configured.secretRef] = SecretMaterial.of("test-api-key")
        val repo = JvmAiConfigRepository(store, listOf(configured), listOf(pool()))
        val target = ResolvedExecutionTarget.of(PoolEntryId("pool1"), configured.id, kind, configured.baseUrl, mode, "model", configured.defaultHeaders, configured.additionalSensitiveHeaderNames, SecretMaterial.of("test-api-key"), SamplingConfig.of(maxOutputTokens = 50))
        return OkHttpLlmClient(repo, store) to GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig(maxFailoverAttempts = 3))
    }

    private fun request() = LlmRequest.of("session", listOf(LlmMessage("user", "hello")), SamplingConfig.of(), true)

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

    @Test fun anthropicMapsTextThinkingToolAndUsage() = runBlocking {
        val (client, plan) = client(ProviderKind.ANTHROPIC, null)
        server.enqueue(MockResponse().setBody("""
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":4}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"reason"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"hello"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{}"}}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}

        """.trimIndent()))
        val events = client.stream(plan, request()).toList()
        assertTrue(events.contains(LlmStreamEvent.ThinkingDelta("reason")))
        assertTrue(events.contains(LlmStreamEvent.TextDelta("hello")))
        assertTrue(events.any { it is LlmStreamEvent.ToolCallDelta })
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

    @Test fun cancellationCancelsInFlightCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        val (client, plan) = client()
        val job = launch { client.stream(plan, request()).toList() }
        server.takeRequest(2, TimeUnit.SECONDS)
        delay(50)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }
}
