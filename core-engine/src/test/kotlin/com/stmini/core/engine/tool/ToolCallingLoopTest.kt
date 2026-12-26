package com.stmini.core.engine.tool

import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking as runBlockingUnbounded
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private fun runBlocking(block: suspend CoroutineScope.() -> Unit) = runBlockingUnbounded { withTimeout(10_000) { block() } }

private class ScriptedLlmClient(private val responses: List<List<LlmStreamEvent>>) : LlmClient {
    val requests = mutableListOf<LlmRequest>()

    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
        requests += request
        val batch = responses.getOrElse(requests.size - 1) { responses.last() }
        batch.forEach { emit(it) }
    }

    override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = DomainResult.Ok(emptyList())

    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> =
        DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
}

class ToolCallingLoopTest {
    private val providerId = ProviderId("provider")
    private val poolId = PoolEntryId("pool")

    private fun plan(toolCallingEnabled: Boolean = true): GenerationPlan {
        val target = ResolvedExecutionTarget.of(
            poolId, providerId, ProviderKind.OPENAI_COMPATIBLE, "https://example.test", OpenAiWireMode.CHAT_COMPLETIONS,
            "model", emptyMap(), emptySet(), SecretMaterial.of("secret"),
            SamplingConfig.of(maxOutputTokens = 128, toolCallingEnabled = toolCallingEnabled),
        )
        return GenerationPlan.of(PlanStatus.READY, listOf(target), AiRoutingConfig(maxFailoverAttempts = 1))
    }

    private fun userRequest(tools: List<LlmToolDefinition> = emptyList()) = LlmRequest.of(
        "session", listOf(LlmMessage("user", "hello")), SamplingConfig.of(), stream = true, tools = tools,
    )

    private fun completed(usage: TokenUsage?, finish: String? = "stop") =
        LlmStreamEvent.Completed(providerId, poolId, "model", finish, usage)

    @Test fun singleRoundForwardsStreamingTextAndAccumulatesUsage() = runBlocking {
        val client = ScriptedLlmClient(listOf(listOf(
            LlmStreamEvent.ThinkingDelta("plan "),
            LlmStreamEvent.TextDelta("Hel"),
            LlmStreamEvent.TextDelta("lo"),
            completed(TokenUsage(10, 5, 15, cacheReadInputTokens = 3)),
        )))
        val forwarded = mutableListOf<String>()
        val result = ToolCallingLoop(client).execute(plan(), userRequest(), maxIterations = 8) { event ->
            when (event) {
                is LlmStreamEvent.TextDelta -> forwarded += "text:" + event.text
                is LlmStreamEvent.ThinkingDelta -> forwarded += "thinking:" + event.text
                else -> Unit
            }
        }
        assertEquals("Hello", result.text)
        assertEquals("Hello", result.finalText)
        assertEquals("plan ", result.thinking)
        assertTrue(result.trace.isEmpty())
        assertEquals(1, result.iterations)
        assertFalse(result.stoppedByMaxIterations)
        assertNull(result.failure)
        assertTrue(result.succeeded)
        assertEquals("stop", result.finishReason)
        assertEquals(15, result.usage?.totalTokens)
        assertEquals(3, result.usage?.cacheReadInputTokens)
        assertEquals(listOf("thinking:plan ", "text:Hel", "text:lo"), forwarded)
        assertEquals(1, client.requests.size)
        assertTrue(client.requests.single().tools.isEmpty())
    }

    @Test fun multiRoundExecutesToolsInOrderFeedsMessagesBackAndMergesUsage() = runBlocking {
        val registry = LlmToolRegistry()
        registry.register("weather", "Get weather", buildJsonObject { put("type", "object") }) { "sunny" }
        registry.register(
            LlmToolDefinition("lookup", "Lookup", buildJsonObject { put("type", "object") }),
        ) { call -> LlmToolResult(call.id, call.name, "found:" + call.arguments, isError = false) }
        val client = ScriptedLlmClient(listOf(
            listOf(
                LlmStreamEvent.ThinkingDelta("t1 "),
                LlmStreamEvent.TextDelta("Let me check. "),
                LlmStreamEvent.ToolCallDelta(0, "call_1", "weather", "{\"city\":"),
                LlmStreamEvent.ToolCallDelta(0, null, null, "\"Rome\"}"),
                LlmStreamEvent.ToolCallDelta(1, "call_2", "lookup", "{\"q\":\"cats\"}"),
                completed(TokenUsage(10, 5, 15, cacheCreationInputTokens = 2), "tool_calls"),
            ),
            listOf(
                LlmStreamEvent.ThinkingDelta("t2"),
                LlmStreamEvent.TextDelta("It is sunny"),
                completed(TokenUsage(20, 8, 28, cacheReadInputTokens = 12)),
            ),
        ))
        val result = ToolCallingLoop(client, registry).execute(
            plan(), userRequest(),
            ToolCallingOptions(maxIterations = 8, toolChoiceMode = ToolChoiceMode.REQUIRED),
        )
        assertEquals("Let me check. It is sunny", result.text)
        assertEquals("It is sunny", result.finalText)
        assertEquals("t1 t2", result.thinking)
        assertEquals(2, result.iterations)
        assertFalse(result.stoppedByMaxIterations)
        assertNull(result.failure)
        assertEquals(2, result.trace.size)
        assertEquals("call_1", result.trace[0].toolCallId)
        assertEquals("weather", result.trace[0].toolName)
        assertEquals("{\"city\":\"Rome\"}", result.trace[0].arguments)
        assertEquals("sunny", result.trace[0].result)
        assertFalse(result.trace[0].isError)
        assertEquals("found:{\"q\":\"cats\"}", result.trace[1].result)
        assertEquals(43, result.usage?.totalTokens)
        assertEquals(30, result.usage?.promptTokens)
        assertEquals(13, result.usage?.completionTokens)
        assertEquals(2, result.usage?.cacheCreationInputTokens)
        assertEquals(12, result.usage?.cacheReadInputTokens)

        assertEquals(2, client.requests.size)
        assertEquals(listOf("weather", "lookup"), client.requests[0].tools.map { it.name })
        assertEquals(ToolChoiceMode.REQUIRED, client.requests[0].toolChoiceMode)
        val secondMessages = client.requests[1].messages
        assertEquals(4, secondMessages.size)
        val assistantToolMessage = secondMessages[1]
        assertEquals("assistant", assistantToolMessage.role)
        assertEquals(2, assistantToolMessage.toolCalls.size)
        assertEquals("{\"city\":\"Rome\"}", assistantToolMessage.toolCalls[0].arguments)
        assertEquals("lookup", assistantToolMessage.toolCalls[1].name)
        val firstToolResult = secondMessages[2]
        assertEquals("tool", firstToolResult.role)
        assertEquals("call_1", firstToolResult.toolCallId)
        assertEquals("weather", firstToolResult.name)
        assertEquals("sunny", firstToolResult.content)
        assertEquals("call_2", secondMessages[3].toolCallId)
    }

