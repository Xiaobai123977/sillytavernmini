package com.stmini.core.engine.group

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GroupChatActivatorTest {
    private val members = listOf(GroupMember("a", "Alice", 0.0), GroupMember("b", "Bob", 0.0), GroupMember("c", "Cara", 0.0))

    @Test fun naturalMentionWinsEvenWhenTalkativenessIsZero() {
        val selected = GroupChatActivator(Random(3)).select(members, emptyList(), input = "Alice please")
        assertEquals(listOf("a"), selected)
    }

    @Test fun naturalExcludesPreviousSpeakerUnlessSelfResponsesAllowed() {
        val history = listOf(GroupMessage("a", "hello"))
        val selected = GroupChatActivator(Random(1)).select(members, history, settings = GroupSettings(defaultTalkativeness = 0.0))
        assertFalse("a" in selected)
        val allowed = GroupChatActivator(Random(1)).select(members, history, settings = GroupSettings(allowSelfResponses = true, defaultTalkativeness = 0.0))
        assertTrue(allowed.isNotEmpty())
    }

    @Test fun naturalKeepsPreviousSpeakerEligibleAfterUserInput() {
        val history = listOf(
            GroupMessage("a", "hello"),
            GroupMessage(isUser = true, text = "Alice, please continue"),
        )
        val selected = GroupChatActivator(Random(1)).select(
            members,
            history,
            input = "Alice, please continue",
            settings = GroupSettings(defaultTalkativeness = 0.0),
        )
        assertEquals(listOf("a"), selected)
    }
    @Test fun pooledDepletesAndResetsAndHonorsDisabledMembers() {
        val activator = GroupChatActivator(Random(4))
        val settings = GroupSettings(activationStrategy = GroupActivationStrategy.POOLED, disabledMemberIds = setOf("c"))
        val first = activator.select(members, emptyList(), settings = settings).single()
        val second = activator.select(members, emptyList(), settings = settings).single()
        assertNotEquals(first, second)
        val third = activator.select(members, emptyList(), settings = settings).single()
        assertTrue(third == "a" || third == "b")
        val fourth = activator.select(members, emptyList(), settings = settings).single()
        assertTrue(fourth == "a" || fourth == "b")
    }

    @Test fun listAndManualAutoMode() {
        assertEquals(listOf("a", "b", "c"), GroupChatActivator().select(members, emptyList(), settings = GroupSettings(activationStrategy = GroupActivationStrategy.LIST)))
        assertTrue(GroupChatActivator(Random(2)).select(members, emptyList(), settings = GroupSettings(activationStrategy = GroupActivationStrategy.MANUAL, autoMode = true)).size == 1)
        assertTrue(GroupChatActivator(Random(2)).select(members, emptyList(), autoMode = true, settings = GroupSettings(activationStrategy = GroupActivationStrategy.MANUAL)).size == 1)
    }
}
