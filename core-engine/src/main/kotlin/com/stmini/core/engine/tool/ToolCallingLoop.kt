package com.stmini.core.engine.tool

import com.stmini.core.model.DomainError
import com.stmini.core.model.GenerationPlan
import com.stmini.core.model.LlmClient
import com.stmini.core.model.LlmMessage
import com.stmini.core.model.LlmRequest
import com.stmini.core.model.LlmStreamEvent
import com.stmini.core.model.LlmToolCall
import com.stmini.core.model.LlmToolDefinition
import com.stmini.core.model.LlmToolResult
import com.stmini.core.model.LlmTokenLogprob
import com.stmini.core.model.LlmUsage
import com.stmini.core.model.TokenUsage
import com.stmini.core.model.ToolChoiceMode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-Kotlin tool registry shared by the tool calling loop.
 * Executors are suspend functions so host bridges can delegate to STscript, runtime APIs or UI without blocking.
 */
class LlmToolRegistry {
    private class Entry(
        val definition: LlmToolDefinition,
        val executor: suspend (LlmToolCall) -> LlmToolResult,
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun register(definition: LlmToolDefinition, executor: suspend (LlmToolCall) -> LlmToolResult) {
        entries[definition.name] = Entry(definition, executor)
    }

    @Synchronized
    fun register(
        name: String,
        description: String = "",
        parameters: JsonObject = JsonObject(mapOf("type" to JsonPrimitive("object"))),
        executor: suspend (LlmToolCall) -> String,
    ) {
        val definition = LlmToolDefinition(name = name, description = description, parameters = parameters)
        entries[name] = Entry(definition) { call -> LlmToolResult(call.id, name, executor(call), isError = false) }
    }

    @Synchronized
    fun find(name: String): LlmToolDefinition? = entries[name]?.definition

    @Synchronized
    operator fun get(name: String): LlmToolDefinition? = entries[name]?.definition

    @Synchronized
    fun definitions(): List<LlmToolDefinition> = entries.values.map { it.definition }

    @Synchronized
    fun unregister(name: String): Boolean = entries.remove(name) != null

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @get:Synchronized
    val size: Int
        get() = entries.size

    suspend fun execute(call: LlmToolCall): LlmToolResult {
        val entry = synchronized(this) { entries[call.name] }
        if (entry == null) {
            return LlmToolResult(
                toolCallId = call.id,
                name = call.name,
                content = errorPayload("Unknown tool: " + call.name, call.name),
                isError = true,
            )
        }
        return try {
            val result = entry.executor(call)
            result.copy(
                toolCallId = result.toolCallId.ifBlank { call.id },
                name = result.name.ifBlank { call.name },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LlmToolResult(
                toolCallId = call.id,
                name = call.name,
                content = errorPayload("Tool execution failed: " + (error.message ?: error.javaClass.simpleName), call.name),
                isError = true,
            )
        }
    }

    private fun errorPayload(message: String, tool: String): String = buildJsonObject {
        put("error", message)
        put("tool", tool)
    }.toString()
}

data class ToolCallingOptions(
    val maxIterations: Int = ToolCallingLoop.DEFAULT_MAX_ITERATIONS,
    val toolChoiceMode: ToolChoiceMode? = null,
    val toolChoiceName: String? = null,
    val forwardStreamEvents: Boolean = true,
)

/** One assistant tool invocation and its structured result. */
data class ToolCallTrace(
    val iteration: Int,
    val toolCallId: String,
    val toolName: String,
    val arguments: String,
    val result: String,
    val isError: Boolean = false,
    val thoughtSignature: String? = null,
)

data class ToolCallingResult(
    val text: String,
    val thinking: String,
    val trace: List<ToolCallTrace>,
    val usage: LlmUsage?,
    val finishReason: String?,
    val iterations: Int,
    val stoppedByMaxIterations: Boolean = false,
    val failure: DomainError.LlmFailure? = null,
    val logprobs: List<LlmTokenLogprob> = emptyList(),
    val finalText: String = text,
) {
    val traces: List<ToolCallTrace> get() = trace
    val succeeded: Boolean get() = failure == null
    val reachedMaxIterations: Boolean get() = stoppedByMaxIterations
}

/**
 * Decoupled multi-turn tool calling orchestrator.
 * Collects assistant text/thinking/tool calls, executes registered tools sequentially and feeds
 * assistant tool_use + tool result messages back into the conversation until the model answers
 * without tools or [maxIterations] is reached (default 8, guarding against infinite loops).
 */
class ToolCallingLoop(
    private val llmClient: LlmClient,
    private val registry: LlmToolRegistry = LlmToolRegistry(),
) {
    suspend fun execute(
        plan: GenerationPlan,
        request: LlmRequest,
        maxIterations: Int = DEFAULT_MAX_ITERATIONS,
        onEvent: (suspend (LlmStreamEvent) -> Unit)? = null,
    ): ToolCallingResult = execute(plan, request, ToolCallingOptions(maxIterations = maxIterations), onEvent)

    suspend fun execute(
        plan: GenerationPlan,
        request: LlmRequest,
        options: ToolCallingOptions,
        onEvent: (suspend (LlmStreamEvent) -> Unit)? = null,
    ): ToolCallingResult {
        val maxIterations = options.maxIterations.coerceAtLeast(1)
        val registeredTools = registry.definitions()
        val toolsEnabled = plan.targets.any { it.sampling.toolCallingEnabled }
        val effectiveTools = if (!toolsEnabled) emptyList() else registeredTools.ifEmpty { request.tools }
        val messages = request.messages.toMutableList()
        val trace = ArrayList<ToolCallTrace>()
        val totalText = StringBuilder()
        val totalThinking = StringBuilder()
        var lastText = ""
        var usage: LlmUsage? = null
        var finishReason: String? = null
        val logprobs = ArrayList<LlmTokenLogprob>()
        var iterations = 0
        var stoppedByMaxIterations = false
        var failure: DomainError.LlmFailure? = null

        var iteration = 1
        while (iteration <= maxIterations) {
            iterations = iteration
            val iterationRequest = LlmRequest.of(
                sessionKey = request.sessionKey,
                messages = messages.toList(),
                samplingOverride = request.samplingOverride,
                stream = request.stream,
                tools = effectiveTools,
                toolChoiceMode = options.toolChoiceMode ?: request.toolChoiceMode,
                toolChoiceName = options.toolChoiceName ?: request.toolChoiceName,
                reasoningEffort = request.reasoningEffort,
            )
            val roundText = StringBuilder()
            val builders = LinkedHashMap<Int, ToolCallBuilder>()
            var roundFinish: String? = null
            var roundFailure: DomainError.LlmFailure? = null
            llmClient.stream(plan, iterationRequest).collect { event ->
                when (event) {
                    is LlmStreamEvent.TextDelta -> {
                        roundText.append(event.text)
                        totalText.append(event.text)
                        if (options.forwardStreamEvents) onEvent?.invoke(event)
                    }
                    is LlmStreamEvent.ThinkingDelta -> {
                        totalThinking.append(event.text)
                        if (options.forwardStreamEvents) onEvent?.invoke(event)
                    }
                    is LlmStreamEvent.ToolCallDelta -> {
                        val builder = builders.getOrPut(event.index) { ToolCallBuilder(event.index) }
                        builder.apply(event)
                        if (options.forwardStreamEvents) onEvent?.invoke(event)
                    }
                    is LlmStreamEvent.StructuredOutputDelta -> {
                        if (options.forwardStreamEvents) onEvent?.invoke(event)
                    }
                    is LlmStreamEvent.Completed -> {
                        roundFinish = event.finishReason
                        usage = mergeUsage(usage, event.usage)
                        if (event.logprobs.isNotEmpty()) logprobs.addAll(event.logprobs)
                    }
                    is LlmStreamEvent.Failed -> {
                        roundFailure = event.error
                    }
                }
            }
            if (roundFailure != null) {
                failure = roundFailure
                break
            }
            finishReason = roundFinish ?: finishReason
            lastText = roundText.toString()
            val calls = builders.values.sortedBy { it.index }.mapNotNull { it.build(iteration) }
            if (calls.isEmpty()) break

            messages += LlmMessage(role = "assistant", content = roundText.toString(), toolCalls = calls)
            for (call in calls) {
                val result = registry.execute(call)
                trace += ToolCallTrace(
                    iteration = iteration,
                    toolCallId = call.id,
                    toolName = call.name,
                    arguments = call.arguments,
                    result = result.content,
                    isError = result.isError,
                    thoughtSignature = call.thoughtSignature,
                )
                messages += LlmMessage(
                    role = "tool",
                    content = result.content,
                    name = call.name,
                    toolCallId = call.id,
                )
            }
            if (iteration == maxIterations) {
                stoppedByMaxIterations = true
                break
            }
            iteration++
        }

        return ToolCallingResult(
            text = totalText.toString(),
            thinking = totalThinking.toString(),
            trace = trace.toList(),
            usage = usage,
            finishReason = finishReason,
            iterations = iterations,
            stoppedByMaxIterations = stoppedByMaxIterations,
            failure = failure,
            logprobs = logprobs.toList(),
            finalText = lastText,
        )
    }

    private class ToolCallBuilder(val index: Int) {
        private var id: String? = null
        private var name: String? = null
        private val arguments = StringBuilder()
        private var thoughtSignature: String? = null

        fun apply(delta: LlmStreamEvent.ToolCallDelta) {
            if (id == null && !delta.id.isNullOrBlank()) id = delta.id
            if (name == null && !delta.name.isNullOrBlank()) name = delta.name
            if (delta.argumentsDelta.isNotEmpty()) arguments.append(delta.argumentsDelta)
            if (!delta.thoughtSignature.isNullOrBlank()) thoughtSignature = delta.thoughtSignature
        }

        fun build(iteration: Int): LlmToolCall? {
            val toolName = name?.takeIf { it.isNotBlank() } ?: return null
            return LlmToolCall(
                id = id?.takeIf { it.isNotBlank() } ?: "call_" + iteration + "_" + index,
                name = toolName,
                arguments = arguments.toString().ifBlank { "{}" },
                thoughtSignature = thoughtSignature,
            )
        }
    }

    private fun mergeUsage(accumulated: LlmUsage?, next: LlmUsage?): LlmUsage? {
        if (next == null) return accumulated
        if (accumulated == null) return next
        fun sum(a: Int?, b: Int?): Int? = if (a == null && b == null) null else (a ?: 0) + (b ?: 0)
        return TokenUsage(
            sum(accumulated.promptTokens, next.promptTokens),
            sum(accumulated.completionTokens, next.completionTokens),
            sum(accumulated.totalTokens, next.totalTokens),
            cacheCreationInputTokens = sum(accumulated.cacheCreationInputTokens, next.cacheCreationInputTokens),
            cacheReadInputTokens = sum(accumulated.cacheReadInputTokens, next.cacheReadInputTokens),
        )
    }

    companion object {
        const val DEFAULT_MAX_ITERATIONS = 8

        suspend fun execute(
            llmClient: LlmClient,
            plan: GenerationPlan,
            request: LlmRequest,
            registry: LlmToolRegistry = LlmToolRegistry(),
            maxIterations: Int = DEFAULT_MAX_ITERATIONS,
            onEvent: (suspend (LlmStreamEvent) -> Unit)? = null,
        ): ToolCallingResult = ToolCallingLoop(llmClient, registry).execute(
            plan = plan,
            request = request,
            options = ToolCallingOptions(maxIterations = maxIterations),
            onEvent = onEvent,
        )
    }
}
