package com.stmini.core.engine.macro

import java.time.Clock
import kotlin.random.Random

/**
 * Per-call dynamic macro override value, matching SillyTavern's `DynamicMacroValue`.
 */
sealed interface MacroDynamicValue {
    data class Text(val value: String) : MacroDynamicValue
    data class Handler(val handler: MacroHandler) : MacroDynamicValue
    data class Definition(val definition: MacroDefinition) : MacroDynamicValue
}

/**
 * Chat message snapshot exposed to chat/time macros.
 * Extra metadata fields are appended with defaults to preserve full backward compatibility.
 */
data class MacroMessage(
    val text: String,
    val isUser: Boolean,
    val isSystem: Boolean = false,
    val sendDateEpochMs: Long? = null,
    val swipeId: Int? = null,
    val swipeCount: Int? = null,
)

/**
 * Macro input fields supplied by a prompt-generation or rendering caller.
 * Preserves the exact original parameter order and defaults; Macro 2.0 fields are appended with defaults.
 */
data class MacroContext(
    val char: String = "",
    val user: String = "",
    val original: String = "",
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val persona: String = "",
    val mesExamples: String = "",
    val messages: List<MacroMessage> = emptyList(),
    val clock: Clock = Clock.systemDefaultZone(),
    val random: Random = Random.Default,
    val chatSeed: String = "",
    val macroOffset: Int = 0,
    val mesExamplesRaw: String = "",
    val system: String = "",
    val jailbreak: String = "",
    val charPrompt: String = "",
    val charInstruction: String = "",
    val charDepthPrompt: String = "",
    val creatorNotes: String = "",
    val charVersion: String = "",
    val firstMessage: String = "",
    val alternateGreetings: List<String> = emptyList(),
    val charAvatar: String = "",
    val userAvatar: String = "",
    val group: String = "",
    val groupNotMuted: String = "",
    val notChar: String = "",
    val model: String = "",
    val maxPrompt: Int = 0,
    val maxContext: Int = 0,
    val maxResponse: Int = 0,
    val input: String = "",
    val isMobile: Boolean = true,
    val lastGenerationType: String = "",
    val enabledExtensions: Set<String> = emptySet(),
    val firstIncludedMessageId: Int? = null,
    val firstDisplayedMessageId: Int? = null,
    val lastSwipeId: Int? = null,
    val currentSwipeId: Int? = null,
    val pickRerollSeed: String = "",
    val outlets: Map<String, String> = emptyMap(),
    val dynamicMacros: Map<String, MacroDynamicValue> = emptyMap(),
    val postProcess: (String) -> String = { it },
    val extra: Map<String, Any?> = emptyMap(),
)

/**
 * Result of a macro evaluation pass with copied, immutable variable snapshots.
 */
data class MacroResult(
    val text: String,
    val localVariables: Map<String, String>,
    val globalVariables: Map<String, String>,
)

data class MacroEnvNames(
    var user: String = "",
    var char: String = "",
    var group: String = "",
    var groupNotMuted: String = "",
    var notChar: String = "",
)

data class MacroEnvCharacter(
    var description: String = "",
    var personality: String = "",
    var scenario: String = "",
    var persona: String = "",
    var charPrompt: String = "",
    var charInstruction: String = "",
    var mesExamples: String = "",
    var mesExamplesRaw: String = "",
    var charDepthPrompt: String = "",
    var creatorNotes: String = "",
    var version: String = "",
    var firstMessage: String = "",
    var alternateGreetings: List<String> = emptyList(),
    var charAvatar: String = "",
    var userAvatar: String = "",
)

data class MacroEnvSystem(
    var model: String = "",
    var systemPrompt: String = "",
    var jailbreak: String = "",
    var maxPrompt: Int = 0,
    var maxContext: Int = 0,
    var maxResponse: Int = 0,
    var input: String = "",
    var isMobile: Boolean = true,
)

data class MacroEnvState(
    var lastGenerationType: String = "",
    var enabledExtensions: Set<String> = emptySet(),
    var firstIncludedMessageId: Int? = null,
    var firstDisplayedMessageId: Int? = null,
    var lastSwipeId: Int? = null,
    var currentSwipeId: Int? = null,
    var pickRerollSeed: String = "",
    var outlets: Map<String, String> = emptyMap(),
)

/**
 * Structured runtime environment passed to macro handlers during evaluation.
 * Mirrors SillyTavern's `MacroEnv`.
 */
