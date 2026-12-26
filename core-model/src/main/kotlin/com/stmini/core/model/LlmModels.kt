package com.stmini.core.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class SecretMaterial private constructor(private val raw: String) {
    fun unsafeReveal() = raw
    override fun toString() = "[REDACTED]"
    companion object { fun of(raw: String): SecretMaterial = SecretMaterial(raw) }
}

sealed interface SecretUpdate {
    data object Keep : SecretUpdate
    data class Set(val secret: SecretMaterial) : SecretUpdate
    data object Clear : SecretUpdate
}

enum class ProviderKind { OPENAI_COMPATIBLE, ANTHROPIC, GEMINI }
enum class OpenAiWireMode { CHAT_COMPLETIONS, RESPONSES }

/** How a request asks the provider to use tools. NAMED requires [LlmRequest.toolChoiceName]. */
enum class ToolChoiceMode { AUTO, NONE, REQUIRED, NAMED }

data class LlmToolDefinition(
    val name: String,
    val description: String = "",
    val parameters: JsonObject = JsonObject(mapOf("type" to JsonPrimitive("object"))),
    val strict: Boolean? = null,
)

data class LlmToolCall(
    val id: String,
    val name: String,
    val arguments: String = "{}",
    val thoughtSignature: String? = null,
)

data class LlmToolResult(
    val toolCallId: String,
    val name: String = "",
    val content: String = "",
    val isError: Boolean = false,
)

/** Anthropic ephemeral prompt caching breakpoints. cacheDepth mirrors SillyTavern's cachingAtDepth (-1 disables history breakpoints). */
data class AnthropicPromptCachingConfig(
    val enabled: Boolean = false,
    val cacheSystemPrompt: Boolean = true,
    val cacheDepth: Int = 2,
    val ttl: String? = null,
) {
    val normalizedTtl: String?
        get() = ttl?.takeIf { it == "5m" || it == "1h" }

    fun cacheControlJson(): JsonObject = buildJsonObject {
        put("type", "ephemeral")
        normalizedTtl?.let { put("ttl", it) }
    }
}

enum class GeminiSafetyLevel(val wireName: String) {
    BLOCK_NONE("BLOCK_NONE"),
    BLOCK_ONLY_HIGH("BLOCK_ONLY_HIGH"),
    BLOCK_MEDIUM_AND_ABOVE("BLOCK_MEDIUM_AND_ABOVE"),
    BLOCK_LOW_AND_ABOVE("BLOCK_LOW_AND_ABOVE"),
    OFF("OFF"),
}

enum class GeminiHarmCategory(val wireName: String) {
    HARM_CATEGORY_HARASSMENT("HARM_CATEGORY_HARASSMENT"),
    HARM_CATEGORY_HATE_SPEECH("HARM_CATEGORY_HATE_SPEECH"),
    HARM_CATEGORY_SEXUALLY_EXPLICIT("HARM_CATEGORY_SEXUALLY_EXPLICIT"),
    HARM_CATEGORY_DANGEROUS_CONTENT("HARM_CATEGORY_DANGEROUS_CONTENT"),
    HARM_CATEGORY_CIVIC_INTEGRITY("HARM_CATEGORY_CIVIC_INTEGRITY"),
}

data class GeminiSafetyConfig(
    val defaultLevel: GeminiSafetyLevel? = GeminiSafetyLevel.OFF,
    val categoryThresholds: Map<GeminiHarmCategory, GeminiSafetyLevel> = emptyMap(),
) {
    fun thresholdFor(category: GeminiHarmCategory): GeminiSafetyLevel =
        categoryThresholds[category] ?: defaultLevel ?: GeminiSafetyLevel.OFF

    /** Full five-category safetySettings map; every category always resolves to a threshold. */
    fun resolvedThresholds(): Map<GeminiHarmCategory, GeminiSafetyLevel> =
        GeminiHarmCategory.entries.associateWith { thresholdFor(it) }

    companion object {
        fun uniform(level: GeminiSafetyLevel) = GeminiSafetyConfig(defaultLevel = level)
    }
}