    @Test fun toolExceptionAndUnknownToolBecomeStructuredErrorsWithoutCrashing() = runBlocking {
        val registry = LlmToolRegistry()
        registry.register("explode", "Fails") { throw IllegalStateException("kaboom") }
        val client = ScriptedLlmClient(listOf(
            listOf(
                LlmStreamEvent.ToolCallDelta(0, "c1", "explode", "{}"),
                LlmStreamEvent.ToolCallDelta(1, "c2", "missing_tool", "{}"),
                completed(TokenUsage(4, 2, 6), "tool_calls"),
            ),
            listOf(LlmStreamEvent.TextDelta("recovered"), completed(TokenUsage(5, 1, 6))),
        ))
        val result = ToolCallingLoop(client, registry).execute(plan(), userRequest())
        assertNull(result.failure)
        assertEquals("recovered", result.text)
        assertEquals(2, result.iterations)
        assertEquals(2, result.trace.size)
        assertTrue(result.trace[0].isError)
        assertTrue(result.trace[0].result.contains("kaboom"), result.trace[0].result)
        assertTrue(result.trace[0].result.contains("\"error\""), result.trace[0].result)
        assertTrue(result.trace[1].isError)
        assertTrue(result.trace[1].result.contains("Unknown tool"), result.trace[1].result)
        val toolMessages = client.requests[1].messages.filter { it.role == "tool" }
        assertEquals(2, toolMessages.size)
        assertTrue(toolMessages[0].content.contains("kaboom"))
        assertTrue(toolMessages[1].content.contains("missing_tool"))
        assertEquals(12, result.usage?.totalTokens)
    }

    @Test fun maxIterationsStopsRepeatedToolCalls() = runBlocking {
        val registry = LlmToolRegistry()
        var executions = 0
        registry.register("loop", "Always called") { executions++; "again" }
        val endless = listOf(
            LlmStreamEvent.TextDelta("step "),
            LlmStreamEvent.ToolCallDelta(0, "loop_1", "loop", "{}"),
            completed(TokenUsage(1, 1, 2), "tool_calls"),
        )
        val client = ScriptedLlmClient(listOf(endless))
        val result = ToolCallingLoop(client, registry).execute(plan(), userRequest(), maxIterations = 3)
        assertEquals(3, result.iterations)
        assertTrue(result.stoppedByMaxIterations)
        assertTrue(result.reachedMaxIterations)
        assertNull(result.failure)
        assertEquals(3, client.requests.size)
        assertEquals(3, executions)
        assertEquals(3, result.trace.size)
        assertEquals(6, result.usage?.totalTokens)
        assertTrue(result.text.contains("step"))
    }

    @Test fun disabledToolCallingOmitsToolsFromRequests() = runBlocking {
        val registry = LlmToolRegistry()
        registry.register("weather", "Get weather") { "sunny" }
        val tool = LlmToolDefinition("weather", "Get weather", JsonObject(emptyMap()))
        val client = ScriptedLlmClient(listOf(listOf(LlmStreamEvent.TextDelta("plain"), completed(TokenUsage(1, 1, 2)))))
        val result = ToolCallingLoop.execute(
            llmClient = client,
            plan = plan(toolCallingEnabled = false),
            request = userRequest(listOf(tool)),
            registry = registry,
        )
        assertEquals("plain", result.text)
        assertEquals(1, result.iterations)
        assertTrue(result.trace.isEmpty())
        assertTrue(client.requests.single().tools.isEmpty())
    }
}
