package com.stmini.core.engine.worldinfo

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*
import kotlin.math.ceil

fun interface TokenCounter { fun count(text: String): Int }

/**
 * Interval metadata for a single sticky or cooldown timed effect, matching SillyTavern's
 * `WITimedEffect` (`start`, `end`, `protected`).
 */
data class WorldInfoTimedEffectRecord(
    val start: Int,
    val end: Int,
    val protected: Boolean = false,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("start", start)
        put("end", end)
        put("protected", protected)
    }

    companion object {
        fun fromJson(obj: JsonObject): WorldInfoTimedEffectRecord? {
            val start = (obj["start"] as? JsonPrimitive)?.intOrNull ?: return null
            val end = (obj["end"] as? JsonPrimitive)?.intOrNull ?: return null
            val protected = (obj["protected"] as? JsonPrimitive)?.booleanOrNull ?: false
            return WorldInfoTimedEffectRecord(start = start, end = end, protected = protected)
        }
    }
}

/** Explicit KSerializer so [WorldInfoTimedState] serializes cleanly with or without the serialization compiler plugin. */
object WorldInfoTimedStateSerializer : KSerializer<WorldInfoTimedState> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun serialize(encoder: Encoder, value: WorldInfoTimedState) {
        encoder.encodeSerializableValue(JsonObject.serializer(), value.toJson())
    }

    override fun deserialize(decoder: Decoder): WorldInfoTimedState {
        val obj = decoder.decodeSerializableValue(JsonObject.serializer())
        return WorldInfoTimedState.fromJson(obj)
    }
}

/**
 * Persist this value between prompt builds to retain SillyTavern sticky/cooldown/delay effects
 * and CCv3 match-history decorators (`@@keep_activate_after_match` / `@@dont_activate_after_match`).
 */
@Serializable(with = WorldInfoTimedStateSerializer::class)
data class WorldInfoTimedState(
    val stickyUntil: Map<String, Int> = emptyMap(),
    val cooldownUntil: Map<String, Int> = emptyMap(),
    val delayUntil: Map<String, Int> = emptyMap(),
    val activatedAt: Map<String, Int> = emptyMap(),
    val stickyRecords: Map<String, WorldInfoTimedEffectRecord> = emptyMap(),
    val cooldownRecords: Map<String, WorldInfoTimedEffectRecord> = emptyMap(),
    val lastTurn: Int = 0,
) {
    /**
     * Pure rollback for regenerating or swiping at [turn]: drops unprotected sticky/cooldown effects
     * created at or after [turn] while preserving protected effects (such as a cooldown spawned by
     * an expired sticky at [turn]), matching SillyTavern's `chat.length <= start && !protected` rule.
     */
    fun rollbackForRegenerate(turn: Int): WorldInfoTimedState {
        val keptStickyRecords = stickyRecords.filterValues { it.start < turn || it.protected }
        val keptCooldownRecords = cooldownRecords.filterValues { it.start < turn || it.protected }
        val keptActivatedAt = activatedAt.filterValues { it < turn }

        val keptStickyUntil = stickyUntil.filterKeys { id ->
            val rec = stickyRecords[id]
            if (rec != null) id in keptStickyRecords else (activatedAt[id]?.let { it < turn } ?: true)
        }
        val keptCooldownUntil = cooldownUntil.filterKeys { id ->
            val rec = cooldownRecords[id]
            if (rec != null) id in keptCooldownRecords else (activatedAt[id]?.let { it < turn } ?: true)
        }
        val keptDelayUntil = delayUntil.filterKeys { id ->
            activatedAt[id]?.let { it < turn } ?: true
        }

        return WorldInfoTimedState(
            stickyUntil = keptStickyUntil,
            cooldownUntil = keptCooldownUntil,
            delayUntil = keptDelayUntil,
            activatedAt = keptActivatedAt,
            stickyRecords = keptStickyRecords,
            cooldownRecords = keptCooldownRecords,
            lastTurn = minOf(lastTurn, (turn - 1).coerceAtLeast(0)),
        )
    }

    /**
     * Pure rollback for deleting/truncating messages back to [targetTurn].
     * When [inclusive] is false, keeps effects created up through [targetTurn] and drops later turns.
     * When [inclusive] is true, drops effects created at or after [targetTurn] (including protected ones).
     */
    fun rollbackToTurn(targetTurn: Int, inclusive: Boolean = false): WorldInfoTimedState {
        fun keep(startTurn: Int): Boolean = if (inclusive) startTurn < targetTurn else startTurn <= targetTurn

        val keptStickyRecords = stickyRecords.filterValues { keep(it.start) }
        val keptCooldownRecords = cooldownRecords.filterValues { keep(it.start) }
        val keptActivatedAt = activatedAt.filterValues { keep(it) }

        val keptStickyUntil = stickyUntil.filterKeys { id ->
            val rec = stickyRecords[id]
            if (rec != null) id in keptStickyRecords else (activatedAt[id]?.let(::keep) ?: true)
        }
        val keptCooldownUntil = cooldownUntil.filterKeys { id ->
            val rec = cooldownRecords[id]
            if (rec != null) id in keptCooldownRecords else (activatedAt[id]?.let(::keep) ?: true)
        }
        val keptDelayUntil = delayUntil.filterKeys { id ->
            activatedAt[id]?.let(::keep) ?: true
        }

        val newLastTurn = if (inclusive) (targetTurn - 1).coerceAtLeast(0) else targetTurn.coerceAtLeast(0)
        return WorldInfoTimedState(
            stickyUntil = keptStickyUntil,
            cooldownUntil = keptCooldownUntil,
            delayUntil = keptDelayUntil,
            activatedAt = keptActivatedAt,
            stickyRecords = keptStickyRecords,
            cooldownRecords = keptCooldownRecords,
            lastTurn = minOf(lastTurn, newLastTurn),
        )
    }

    /** Prunes already-expired sticky/cooldown/delay entries relative to [turn]. */
    fun pruneExpired(turn: Int): WorldInfoTimedState {
        val nextStickyUntil = stickyUntil.filterValues { it >= turn }
        val nextCooldownUntil = cooldownUntil.filterValues { it >= turn }
        val nextDelayUntil = delayUntil.filterValues { it > turn }
        val nextStickyRecords = stickyRecords.filterValues { it.end >= turn }
        val nextCooldownRecords = cooldownRecords.filterValues { it.end >= turn }
        return copy(
            stickyUntil = nextStickyUntil,
            cooldownUntil = nextCooldownUntil,
            delayUntil = nextDelayUntil,
            stickyRecords = nextStickyRecords,
            cooldownRecords = nextCooldownRecords,
        )
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("version", 1)
        put("lastTurn", lastTurn)
        putJsonObject("stickyUntil") { stickyUntil.forEach { (k, v) -> put(k, v) } }
        putJsonObject("cooldownUntil") { cooldownUntil.forEach { (k, v) -> put(k, v) } }
        putJsonObject("delayUntil") { delayUntil.forEach { (k, v) -> put(k, v) } }
        putJsonObject("activatedAt") { activatedAt.forEach { (k, v) -> put(k, v) } }
        putJsonObject("stickyRecords") { stickyRecords.forEach { (k, v) -> put(k, v.toJson()) } }
        putJsonObject("cooldownRecords") { cooldownRecords.forEach { (k, v) -> put(k, v.toJson()) } }
    }

    fun toJsonString(): String = Json.encodeToString(JsonObject.serializer(), toJson())

    companion object {
        private val tolerantJson = Json { ignoreUnknownKeys = true; isLenient = true }

        fun fromJson(json: JsonObject): WorldInfoTimedState {
            fun intMap(key: String): Map<String, Int> {
                val obj = json[key] as? JsonObject ?: return emptyMap()
                return obj.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.intOrNull?.let { k to it } }.toMap()
            }
            fun recordMap(key: String): Map<String, WorldInfoTimedEffectRecord> {
                val obj = json[key] as? JsonObject ?: return emptyMap()
                return obj.mapNotNull { (k, v) -> (v as? JsonObject)?.let(WorldInfoTimedEffectRecord::fromJson)?.let { k to it } }.toMap()
            }
            return WorldInfoTimedState(
                stickyUntil = intMap("stickyUntil"),
                cooldownUntil = intMap("cooldownUntil"),
                delayUntil = intMap("delayUntil"),
                activatedAt = intMap("activatedAt"),
                stickyRecords = recordMap("stickyRecords"),
                cooldownRecords = recordMap("cooldownRecords"),
                lastTurn = (json["lastTurn"] as? JsonPrimitive)?.intOrNull ?: 0,
            )
        }

        fun fromJsonString(raw: String): WorldInfoTimedState {
            if (raw.isBlank()) return WorldInfoTimedState()
            val element = runCatching { tolerantJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject
                ?: return WorldInfoTimedState()
            return fromJson(element)
        }
    }
}