class MacroEnv(
    val content: String,
    val contentHash: Long,
    val context: MacroContext,
    val names: MacroEnvNames,
    val character: MacroEnvCharacter,
    val system: MacroEnvSystem,
    val state: MacroEnvState,
    val localVariables: MutableMap<String, String>,
    val globalVariables: MutableMap<String, String>,
    val dynamicMacros: MutableMap<String, MacroDynamicValue>,
    val postProcess: (String) -> String,
    val extra: MutableMap<String, Any?>,
    private val originalValue: String,
) {
    private var originalConsumed: Boolean = false

    /** One-shot accessor for `{{original}}`, matching SillyTavern's `MacroEnvBuilder`. */
    fun consumeOriginal(): String {
        if (originalConsumed) return ""
        originalConsumed = true
        return originalValue
    }
}

/**
 * Ordering buckets for [MacroEnvProvider] registration.
 */
object MacroEnvProviderOrder {
    const val EARLIEST: Int = 0
    const val EARLY: Int = 10
    const val NORMAL: Int = 50
    const val LATE: Int = 90
    const val LATEST: Int = 100
}

typealias MacroEnvProvider = (env: MacroEnv, context: MacroContext) -> Unit

/**
 * Builds structured [MacroEnv] instances from a [MacroContext] and runs registered providers.
 */
class MacroEnvBuilder {
    private data class RegisteredProvider(val order: Int, val provider: MacroEnvProvider)

    private val providers = mutableListOf<RegisteredProvider>()

    fun registerProvider(order: Int = MacroEnvProviderOrder.NORMAL, provider: MacroEnvProvider) {
        providers += RegisteredProvider(order, provider)
    }

    fun build(
        content: String,
        context: MacroContext,
        localVariables: MutableMap<String, String>,
        globalVariables: MutableMap<String, String>,
    ): MacroEnv {
        val groupName = context.group.ifEmpty { context.char }
        val groupNotMutedName = context.groupNotMuted.ifEmpty { groupName }
        val notCharName = context.notChar.ifEmpty { context.user }

        val dynamicMap = linkedMapOf<String, MacroDynamicValue>()
        for ((key, value) in context.dynamicMacros) {
            dynamicMap[key.trim().lowercase()] = value
        }

        val env = MacroEnv(
            content = content,
            contentHash = fnv1a64(content),
            context = context,
            names = MacroEnvNames(
                user = context.user,
                char = context.char,
                group = groupName,
                groupNotMuted = groupNotMutedName,
                notChar = notCharName,
            ),
            character = MacroEnvCharacter(
                description = context.description,
                personality = context.personality,
                scenario = context.scenario,
                persona = context.persona,
                charPrompt = context.charPrompt,
                charInstruction = context.charInstruction,
                mesExamples = context.mesExamples.ifEmpty { context.mesExamplesRaw },
                mesExamplesRaw = context.mesExamplesRaw.ifEmpty { context.mesExamples },
                charDepthPrompt = context.charDepthPrompt,
                creatorNotes = context.creatorNotes,
                version = context.charVersion,
                firstMessage = context.firstMessage,
                alternateGreetings = context.alternateGreetings,
                charAvatar = context.charAvatar,
                userAvatar = context.userAvatar,
            ),
            system = MacroEnvSystem(
                model = context.model,
                systemPrompt = context.system.ifEmpty { context.charPrompt },
                jailbreak = context.jailbreak.ifEmpty { context.charInstruction },
                maxPrompt = context.maxPrompt,
                maxContext = context.maxContext,
                maxResponse = context.maxResponse,
                input = context.input,
                isMobile = context.isMobile,
            ),
            state = MacroEnvState(
                lastGenerationType = context.lastGenerationType,
                enabledExtensions = context.enabledExtensions,
                firstIncludedMessageId = context.firstIncludedMessageId,
                firstDisplayedMessageId = context.firstDisplayedMessageId,
                lastSwipeId = context.lastSwipeId,
                currentSwipeId = context.currentSwipeId,
                pickRerollSeed = context.pickRerollSeed,
                outlets = context.outlets,
            ),
            localVariables = localVariables,
            globalVariables = globalVariables,
            dynamicMacros = dynamicMap,
            postProcess = context.postProcess,
            extra = context.extra.toMutableMap(),
            originalValue = context.original,
        )

        if (providers.isNotEmpty()) {
            for (entry in providers.sortedBy { it.order }) {
                runCatching { entry.provider(env, context) }
            }
        }
        return env
    }

    companion object {
        internal fun fnv1a64(input: String): Long {
            var hash = -3750763034362895579L
            for (ch in input) {
                hash = (hash xor ch.code.toLong()) * 1099511628211L
            }
            return hash
        }
    }
}
