package com.stmini.core.engine.worldinfo

import kotlin.math.ceil

fun interface TokenCounter { fun count(text: String): Int }

/** Persist this value between prompt builds to retain ST sticky/cooldown/delay effects. */
data class WorldInfoTimedState(
    val stickyUntil: Map<String, Int> = emptyMap(),
    val cooldownUntil: Map<String, Int> = emptyMap(),
    val delayUntil: Map<String, Int> = emptyMap(),
    val activatedAt: Map<String, Int> = emptyMap(),
)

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
)

data class WorldInfoDepthBucket(val depth: Int, val role: String, val contents: List<String>)
data class WorldInfoBuckets(
    val beforeChar: List<String> = emptyList(), val afterChar: List<String> = emptyList(),
    val beforeAn: List<String> = emptyList(), val afterAn: List<String> = emptyList(),
    val beforeEm: List<String> = emptyList(), val afterEm: List<String> = emptyList(),
    val atDepth: List<WorldInfoDepthBucket> = emptyList(), val outlets: Map<String, List<String>> = emptyMap(),
)
data class WorldInfoResult(val activated: List<WorldInfoEntry>, val buckets: WorldInfoBuckets, val timedState: WorldInfoTimedState, val recursionPasses: Int)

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
)

/** Deterministic core of the SillyTavern World Info scan. */
class WorldInfoEngine(
    private val random: () -> Double = kotlin.random.Random.Default::nextDouble,
    private val tokenCounter: TokenCounter = TokenCounter { it.trim().split(Regex("\\s+")).count { token -> token.isNotEmpty() } },
) {
    fun activate(request: WorldInfoActivationRequest): WorldInfoResult = activate(
        request.entries, request.chat, request.turn, request.settings, request.timedState,
        request.scanDepth, request.personaDescription, request.characterDescription,
        request.characterPersonality, request.scenario, request.creatorNotes, request.characterDepthPrompt, request.authorsNote,
    )

    fun activate(
        entries: List<WorldInfoEntry>, chat: List<String>, turn: Int = 0,
        settings: WorldInfoSettings = WorldInfoSettings(), timedState: WorldInfoTimedState = WorldInfoTimedState(),
        scanDepth: Int = 2, personaDescription: String = "", characterDescription: String = "",
        characterPersonality: String = "", scenario: String = "", creatorNotes: String = "",
        characterDepthPrompt: String = "", authorsNote: String = "",
    ): WorldInfoResult {
        val ordered = entries.withIndex().sortedWith(compareByDescending<IndexedValue<WorldInfoEntry>> { it.value.order }.thenBy { it.index }).map { it.value }
        val activated = linkedMapOf<String, WorldInfoEntry>()
        val failedProbability = mutableSetOf<String>()
        val recurseBuffer = mutableListOf<String>()
        var tokens = tokenCounter.count("")
        val allowanceByPct = settings.budgetPercent?.let { ceil(settings.maxContext * it / 100.0).toInt().coerceAtLeast(1) } ?: settings.budget
        val budget = if (settings.budgetCap > 0) minOf(allowanceByPct, settings.budgetCap) else allowanceByPct
        val delayLevels = ordered.map { it.delayUntilRecursion }.filter { it > 0 }.distinct().sorted()
        var passes = 0
        var level = 0
        var depthSkew = 0
        val maxPasses = if (settings.maxRecursionSteps > 0) settings.maxRecursionSteps else 100
        while (passes < maxPasses) {
            passes++
            val recursionPass = settings.recursive && passes > 1
            val minActivationsPass = activated.size < settings.minActivations
            val globalDepth = (scanDepth.coerceAtLeast(0) + depthSkew).coerceAtMost(chat.size)
            val scanChat = chat.take(globalDepth).joinToString("\n")
            fun entryScanText(entry: WorldInfoEntry): String {
                val effectiveDepth = if (entry.scanDepth == null) globalDepth else entry.scanDepth.coerceAtLeast(0).coerceAtMost(chat.size)
                val history = chat.take(effectiveDepth).joinToString("\n")
                return buildList {
                    add(history)
                    if (entry.matchPersonaDescription) add(personaDescription)
                    if (entry.matchCharacterDescription) add(characterDescription)
                    if (entry.matchCharacterPersonality) add(characterPersonality)
                    if (entry.matchScenario) add(scenario)
                    if (entry.matchCreatorNotes) add(creatorNotes)
                    if (entry.matchCharacterDepthPrompt) add(characterDepthPrompt)
                    if (entry.matchAuthorsNote) add(authorsNote)
                    if (recursionPass && !entry.excludeRecursion) addAll(recurseBuffer)
                }.filter(String::isNotBlank).joinToString("\n")
            }
            val candidates = ordered.filter { entry ->
                val id = identity(entry)
                if (id in activated || id in failedProbability || entry.disabled) return@filter false
                if (settings.trigger != null && entry.triggers.isNotEmpty() && settings.trigger !in entry.triggers) return@filter false
                if ((timedState.delayUntil[id] ?: Int.MIN_VALUE) > turn) return@filter false
                val sticky = (timedState.stickyUntil[id] ?: Int.MIN_VALUE) >= turn
                val stickyUntil = timedState.stickyUntil[id] ?: Int.MIN_VALUE
                val effectiveCooldownUntil = timedState.cooldownUntil[id]
                    ?: if (stickyUntil < turn && stickyUntil != Int.MIN_VALUE && entry.cooldown != null) stickyUntil + entry.cooldown else Int.MIN_VALUE
                if (effectiveCooldownUntil > turn && !sticky) return@filter false
                if (recursionPass && settings.recursive && entry.excludeRecursion && !sticky) return@filter false
                if (entry.delayUntilRecursion > 0 && !sticky && (!recursionPass || entry.delayUntilRecursion > level)) return@filter false
                if (entry.constant || sticky) return@filter true
                if (entry.key.isEmpty()) return@filter false
                val entryText = entryScanText(entry)
                val buffer = WorldInfoBuffer(entryText)
                val primary = buffer.matchingKeyCount(entry.key, entry, settings.caseSensitive, settings.matchWholeWords)
                if (primary == 0) return@filter false
                if (!entry.selective || entry.secondaryKeys.isEmpty()) return@filter true
                val secondaryCount = buffer.matchingKeyCount(entry.secondaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                when (entry.selectiveLogic) {
                    1 -> secondaryCount < entry.secondaryKeys.size // NOT_ALL is true if any secondary misses
                    2 -> secondaryCount == 0
                    3 -> secondaryCount == entry.secondaryKeys.size
                    else -> secondaryCount > 0
                }
            }.toMutableList()
            if (candidates.isEmpty()) {
                if (activated.size < settings.minActivations && depthSkew < chat.size && (settings.minActivationsDepthMax == 0 || scanDepth.coerceAtLeast(0) + depthSkew < settings.minActivationsDepthMax)) {
                    depthSkew++
                    continue
                }
                val nextDelay = delayLevels.firstOrNull { it > level }
                if (nextDelay != null) {
                    level = nextDelay
                    continue
                }
                break
            }
            filterGroups(candidates, ::entryScanText, settings, activated.values)
            val additions = mutableListOf<WorldInfoEntry>()
            for (entry in candidates) {
                val id = identity(entry)
                val isSticky = (timedState.stickyUntil[id] ?: Int.MIN_VALUE) >= turn
                if (entry.useProbability && entry.probability < 100.0 && !isSticky && random().coerceIn(0.0, 1.0) * 100.0 > entry.probability) {
                    failedProbability += id
                    continue
                }
                val cost = tokenCounter.count(entry.content)
                if (!entry.ignoreBudget && tokens + cost >= budget) continue
                activated[id] = entry
                additions += entry
                if (!entry.ignoreBudget) tokens += cost
            }
            if (additions.isEmpty()) {
                val nextDelay = delayLevels.firstOrNull { it > level }
                if (nextDelay != null) {
                    level = nextDelay
                    continue
                }
                break
            }
            val newText = additions.filterNot { it.preventRecursion }.map { it.content }
            if (settings.recursive && newText.isNotEmpty()) recurseBuffer += newText
            if (!settings.recursive || additions.none { !it.preventRecursion }) break
        }
        if (settings.minActivations > activated.size && depthSkew > 0) Unit
        val state = applyTimedEffects(activated.values.toList(), turn, timedState)
        return WorldInfoResult(activated.values.toList(), makeBuckets(activated.values.toList()), state, passes)
    }

    private fun identity(entry: WorldInfoEntry) = "${entry.source}:${entry.uid}"

    private fun filterGroups(candidates: MutableList<WorldInfoEntry>, entryScanText: (WorldInfoEntry) -> String, settings: WorldInfoSettings, activated: Collection<WorldInfoEntry>) {
        val alreadyGrouped = activated.flatMap { it.group.split(Regex(",\\s*")).filter(String::isNotBlank) }.toSet()
        candidates.removeAll { candidate -> candidate.group.split(Regex(",\\s*")).any { it.isNotBlank() && it in alreadyGrouped } }
        val groups = candidates.filter { it.group.isNotBlank() }.flatMap { e -> e.group.split(Regex(",\\s*")).filter(String::isNotBlank).map { it to e } }.groupBy({ it.first }, { it.second })
        for ((_, members) in groups) {
            if (members.size < 2) continue
            val scored = members.filter { it.useGroupScoring ?: settings.useGroupScoring }
            if (scored.isNotEmpty()) {
                val scores = scored.associateWith { entry ->
                    val buffer = WorldInfoBuffer(entryScanText(entry))
                    val primaryScore = buffer.matchingKeyCount(entry.key, entry, settings.caseSensitive, settings.matchWholeWords)
                    val secondaryScore = buffer.matchingKeyCount(entry.secondaryKeys, entry, settings.caseSensitive, settings.matchWholeWords)
                    primaryScore + if (entry.secondaryKeys.isNotEmpty()) {
                        when (entry.selectiveLogic) {
                            0 -> secondaryScore
                            3 -> if (secondaryScore == entry.secondaryKeys.size) secondaryScore else 0
                            else -> 0
                        }
                    } else 0
                }
                val max = scores.values.maxOrNull() ?: 0
                candidates.removeAll { it in scored && scores.getValue(it) < max }
            }
            val survivors = members.filter { it in candidates }
            if (survivors.size < 2) continue
            val winner = survivors.filter { it.groupOverride }.maxByOrNull { it.order } ?: run {
                val total = survivors.sumOf { it.groupWeight.coerceAtLeast(0.0) }
                if (total <= 0.0) survivors.first() else {
                    val roll = random().coerceIn(0.0, 1.0) * total
                    var running = 0.0
                    survivors.firstOrNull { running += it.groupWeight.coerceAtLeast(0.0); roll <= running } ?: survivors.last()
                }
            }
            candidates.removeAll { it in survivors && it !== winner }
        }
    }

    private fun applyTimedEffects(entries: List<WorldInfoEntry>, turn: Int, old: WorldInfoTimedState): WorldInfoTimedState {
        val sticky = old.stickyUntil.toMutableMap(); val cooldown = old.cooldownUntil.toMutableMap()
        val delay = old.delayUntil.toMutableMap(); val activated = old.activatedAt.toMutableMap()
        entries.forEach { e ->
            val id = identity(e); activated[id] = turn
            if ((e.sticky ?: 0) > 0) sticky[id] = turn + e.sticky!!
            if ((e.cooldown ?: 0) > 0 && (e.sticky ?: 0) <= 0 && (old.stickyUntil[id] ?: Int.MIN_VALUE) < turn) cooldown[id] = maxOf(cooldown[id] ?: Int.MIN_VALUE, turn + e.cooldown!!)
            if ((e.delay ?: 0) > 0) delay[id] = turn + e.delay!!
        }
        sticky.entries.removeAll { it.value < turn }; cooldown.entries.removeAll { it.value <= turn }; delay.entries.removeAll { it.value <= turn }
        return WorldInfoTimedState(sticky, cooldown, delay, activated)
    }

    private fun makeBuckets(entries: List<WorldInfoEntry>): WorldInfoBuckets {
        val before = mutableListOf<String>(); val after = mutableListOf<String>(); val anBefore = mutableListOf<String>(); val anAfter = mutableListOf<String>()
        val emBefore = mutableListOf<String>(); val emAfter = mutableListOf<String>(); val depth = linkedMapOf<Pair<Int, String>, MutableList<String>>(); val outlets = linkedMapOf<String, MutableList<String>>()
        entries.forEach { e -> when (e.position) {
            WorldInfoPosition.BEFORE_CHAR -> before += e.content
            WorldInfoPosition.AFTER_CHAR -> after += e.content
            WorldInfoPosition.AN_TOP -> anBefore += e.content
            WorldInfoPosition.AN_BOTTOM -> anAfter += e.content
            WorldInfoPosition.EM_TOP -> emBefore += e.content
            WorldInfoPosition.EM_BOTTOM -> emAfter += e.content
            WorldInfoPosition.AT_DEPTH -> depth.getOrPut(e.depth to e.role) { mutableListOf() } += e.content
            WorldInfoPosition.OUTLET -> if (e.outletName.isNotBlank()) outlets.getOrPut(e.outletName) { mutableListOf() } += e.content
        } }
        return WorldInfoBuckets(before, after, anBefore, anAfter, emBefore, emAfter, depth.map { WorldInfoDepthBucket(it.key.first, it.key.second, it.value) }, outlets)
    }
}