class SamplingConfig private constructor(
    val temperature: Double?,
    val topP: Double?,
    val topK: Int?,
    val maxOutputTokens: Int?,
    val presencePenalty: Double?,
    val frequencyPenalty: Double?,
    val stopSequences: OptionalField<List<String>>,
    val logitBias: Map<String, Double>,
    val logprobs: Boolean,
    val topLogprobs: Int?,
    val reasoningEffort: String?,
    val anthropicPromptCaching: AnthropicPromptCachingConfig,
    val geminiSafety: GeminiSafetyConfig,
    val toolCallingEnabled: Boolean,
) {
    companion object {
        fun of(
            temperature: Double? = null,
            topP: Double? = null,
            topK: Int? = null,
            maxOutputTokens: Int? = null,
            presencePenalty: Double? = null,
            frequencyPenalty: Double? = null,
            stopSequences: OptionalField<List<String>> = OptionalField.Unset,
            logitBias: Map<String, Double> = emptyMap(),
            logprobs: Boolean = false,
            topLogprobs: Int? = null,
            reasoningEffort: String? = null,
            anthropicPromptCaching: AnthropicPromptCachingConfig = AnthropicPromptCachingConfig(),
            geminiSafety: GeminiSafetyConfig = GeminiSafetyConfig(),
            toolCallingEnabled: Boolean = true,
        ): SamplingConfig {
            val frozen = if (stopSequences is OptionalField.Explicit) OptionalField.Explicit.ofList(stopSequences.value) else OptionalField.Unset
            val frozenBias = freezeMap(logitBias.mapValues { (_, value) -> value.coerceIn(-100.0, 100.0) })
            val safeTopLogprobs = topLogprobs?.let { if (it > 0) it else null }
            val effort = reasoningEffort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return SamplingConfig(
                temperature, topP, topK, maxOutputTokens, presencePenalty, frequencyPenalty, frozen,
                frozenBias, logprobs, safeTopLogprobs, effort, anthropicPromptCaching, geminiSafety, toolCallingEnabled,
            )
        }
    }
}

class AiProviderConfig private constructor(
    val id: ProviderId,
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val apiWireMode: OpenAiWireMode?,
    val defaultHeaders: Map<String, String>,
    val additionalSensitiveHeaderNames: Set<String>,
    val secretRef: String,
    val hasApiKey: Boolean,
    val enabled: Boolean,
    val updatedAtEpochMs: Long,
) {
    companion object {
        fun of(
            id: ProviderId,
            name: String,
            kind: ProviderKind,
            baseUrl: String,
            apiWireMode: OpenAiWireMode? = if (kind == ProviderKind.OPENAI_COMPATIBLE) OpenAiWireMode.CHAT_COMPLETIONS else null,
            defaultHeaders: Map<String, String> = emptyMap(),
            additionalSensitiveHeaderNames: Set<String> = emptySet(),
            secretRef: String,
            hasApiKey: Boolean,
            enabled: Boolean,
            updatedAtEpochMs: Long,
        ): AiProviderConfig {
            val uri = java.net.URI(baseUrl)
            require(uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null)
            require((kind == ProviderKind.OPENAI_COMPATIBLE) == (apiWireMode != null))
            return AiProviderConfig(
                id, name, kind,
                uri.toASCIIString().replaceFirst(Regex("^[A-Za-z]+"), uri.scheme!!.lowercase())
                    .replaceFirst(Regex("(?<=://)[^/:]+"), uri.host!!.lowercase()).trimEnd('/'),
                apiWireMode,
                freezeMap(defaultHeaders),
                freezeSet(additionalSensitiveHeaderNames.map { it.lowercase() }.toSet()),
                secretRef, hasApiKey, enabled, updatedAtEpochMs,
            )
        }
    }
}

class AiPoolEntry private constructor(
    val id: PoolEntryId,
    val providerId: ProviderId,
    val modelId: String,
    val displayName: String,
    val priority: Int,
    val weight: Int,
    val enabled: Boolean,
    val overrideSecretRef: String?,
    val hasOverrideApiKey: Boolean,
    val sampling: SamplingConfig,
    val capabilities: ModelCapabilities,
) {
    companion object {
        fun of(
            id: PoolEntryId,
            providerId: ProviderId,
            modelId: String,
            displayName: String,
            priority: Int,
            weight: Int = 1,
            enabled: Boolean = true,
            overrideSecretRef: String? = null,
            hasOverrideApiKey: Boolean = false,
            sampling: SamplingConfig = SamplingConfig.of(),
            capabilities: ModelCapabilities = ModelCapabilities(),
        ): AiPoolEntry {
            require(weight >= 1)
            return AiPoolEntry(id, providerId, modelId, displayName, priority, weight, enabled, overrideSecretRef, hasOverrideApiKey, sampling, capabilities)
        }
    }
}

data class AiRoutingConfig(
    val stickySessionEnabled: Boolean = true,
    val cooldownSeconds: Int = 60,
    val maxFailoverAttempts: Int = 3,
    val connectTimeoutMs: Long = 15000,
    val readTimeoutMs: Long = 120000,
)

enum class PlanStatus { READY, UNCONFIGURED, MISSING_POOL_ENTRY, MISSING_API_KEY }