data class WorldInfoSettings(
    val recursive: Boolean = false,
    val maxRecursionSteps: Int = 0,
    val minActivations: Int = 0,
    val minActivationsDepthMax: Int = 0,
    val budget: Int = Int.MAX_VALUE,
    val budgetPercent: Double? = null,
    val maxContext: Int = 0,
    val budgetCap: Int = 0,
    val caseSensitive: Boolean = false,
    val matchWholeWords: Boolean = false,
    val useGroupScoring: Boolean = false,
    val trigger: String? = null,
    val prioritizeInclusion: Boolean = false,
    val isDryRun: Boolean = false,
)

enum class WorldInfoActivationReason {
    CONSTANT,
    STICKY,
    KEYWORD,
    DECORATOR,
    RECURSION,
}

data class WorldInfoActivationTrace(
    val uid: String,
    val source: String,
    val comment: String = "",
    val reason: WorldInfoActivationReason,
    val matchedPrimaryKeys: List<String> = emptyList(),
    val matchedSecondaryKeys: List<String> = emptyList(),
    val matchedAdditionalKeys: List<String> = emptyList(),
    val recursionDepth: Int = 0,
    val scanPass: Int = 1,
    val position: WorldInfoPosition = WorldInfoPosition.BEFORE_CHAR,
    val depth: Int = 4,
    val role: String = "system",
    val outletName: String = "",
    val estimatedTokens: Int = 0,
    val ignoreBudget: Boolean = false,
)

data class WorldInfoDepthBucket(val depth: Int, val role: String, val contents: List<String>)
data class WorldInfoBuckets(
    val beforeChar: List<String> = emptyList(), val afterChar: List<String> = emptyList(),
    val beforeAn: List<String> = emptyList(), val afterAn: List<String> = emptyList(),
    val beforeEm: List<String> = emptyList(), val afterEm: List<String> = emptyList(),
    val atDepth: List<WorldInfoDepthBucket> = emptyList(), val outlets: Map<String, List<String>> = emptyMap(),
)

