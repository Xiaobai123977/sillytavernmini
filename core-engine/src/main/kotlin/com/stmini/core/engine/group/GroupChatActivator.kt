package com.stmini.core.engine.group

import kotlin.random.Random

enum class GroupActivationStrategy { NATURAL, LIST, MANUAL, POOLED }
data class GroupMember(val id: String, val name: String, val talkativeness: Double? = null, val enabled: Boolean = true)
data class GroupMessage(val memberId: String? = null, val text: String = "", val isUser: Boolean = false, val isSystem: Boolean = false, val isNarrator: Boolean = false)
data class GroupSettings(
    val activationStrategy: GroupActivationStrategy = GroupActivationStrategy.NATURAL,
    val disabledMemberIds: Set<String> = emptySet(), val allowSelfResponses: Boolean = false,
    val autoMode: Boolean = false, val defaultTalkativeness: Double = 0.5,
)

/** Deterministic group member selection. POOLED state is retained across calls and reset after pool depletion. */
class GroupChatActivator(private val random: Random = Random.Default) {
    private val spokenInPool = linkedSetOf<String>()

    fun select(members: List<GroupMember>, messages: List<GroupMessage>, input: String = "", settings: GroupSettings = GroupSettings(), autoMode: Boolean = false): List<String> {
        val enabled = members.filter { it.enabled && it.id !in settings.disabledMemberIds }
        if (enabled.isEmpty()) return emptyList()
        return when (settings.activationStrategy) {
            GroupActivationStrategy.LIST -> enabled.map { it.id }.distinct()
            GroupActivationStrategy.MANUAL -> if (autoMode || settings.autoMode) listOf(enabled[random.nextInt(enabled.size)].id) else emptyList()
            GroupActivationStrategy.POOLED -> pooled(enabled, messages, input)
            GroupActivationStrategy.NATURAL -> natural(enabled, messages, input, settings)
        }
    }

    fun resetPool() { spokenInPool.clear() }

    private fun pooled(members: List<GroupMember>, messages: List<GroupMessage>, input: String): List<String> {
        if (input.isNotEmpty()) spokenInPool.clear()
        val available = members.filter { it.id !in spokenInPool }
        if (available.isEmpty()) spokenInPool.clear()
        val pool = if (available.isEmpty()) members else available
        val current = if (input.isNotEmpty()) null else messages.lastOrNull { !it.isSystem && !it.isNarrator && !it.isUser }?.memberId
        val eligible = pool.filter { pool.size == 1 || it.id != current }.ifEmpty { pool }
        val choice = eligible[random.nextInt(eligible.size)]
        spokenInPool += choice.id
        if (spokenInPool.containsAll(members.map { it.id })) spokenInPool.clear()
        return listOf(choice.id)
    }

    private fun natural(members: List<GroupMember>, messages: List<GroupMessage>, input: String, settings: GroupSettings): List<String> {
        val previous = if (input.isEmpty()) {
            messages.lastOrNull()?.takeUnless { it.isUser || it.isSystem || it.isNarrator }?.memberId
        } else {
            null
        }
        val eligible = members.filter { settings.allowSelfResponses || it.id != previous }
        if (eligible.isEmpty()) return listOf(members[random.nextInt(members.size)].id)
        val activated = mutableListOf<String>()
        val words = words(input)
        for (word in words) {
            val mention = eligible.firstOrNull { member -> words(member.name).contains(word) }
            if (mention != null) activated += mention.id
        }
        for (member in eligible.shuffled(random)) {
            val probability = (member.talkativeness ?: settings.defaultTalkativeness).coerceIn(0.0, 1.0)
            if (random.nextDouble() <= probability) activated += member.id
        }
        if (activated.isEmpty()) {
            val positive = eligible.filter { (it.talkativeness ?: settings.defaultTalkativeness) > 0.0 }
            val fallback = positive.ifEmpty { members }
            activated += fallback[random.nextInt(fallback.size)].id
        }
        return activated.distinct()
    }

    private fun words(text: String): List<String> = Regex("[\\p{L}\\p{N}_]+", RegexOption.IGNORE_CASE).findAll(text).map { it.value.lowercase() }.toList()
}