data class PlanResolveRequest(
    val sessionKey: String? = null,
    val preferredPoolEntryId: PoolEntryId? = null,
    val presetSamplingOverride: SamplingConfig? = null,
    val globalDefaultSampling: SamplingConfig? = null,
)

class ResolvedExecutionTarget private constructor(
    val poolEntryId: PoolEntryId,
    val providerId: ProviderId,
    val providerKind: ProviderKind,
    val baseUrl: String,
    val apiWireMode: OpenAiWireMode?,
    val modelId: String,
    val headers: Map<String, String>,
    val additionalSensitiveHeaderNames: Set<String>,
    val apiKey: SecretMaterial,
    val sampling: SamplingConfig,
    val capabilities: ResolvedModelCapabilities,
) {
    override fun toString() = "ResolvedExecutionTarget(poolEntryId=$poolEntryId, providerId=$providerId, modelId=$modelId, apiKey=[REDACTED])"
    companion object {
        fun of(
            poolEntryId: PoolEntryId,
            providerId: ProviderId,
            providerKind: ProviderKind,
            baseUrl: String,
            apiWireMode: OpenAiWireMode?,
            modelId: String,
            headers: Map<String, String>,
            additionalSensitiveHeaderNames: Set<String>,
            apiKey: SecretMaterial,
            sampling: SamplingConfig,
            capabilities: ResolvedModelCapabilities = ResolvedModelCapabilities(),
        ) = ResolvedExecutionTarget(
            poolEntryId, providerId, providerKind, baseUrl, apiWireMode, modelId,
            freezeMap(headers), freezeSet(additionalSensitiveHeaderNames), apiKey, sampling, capabilities,
        )
    }
}

data class PlanTargetSummary(val poolEntryId: PoolEntryId, val providerId: ProviderId, val providerKind: ProviderKind, val modelId: String)

class GenerationPlanSummary private constructor(
    val status: PlanStatus,
    val targets: List<PlanTargetSummary>,
    val routingConfig: AiRoutingConfig,
    val diagnosticMessage: String?,
) {
    companion object {
        fun of(status: PlanStatus, targets: List<PlanTargetSummary>, routingConfig: AiRoutingConfig, diagnosticMessage: String?) =
            GenerationPlanSummary(status, freezeList(targets), routingConfig, diagnosticMessage)
    }
}

class GenerationPlan private constructor(
    val status: PlanStatus,
    val targets: List<ResolvedExecutionTarget>,
    val routingConfig: AiRoutingConfig,
    val diagnosticMessage: String?,
) {
    fun toSummary() = GenerationPlanSummary.of(status, targets.map { PlanTargetSummary(it.poolEntryId, it.providerId, it.providerKind, it.modelId) }, routingConfig, diagnosticMessage)
    override fun toString() = "GenerationPlan(status=$status, targetCount=${targets.size})"
    companion object {
        fun of(status: PlanStatus, targets: List<ResolvedExecutionTarget>, routingConfig: AiRoutingConfig, diagnosticMessage: String? = null) =
            GenerationPlan(status, freezeList(targets), routingConfig, diagnosticMessage)
    }
}