data class WorldInfoResult(
    val activated: List<WorldInfoEntry>,
    val buckets: WorldInfoBuckets,
    val timedState: WorldInfoTimedState,
    val recursionPasses: Int,
    val traces: List<WorldInfoActivationTrace> = emptyList(),
    val totalTokens: Int = 0,
    val budgetOverflowed: Boolean = false,
)

data class WorldInfoActivationRequest(
    val entries: List<WorldInfoEntry>,
    val chat: List<String>,
    val turn: Int = 0,
    val settings: WorldInfoSettings = WorldInfoSettings(),
    val timedState: WorldInfoTimedState = WorldInfoTimedState(),
    val scanDepth: Int = 2,
    val personaDescription: String = "",
    val characterDescription: String = "",
    val characterPersonality: String = "",
    val scenario: String = "",
    val creatorNotes: String = "",
    val characterDepthPrompt: String = "",
    val authorsNote: String = "",
    val assistantMessageCount: Int? = null,
    val activeGreetingIndex: Int? = null,
    val chatMessageCount: Int? = null,
    val atMaxContext: Boolean = false,
    val keyTransformer: ((String) -> String)? = null,
    val contentTransformer: ((String) -> String)? = null,
)

/** Deterministic core of the SillyTavern World Info + CCv3 decorator scan engine. */
class WorldInfoEngine(
    private val random: () -> Double = kotlin.random.Random.Default::nextDouble,
    private val tokenCounter: TokenCounter = TokenCounter { it.trim().split(Regex("\\s+")).count { token -> token.isNotEmpty() } },
) {
    private enum class ScanState { NONE, INITIAL, RECURSION, MIN_ACTIVATIONS }

    private data class CandidateMatch(
        val entry: WorldInfoEntry,
        val reason: WorldInfoActivationReason,
        val matchedPrimaryKeys: List<String> = emptyList(),
        val matchedSecondaryKeys: List<String> = emptyList(),
        val matchedAdditionalKeys: List<String> = emptyList(),
        val recursionDepth: Int = 0,
    )

    private data class ResolvedTimedContext(
        val effectiveState: WorldInfoTimedState,
        val activeStickyIds: Set<String>,
        val activeCooldownIds: Set<String>,
        val expiredStickyToCooldown: Map<String, WorldInfoTimedEffectRecord>,
    )

    fun activate(
        entries: List<WorldInfoEntry>, chat: List<String>, turn: Int = 0,
        settings: WorldInfoSettings = WorldInfoSettings(), timedState: WorldInfoTimedState = WorldInfoTimedState(),
        scanDepth: Int = 2, personaDescription: String = "", characterDescription: String = "",
        characterPersonality: String = "", scenario: String = "", creatorNotes: String = "",
        characterDepthPrompt: String = "", authorsNote: String = "",
    ): WorldInfoResult = activate(
        WorldInfoActivationRequest(
            entries = entries,
            chat = chat,
            turn = turn,
            settings = settings,
            timedState = timedState,
            scanDepth = scanDepth,
            personaDescription = personaDescription,
            characterDescription = characterDescription,
            characterPersonality = characterPersonality,
            scenario = scenario,
            creatorNotes = creatorNotes,
            characterDepthPrompt = characterDepthPrompt,
            authorsNote = authorsNote,
        ),
    )

    fun activate(request: WorldInfoActivationRequest): WorldInfoResult {
        val chat = request.chat
        val turn = request.turn
        val settings = request.settings
        val scanDepth = request.scanDepth
        val effectiveMessageCount = request.assistantMessageCount ?: turn

        // Resolve decorators idempotently (supports entries constructed directly without WorldInfoParser).
        val normalizedEntries = request.entries.map { entry -> normalizeEntry(entry, chat.size) }
        val ordered = normalizedEntries.withIndex()
            .sortedWith(compareByDescending<IndexedValue<WorldInfoEntry>> { it.value.order }.thenBy { it.index })
            .map { it.value }
        val orderedIndex = ordered.withIndex().associate { (index, entry) -> identity(entry) to index }

        // Resolve active sticky/cooldown effects (including auto-rollback on regenerate/swipe & sticky->cooldown transition).
        val timedContext = resolveTimedContext(ordered, turn, request.timedState, settings.isDryRun)
        val effectiveTimedState = timedContext.effectiveState

        val activated = linkedMapOf<String, WorldInfoEntry>()
        val traces = mutableListOf<WorldInfoActivationTrace>()
        val failedProbability = mutableSetOf<String>()
        val recurseBuffer = mutableListOf<String>()
        var tokens = tokenCounter.count("")
        val allowanceByPct = settings.budgetPercent?.let { ceil(settings.maxContext * it / 100.0).toInt().coerceAtLeast(1) } ?: settings.budget
        val budget = if (settings.budgetCap > 0) minOf(allowanceByPct, settings.budgetCap) else allowanceByPct
        var budgetOverflowed = false

        val delayLevels = ordered.map { it.delayUntilRecursion }.filter { it > 0 }.distinct().sorted()
        var currentDelayLevel = 0
        var depthSkew = 0
        var passes = 0
        var recursionStep = 0
        var lastScannedRecurseSize = 0
        val maxPasses = if (settings.maxRecursionSteps > 0) settings.maxRecursionSteps else 100
        var scanState = ScanState.INITIAL

        fun transformKeys(keys: List<String>): List<String> {
            val transformer = request.keyTransformer ?: return keys
            return keys.map { transformer(it) }.filter(String::isNotBlank)
        }

        while (scanState != ScanState.NONE && passes < maxPasses) {
            passes++
            val currentState = scanState
            if (currentState == ScanState.RECURSION) {
                recursionStep++
                lastScannedRecurseSize = recurseBuffer.size
            }
            val globalDepth = (scanDepth.coerceAtLeast(0) + depthSkew).coerceAtMost(chat.size)

            fun entryScanText(entry: WorldInfoEntry): String {
                val explicitDepth = entry.decorators.scanDepth ?: entry.scanDepth
                val effectiveDepth = if (explicitDepth == null) globalDepth else explicitDepth.coerceAtLeast(0).coerceAtMost(chat.size)
                val history = chat.take(effectiveDepth).joinToString("\n")
                return buildList {
                    add(history)
                    if (entry.matchPersonaDescription) add(request.personaDescription)
                    if (entry.matchCharacterDescription) add(request.characterDescription)
                    if (entry.matchCharacterPersonality) add(request.characterPersonality)
                    if (entry.matchScenario) add(request.scenario)
                    if (entry.matchCreatorNotes) add(request.creatorNotes)
                    if (entry.matchCharacterDepthPrompt) add(request.characterDepthPrompt)
                    if (entry.matchAuthorsNote) add(request.authorsNote)
                    // Per SillyTavern WorldInfoBuffer.get: MIN_ACTIVATIONS passes must not include the recursion buffer.
                    if (currentState == ScanState.RECURSION && !entry.excludeRecursion) addAll(recurseBuffer)
                }.filter(String::isNotBlank).joinToString("\n")
            }

            val candidateMatches = mutableListOf<CandidateMatch>()
            for (entry in ordered) {
                val id = identity(entry)
                if (id in activated || id in failedProbability || entry.disabled) continue
                if (settings.trigger != null && entry.triggers.isNotEmpty() && settings.trigger !in entry.triggers) continue

                val dec = entry.decorators
                val isSticky = id in timedContext.activeStickyIds
                val isCooldown = id in timedContext.activeCooldownIds

                // Delay check: ST chatMessageCount mode when provided, else legacy turn-based delayUntil map.
                val isDelayed = if (request.chatMessageCount != null) {
                    (entry.delay ?: 0) > 0 && request.chatMessageCount < entry.delay!!
                } else {
                    (effectiveTimedState.delayUntil[id] ?: Int.MIN_VALUE) > turn
                }
                if (isDelayed) continue
                if (isCooldown && !isSticky) continue

                // CCv3 gating decorators
                if (dec.ignoreOnMaxContext && (request.atMaxContext || budgetOverflowed)) continue
                if (dec.isGreeting != null && request.activeGreetingIndex != null && request.activeGreetingIndex != dec.isGreeting) continue
                if (dec.activateOnlyAfter != null && effectiveMessageCount < dec.activateOnlyAfter) continue
                if (dec.activateOnlyEvery != null && effectiveMessageCount % dec.activateOnlyEvery != 0) continue

                val previouslyMatched = id in effectiveTimedState.activatedAt
                if (dec.dontActivateAfterMatch && previouslyMatched) continue

                // Recursion flags
                if (currentState == ScanState.RECURSION && settings.recursive && entry.excludeRecursion && !isSticky) continue
                if (entry.delayUntilRecursion > 0 && !isSticky) {
                    if (currentState != ScanState.RECURSION || entry.delayUntilRecursion > currentDelayLevel) continue
                }

                // CCv3 @@activate overrides @@dont_activate per spec
                if (dec.activate) {
                    candidateMatches += CandidateMatch(entry, WorldInfoActivationReason.DECORATOR, recursionDepth = if (currentState == ScanState.RECURSION) recursionStep else 0)
                    continue
                }
                if (dec.dontActivate) continue

                if (dec.keepActivateAfterMatch && previouslyMatched) {
                    candidateMatches += CandidateMatch(entry, WorldInfoActivationReason.DECORATOR, recursionDepth = if (currentState == ScanState.RECURSION) recursionStep else 0)
                    continue
                }

                if (entry.constant) {
                    candidateMatches += CandidateMatch(entry, WorldInfoActivationReason.CONSTANT, recursionDepth = if (currentState == ScanState.RECURSION) recursionStep else 0)
                    continue
                }
                if (isSticky) {
                    candidateMatches += CandidateMatch(entry, WorldInfoActivationReason.STICKY, recursionDepth = if (currentState == ScanState.RECURSION) recursionStep else 0)
                    continue
                }

                val primaryKeys = transformKeys(entry.key)
                if (primaryKeys.isEmpty()) continue

                val entryText = entryScanText(entry)
                val buffer = WorldInfoBuffer(entryText)
                val matchedPrimary = buffer.matchingKeys(primaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                if (matchedPrimary.isEmpty()) continue

                var matchedSecondary = emptyList<String>()
                if (entry.selective && entry.secondaryKeys.isNotEmpty()) {
                    val secondaryKeys = transformKeys(entry.secondaryKeys)
                    if (secondaryKeys.isNotEmpty()) {
                        matchedSecondary = buffer.matchingKeys(secondaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                        val secondaryOk = when (entry.selectiveLogic) {
                            1 -> matchedSecondary.size < secondaryKeys.size // NOT_ALL
                            2 -> matchedSecondary.isEmpty() // NOT_ANY
                            3 -> matchedSecondary.size == secondaryKeys.size // AND_ALL
                            else -> matchedSecondary.isNotEmpty() // AND_ANY
                        }
                        if (!secondaryOk) continue
                    }
                }

                // CCv3 @@additional_keys (multiple clauses; each clause requires at least one match)
                val matchedAdditional = mutableListOf<String>()
                var additionalOk = true
                for (clause in dec.additionalKeys) {
                    val clauseKeys = transformKeys(clause)
                    if (clauseKeys.isEmpty()) continue
                    val hits = buffer.matchingKeys(clauseKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                    if (hits.isEmpty()) {
                        additionalOk = false
                        break
                    }
                    matchedAdditional += hits
                }
                if (!additionalOk) continue

                // CCv3 @@exclude_keys (any match suppresses entry)
                if (dec.excludeKeys.isNotEmpty()) {
                    val excluded = transformKeys(dec.excludeKeys)
                    if (excluded.isNotEmpty() && buffer.matchingKeys(excluded, entry, settings.caseSensitive, settings.matchWholeWords).isNotEmpty()) {
                        continue
                    }
                }

                // CCv3 / extended @@exclude_keys_all (all keys matching suppresses entry)
                if (dec.excludeKeysAll.isNotEmpty()) {
                    val excludedAll = transformKeys(dec.excludeKeysAll)
                    if (excludedAll.isNotEmpty() && buffer.matchingKeys(excludedAll, entry, settings.caseSensitive, settings.matchWholeWords).size == excludedAll.size) {
                        continue
                    }
                }

                val reason = if (currentState == ScanState.RECURSION) WorldInfoActivationReason.RECURSION else WorldInfoActivationReason.KEYWORD
                candidateMatches += CandidateMatch(
                    entry = entry,
                    reason = reason,
                    matchedPrimaryKeys = matchedPrimary,
                    matchedSecondaryKeys = matchedSecondary,
                    matchedAdditionalKeys = matchedAdditional,
                    recursionDepth = if (currentState == ScanState.RECURSION) recursionStep else 0,
                )
            }

            // Sort candidates: active sticky first, then original ordered priority (1:1 SillyTavern).
            candidateMatches.sortWith(
                compareByDescending<CandidateMatch> { if (identity(it.entry) in timedContext.activeStickyIds) 1 else 0 }
                    .thenBy { orderedIndex[identity(it.entry)] ?: Int.MAX_VALUE },
            )

            val candidateEntries = candidateMatches.map { it.entry }.toMutableList()
            filterGroups(
                candidates = candidateEntries,
                entryScanText = ::entryScanText,
                transformKeys = ::transformKeys,
                settings = settings,
                activated = activated.values,
                activeStickyIds = timedContext.activeStickyIds,
            )
            val survivingIds = candidateEntries.map(::identity).toSet()
            val survivingMatches = candidateMatches.filter { identity(it.entry) in survivingIds }

            val additions = mutableListOf<WorldInfoEntry>()
            for (match in survivingMatches) {
                val entry = match.entry
                val id = identity(entry)
                if (budgetOverflowed && !entry.ignoreBudget) continue
                if (entry.decorators.ignoreOnMaxContext && (request.atMaxContext || budgetOverflowed)) continue

                val isSticky = id in timedContext.activeStickyIds
                if (entry.useProbability && entry.probability < 100.0 && !isSticky && random().coerceIn(0.0, 1.0) * 100.0 > entry.probability) {
                    failedProbability += id
                    continue
                }

                val transformedContent = request.contentTransformer?.invoke(entry.content) ?: entry.content
                val effectiveEntry = if (transformedContent == entry.content) entry else entry.copy(content = transformedContent)
                val cost = tokenCounter.count(effectiveEntry.content)
                if (effectiveEntry.decorators.ignoreOnMaxContext && settings.maxContext > 0 && tokens.toLong() + cost.toLong() >= settings.maxContext.toLong()) {
                    continue
                }
                if (!effectiveEntry.ignoreBudget && tokens.toLong() + cost.toLong() >= budget.toLong()) {
                    budgetOverflowed = true
                    continue
                }

                activated[id] = effectiveEntry
                additions += effectiveEntry
                if (!effectiveEntry.ignoreBudget) tokens += cost
                traces += WorldInfoActivationTrace(
                    uid = effectiveEntry.uid,
                    source = effectiveEntry.source,
                    comment = effectiveEntry.comment,
                    reason = match.reason,
                    matchedPrimaryKeys = match.matchedPrimaryKeys,
                    matchedSecondaryKeys = match.matchedSecondaryKeys,
                    matchedAdditionalKeys = match.matchedAdditionalKeys,
                    recursionDepth = match.recursionDepth,
                    scanPass = passes,
                    position = effectiveEntry.position,
                    depth = effectiveEntry.depth,
                    role = effectiveEntry.role,
                    outletName = effectiveEntry.outletName,
                    estimatedTokens = cost,
                    ignoreBudget = effectiveEntry.ignoreBudget,
                )
            }

            val newRecursionTexts = additions.filterNot { it.preventRecursion }.map { it.content }.filter(String::isNotEmpty)
            if (settings.recursive && newRecursionTexts.isNotEmpty()) {
                recurseBuffer += newRecursionTexts
            }

            // Compute next ScanState (1:1 SillyTavern state machine).
            var nextScanState = ScanState.NONE

            if (settings.recursive && !budgetOverflowed && newRecursionTexts.isNotEmpty()) {
                nextScanState = ScanState.RECURSION
            }

            if (settings.recursive && !budgetOverflowed && currentState == ScanState.MIN_ACTIVATIONS && recurseBuffer.size > lastScannedRecurseSize) {
                nextScanState = ScanState.RECURSION
            }

            val minActivationsNotSatisfied = settings.minActivations > 0 && activated.size < settings.minActivations
            if (nextScanState == ScanState.NONE && !budgetOverflowed && minActivationsNotSatisfied) {
                val currentDepth = scanDepth.coerceAtLeast(0) + depthSkew
                val underChatLimit = currentDepth < chat.size
                val underMaxDepth = settings.minActivationsDepthMax <= 0 || currentDepth < settings.minActivationsDepthMax
                if (underChatLimit && underMaxDepth) {
                    depthSkew++
                    nextScanState = ScanState.MIN_ACTIVATIONS
                }
            }

            if (nextScanState == ScanState.NONE && settings.recursive && !budgetOverflowed) {
                val nextDelay = delayLevels.firstOrNull { it > currentDelayLevel }
                if (nextDelay != null) {
                    currentDelayLevel = nextDelay
                    nextScanState = ScanState.RECURSION
                }
            }

            scanState = nextScanState
        }

        val activatedList = activated.values.toList()
        val nextTimedState = if (settings.isDryRun) {
            request.timedState
        } else {
            applyTimedEffects(
                activatedEntries = activatedList,
                turn = turn,
                timedContext = timedContext,
                useChatMessageDelay = request.chatMessageCount != null,
            )
        }

        return WorldInfoResult(
            activated = activatedList,
            buckets = makeBuckets(activatedList),
            timedState = nextTimedState,
            recursionPasses = passes,
            traces = traces.toList(),
            totalTokens = tokens,
            budgetOverflowed = budgetOverflowed,
        )
    }

    /**
     * Pure deterministic replay of timed effects across a sequence of turns (e.g. after editing,
     * deleting, or switching swipes in earlier chat history).
     */
    fun recomputeTimedState(
        entries: List<WorldInfoEntry>,
        turns: List<Pair<Int, List<String>>>,
        settings: WorldInfoSettings = WorldInfoSettings(),
        scanDepth: Int = 2,
        personaDescription: String = "",
        characterDescription: String = "",
        characterPersonality: String = "",
        scenario: String = "",
        creatorNotes: String = "",
        characterDepthPrompt: String = "",
        authorsNote: String = "",
    ): WorldInfoTimedState {
        var state = WorldInfoTimedState()
        for ((turn, chatForTurn) in turns) {
            state = activate(
                WorldInfoActivationRequest(
                    entries = entries,
                    chat = chatForTurn,
                    turn = turn,
                    settings = settings.copy(isDryRun = false),
                    timedState = state,
                    scanDepth = scanDepth,
                    personaDescription = personaDescription,
                    characterDescription = characterDescription,
                    characterPersonality = characterPersonality,
                    scenario = scenario,
                    creatorNotes = creatorNotes,
                    characterDepthPrompt = characterDepthPrompt,
                    authorsNote = authorsNote,
                    chatMessageCount = chatForTurn.size,
                ),
            ).timedState
        }
        return state
    }

    private fun normalizeEntry(entry: WorldInfoEntry, chatSize: Int): WorldInfoEntry {
        val (decorators, content) = if (entry.decorators.isEmpty && entry.content.trimStart('\r', '\n').startsWith("@@")) {
            val parsed = WorldInfoDecoratorParser.parse(entry.content)
            parsed.decorators to parsed.content
        } else {
            entry.decorators to entry.content
        }

        // Apply position / depth / role decorator precedence per CCv3 spec:
        // @@position > @@depth > @@reverse_depth > base entry fields.
        val resolvedPosition: WorldInfoPosition
        val resolvedDepth: Int
        when {
            decorators.position != null -> {
                resolvedPosition = decorators.position
                resolvedDepth = if (resolvedPosition == WorldInfoPosition.AT_DEPTH) {
                    (decorators.depth ?: entry.depth).coerceAtLeast(0)
                } else {
                    entry.depth
                }
            }
            decorators.depth != null -> {
                resolvedPosition = WorldInfoPosition.AT_DEPTH
                resolvedDepth = decorators.depth.coerceAtLeast(0)
            }
            decorators.reverseDepth != null -> {
                resolvedPosition = WorldInfoPosition.AT_DEPTH
                resolvedDepth = (chatSize - decorators.reverseDepth).coerceAtLeast(0)
            }
            else -> {
                resolvedPosition = entry.position
                resolvedDepth = entry.depth
            }
        }
        val resolvedRole = decorators.role ?: entry.role

        return if (
            decorators == entry.decorators &&
            content == entry.content &&
            resolvedPosition == entry.position &&
            resolvedDepth == entry.depth &&
            resolvedRole == entry.role
        ) {
            entry
        } else {
            entry.copy(
                content = content,
                decorators = decorators,
                position = resolvedPosition,
                depth = resolvedDepth,
                role = resolvedRole,
            )
        }
    }

    private fun resolveTimedContext(
        entries: List<WorldInfoEntry>,
        turn: Int,
        inputState: WorldInfoTimedState,
        isDryRun: Boolean,
    ): ResolvedTimedContext {
        // When regenerating/swiping at the same or earlier turn, roll back unprotected effects started at >= turn.
        val workingState = if (!isDryRun && turn <= inputState.lastTurn && inputState.lastTurn > 0) {
            inputState.rollbackForRegenerate(turn)
        } else {
            inputState
        }

        val entriesById = entries.associateBy { identity(it) }
        val activeStickyIds = mutableSetOf<String>()
        val activeCooldownIds = mutableSetOf<String>()
        val expiredStickyToCooldown = mutableMapOf<String, WorldInfoTimedEffectRecord>()

        val allStickyIds = (workingState.stickyRecords.keys + workingState.stickyUntil.keys)
        for (id in allStickyIds) {
            val rec = workingState.stickyRecords[id]
            val until = rec?.end ?: workingState.stickyUntil[id] ?: continue
            val started = rec?.start ?: Int.MIN_VALUE
            if (!isDryRun && rec != null && turn <= started && !rec.protected) {
                continue
            }
            if (turn <= until) {
                activeStickyIds += id
            } else {
                // Sticky expired; if the entry also defines cooldown, trigger protected cooldown immediately.
                val entry = entriesById[id]
                val cooldownDuration = entry?.cooldown ?: 0
                if (cooldownDuration > 0 && id !in workingState.cooldownRecords && id !in workingState.cooldownUntil) {
                    val cooldownEnd = until + cooldownDuration
                    if (turn <= cooldownEnd) {
                        val cdRecord = WorldInfoTimedEffectRecord(start = turn, end = cooldownEnd, protected = true)
                        expiredStickyToCooldown[id] = cdRecord
                        activeCooldownIds += id
                    }
                }
            }
        }

        val allCooldownIds = (workingState.cooldownRecords.keys + workingState.cooldownUntil.keys)
        for (id in allCooldownIds) {
            val rec = workingState.cooldownRecords[id]
            val until = rec?.end ?: workingState.cooldownUntil[id] ?: continue
            val started = rec?.start ?: Int.MIN_VALUE
            if (!isDryRun && rec != null && turn <= started && !rec.protected) {
                continue
            }
            if (turn <= until) {
                activeCooldownIds += id
            }
        }

        return ResolvedTimedContext(
            effectiveState = workingState,
            activeStickyIds = activeStickyIds,
            activeCooldownIds = activeCooldownIds,
            expiredStickyToCooldown = expiredStickyToCooldown,
        )
    }

    private fun identity(entry: WorldInfoEntry) = "${entry.source}:${entry.uid}"

    private fun filterGroups(
        candidates: MutableList<WorldInfoEntry>,
        entryScanText: (WorldInfoEntry) -> String,
        transformKeys: (List<String>) -> List<String>,
        settings: WorldInfoSettings,
        activated: Collection<WorldInfoEntry>,
        activeStickyIds: Set<String>,
    ) {
        val alreadyGrouped = activated.flatMap { it.group.split(Regex(",\\s*")).filter(String::isNotBlank) }.toSet()
        candidates.removeAll { candidate -> candidate.group.split(Regex(",\\s*")).any { it.isNotBlank() && it in alreadyGrouped } }

        val groups = candidates
            .filter { it.group.isNotBlank() }
            .flatMap { e -> e.group.split(Regex(",\\s*")).filter(String::isNotBlank).map { it to e } }
            .groupBy({ it.first }, { it.second })

        for ((_, rawMembers) in groups) {
            val candidateIds = candidates.map(::identity).toSet()
            val members = rawMembers.filter { identity(it) in candidateIds }
            if (members.size < 2) continue
            val memberIds = members.map(::identity).toSet()

            // 1. Sticky entries win their inclusion group before scoring/override/weight (1:1 SillyTavern).
            val stickyIds = members.map(::identity).filter { it in activeStickyIds }.toSet()
            if (stickyIds.isNotEmpty()) {
                candidates.removeAll { identity(it) in memberIds && identity(it) !in stickyIds }
                continue
            }

            // 2. Group scoring: when enabled globally or by any member, score all members and drop scored losers < maxScore.
            val scoringActive = settings.useGroupScoring || members.any { it.useGroupScoring == true }
            if (scoringActive) {
                val scores = members.associate { entry ->
                    val primaryKeys = transformKeys(entry.key)
                    val score = if (primaryKeys.isEmpty()) {
                        0
                    } else {
                        val buffer = WorldInfoBuffer(entryScanText(entry))
                        val primaryScore = buffer.matchingKeyCount(primaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                        val secondaryKeys = transformKeys(entry.secondaryKeys)
                        if (secondaryKeys.isNotEmpty()) {
                            val secondaryScore = buffer.matchingKeyCount(secondaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                            when (entry.selectiveLogic) {
                                0 -> primaryScore + secondaryScore
                                3 -> if (secondaryScore == secondaryKeys.size) primaryScore + secondaryScore else primaryScore
                                else -> primaryScore
                            }
                        } else {
                            primaryScore
                        }
                    }
                    identity(entry) to score
                }
                val maxScore = scores.values.maxOrNull() ?: 0
                candidates.removeAll { entry ->
                    val id = identity(entry)
                    id in memberIds &&
                        (entry.useGroupScoring ?: settings.useGroupScoring) &&
                        scores.getValue(id) < maxScore
                }
            }

            val remainingIds = candidates.map(::identity).toSet()
            val survivors = members.filter { identity(it) in remainingIds }
            if (survivors.size < 2) continue
            val survivorIds = survivors.map(::identity).toSet()

            // 3. Prioritize Inclusion (groupOverride / settings.prioritizeInclusion) by highest order, else weighted random.
            val overrideCandidates = if (settings.prioritizeInclusion) survivors else survivors.filter { it.groupOverride }
            val winner = overrideCandidates.maxByOrNull { it.order } ?: run {
                val total = survivors.sumOf { it.groupWeight.coerceAtLeast(0.0) }
                if (total <= 0.0) {
                    survivors.first()
                } else {
                    val roll = random().coerceIn(0.0, 1.0) * total
                    var running = 0.0
                    survivors.firstOrNull {
                        running += it.groupWeight.coerceAtLeast(0.0)
                        roll <= running
                    } ?: survivors.last()
                }
            }
            val winnerId = identity(winner)
            candidates.removeAll { identity(it) in survivorIds && identity(it) != winnerId }
        }
    }

    private fun applyTimedEffects(
        activatedEntries: List<WorldInfoEntry>,
        turn: Int,
        timedContext: ResolvedTimedContext,
        useChatMessageDelay: Boolean,
    ): WorldInfoTimedState {
        val old = timedContext.effectiveState
        val stickyUntil = old.stickyUntil.toMutableMap()
        val cooldownUntil = old.cooldownUntil.toMutableMap()
        val delayUntil = old.delayUntil.toMutableMap()
        val activatedAt = old.activatedAt.toMutableMap()
        val stickyRecords = old.stickyRecords.toMutableMap()
        val cooldownRecords = old.cooldownRecords.toMutableMap()

        // Prune effects that already expired before this turn so newly triggered activations can start fresh cycles.
        stickyUntil.entries.removeAll { it.value < turn }
        stickyRecords.entries.removeAll { it.value.end < turn }
        cooldownUntil.entries.removeAll { it.value < turn }
        cooldownRecords.entries.removeAll { it.value.end < turn }
        delayUntil.entries.removeAll { it.value <= turn }

        // Persist protected cooldowns spawned by sticky expirations on this turn.
        for ((id, rec) in timedContext.expiredStickyToCooldown) {
            cooldownRecords[id] = rec
            cooldownUntil[id] = rec.end
        }

        for (entry in activatedEntries) {
            val id = identity(entry)
            // Keep earliest activation turn so regenerating later turns does not erase prior match history.
            if (id !in activatedAt) {
                activatedAt[id] = turn
            }

            val stickyDuration = entry.sticky ?: 0
            val alreadySticky = id in timedContext.activeStickyIds
            if (stickyDuration > 0 && !alreadySticky) {
                val end = turn + stickyDuration
                stickyUntil[id] = end
                stickyRecords[id] = WorldInfoTimedEffectRecord(start = turn, end = end, protected = false)
            }

            val cooldownDuration = entry.cooldown ?: 0
            if (cooldownDuration > 0 && stickyDuration <= 0 && !alreadySticky && id !in cooldownRecords && id !in cooldownUntil) {
                val end = turn + cooldownDuration
                cooldownUntil[id] = end
                cooldownRecords[id] = WorldInfoTimedEffectRecord(start = turn, end = end, protected = false)
            }

            val delayDuration = entry.delay ?: 0
            if (!useChatMessageDelay && delayDuration > 0) {
                delayUntil[id] = turn + delayDuration
            }
        }

        return WorldInfoTimedState(
            stickyUntil = stickyUntil.toMap(),
            cooldownUntil = cooldownUntil.toMap(),
            delayUntil = delayUntil.toMap(),
            activatedAt = activatedAt.toMap(),
            stickyRecords = stickyRecords.toMap(),
            cooldownRecords = cooldownRecords.toMap(),
            lastTurn = turn,
        )
    }

    private fun makeBuckets(entries: List<WorldInfoEntry>): WorldInfoBuckets {
        val before = mutableListOf<String>()
        val after = mutableListOf<String>()
        val anBefore = mutableListOf<String>()
        val anAfter = mutableListOf<String>()
        val emBefore = mutableListOf<String>()
        val emAfter = mutableListOf<String>()
        val depth = linkedMapOf<Pair<Int, String>, MutableList<String>>()
        val outlets = linkedMapOf<String, MutableList<String>>()

        // Sort descending by order and unshift into prompt buckets (1:1 SillyTavern & CCv3: lower order appears earlier).
        val sortedDesc = entries.withIndex()
            .sortedWith(compareByDescending<IndexedValue<WorldInfoEntry>> { it.value.order }.thenBy { it.index })
            .map { it.value }

        for (e in sortedDesc) {
            if (e.content.isEmpty()) continue
            when (e.position) {
                WorldInfoPosition.BEFORE_CHAR -> before.add(0, e.content)
                WorldInfoPosition.AFTER_CHAR -> after.add(0, e.content)
                WorldInfoPosition.AN_TOP -> anBefore.add(0, e.content)
                WorldInfoPosition.AN_BOTTOM -> anAfter.add(0, e.content)
                WorldInfoPosition.EM_TOP -> emBefore.add(0, e.content)
                WorldInfoPosition.EM_BOTTOM -> emAfter.add(0, e.content)
                WorldInfoPosition.AT_DEPTH -> depth.getOrPut(e.depth to e.role) { mutableListOf() }.add(0, e.content)
                WorldInfoPosition.OUTLET -> if (e.outletName.isNotBlank()) outlets.getOrPut(e.outletName) { mutableListOf() } += e.content
            }
        }
        return WorldInfoBuckets(
            beforeChar = before,
            afterChar = after,
            beforeAn = anBefore,
            afterAn = anAfter,
            beforeEm = emBefore,
            afterEm = emAfter,
            atDepth = depth.map { WorldInfoDepthBucket(it.key.first, it.key.second, it.value) },
            outlets = outlets,
        )
    }
}