class LlmMessage private constructor(
    val role: String,
    val content: String,
    val name: String?,
    val attachments: List<LlmAttachmentPart>,
    val toolCalls: List<LlmToolCall>,
    val toolCallId: String?,
    val thoughtSignature: String?,
    @Suppress("UNUSED_PARAMETER") frozen: Boolean,
) {
    constructor(
        role: String,
        content: String,
        name: String? = null,
        attachments: List<LlmAttachmentPart> = emptyList(),
        toolCalls: List<LlmToolCall> = emptyList(),
        toolCallId: String? = null,
        thoughtSignature: String? = null,
    ) : this(role, content, name, freezeList(attachments), freezeList(toolCalls), toolCallId, thoughtSignature, true)

    operator fun component1() = role
    operator fun component2() = content
    operator fun component3() = name
    operator fun component4() = attachments

    fun copy(
        role: String = this.role,
        content: String = this.content,
        name: String? = this.name,
        attachments: List<LlmAttachmentPart> = this.attachments,
        toolCalls: List<LlmToolCall> = this.toolCalls,
        toolCallId: String? = this.toolCallId,
        thoughtSignature: String? = this.thoughtSignature,
    ) = LlmMessage(role, content, name, attachments, toolCalls, toolCallId, thoughtSignature)

    override fun equals(other: Any?) = other is LlmMessage && role == other.role && content == other.content &&
        name == other.name && attachments == other.attachments && toolCalls == other.toolCalls &&
        toolCallId == other.toolCallId && thoughtSignature == other.thoughtSignature

    override fun hashCode(): Int {
        var result = role.hashCode()
        result = 31 * result + content.hashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + attachments.hashCode()
        result = 31 * result + toolCalls.hashCode()
        result = 31 * result + (toolCallId?.hashCode() ?: 0)
        result = 31 * result + (thoughtSignature?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String {
        val base = "LlmMessage(role=$role, content=$content, name=$name, attachments=$attachments)"
        if (toolCalls.isEmpty() && toolCallId == null && thoughtSignature == null) return base
        return "LlmMessage(role=$role, content=$content, name=$name, attachments=$attachments, toolCalls=$toolCalls, toolCallId=$toolCallId, thoughtSignature=$thoughtSignature)"
    }
}

class LlmRequest private constructor(
    val sessionKey: String?,
    val messages: List<LlmMessage>,
    val samplingOverride: SamplingConfig,
    val stream: Boolean,
    val tools: List<LlmToolDefinition>,
    val toolChoiceMode: ToolChoiceMode?,
    val toolChoiceName: String?,
    val reasoningEffort: String?,
) {
    companion object {
        fun of(
            sessionKey: String?,
            messages: List<LlmMessage>,
            samplingOverride: SamplingConfig,
            stream: Boolean,
            tools: List<LlmToolDefinition> = emptyList(),
            toolChoiceMode: ToolChoiceMode? = null,
            toolChoiceName: String? = null,
            reasoningEffort: String? = null,
        ) = LlmRequest(
            sessionKey, freezeList(messages), samplingOverride, stream, freezeList(tools),
            toolChoiceMode, toolChoiceName?.trim()?.takeIf { it.isNotEmpty() },
            reasoningEffort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        )
    }
}

data class TokenUsage(
    val promptTokens: Int?,
    val completionTokens: Int?,
    val totalTokens: Int?,
    val cacheCreationInputTokens: Int? = null,
    val cacheReadInputTokens: Int? = null,
)

/** Alias preserving the modern LlmUsage naming while keeping legacy TokenUsage construction source compatible. */
typealias LlmUsage = TokenUsage

data class LlmTopLogprob(val token: String, val logprob: Double, val bytes: List<Int>? = null)

data class LlmTokenLogprob(
    val token: String,
    val logprob: Double,
    val bytes: List<Int>? = null,
    val topLogprobs: List<LlmTopLogprob> = emptyList(),
)

/** Aggregated non-streaming view of a single model response, including tool calls and logprobs. */
data class LlmResponse(
    val text: String = "",
    val thinking: String = "",
    val toolCalls: List<LlmToolCall> = emptyList(),
    val finishReason: String? = null,
    val usage: LlmUsage? = null,
    val logprobs: List<LlmTokenLogprob> = emptyList(),
)

sealed interface LlmStreamEvent {
    data class TextDelta(val text: String) : LlmStreamEvent
    data class ThinkingDelta(val text: String) : LlmStreamEvent
    data class ToolCallDelta(
        val index: Int,
        val id: String?,
        val name: String?,
        val argumentsDelta: String,
        val thoughtSignature: String? = null,
    ) : LlmStreamEvent
    data class StructuredOutputDelta(val payload: String) : LlmStreamEvent
    data class Completed(
        val resolvedProviderId: ProviderId,
        val resolvedPoolEntryId: PoolEntryId,
        val resolvedModel: String,
        val finishReason: String?,
        val usage: TokenUsage?,
        val logprobs: List<LlmTokenLogprob> = emptyList(),
    ) : LlmStreamEvent
    data class Failed(val error: DomainError.LlmFailure) : LlmStreamEvent
}

data class RemoteModelInfo(
    val id: String,
    val displayName: String,
    val contextWindow: Int? = null,
    val maxOutputTokens: Int? = null,
    val vision: Boolean = false,
    val pdf: Boolean = false,
    val reasoning: Boolean = false,
    val video: Boolean = false,
)

data class RedactedRequestLog(
    val id: String,
    val timestampEpochMs: Long,
    val providerId: ProviderId,
    val poolEntryId: PoolEntryId?,
    val modelId: String,
    val httpStatus: Int?,
    val durationMs: Long,
    val succeeded: Boolean,
    val errorCode: String?,
    val redactedSummary: String,
)

data class DiagnosticStepResult(
    val step: String,
    val passed: Boolean,
    val durationMs: Long,
    val detail: String,
    val suggestion: String? = null,
)

class ConnectivityDiagnosticReport private constructor(
    val providerId: ProviderId,
    val modelId: String?,
    val steps: List<DiagnosticStepResult>,
    val allPassed: Boolean,
) {
    companion object {
        fun of(providerId: ProviderId, modelId: String?, steps: List<DiagnosticStepResult>, allPassed: Boolean) =
            ConnectivityDiagnosticReport(providerId, modelId, freezeList(steps), allPassed)
    }
}
