package com.stmini.core.engine.image

import com.stmini.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ImagePromptPlannerTest {
    private val planner=ImagePromptPlanner()
    @Test fun parsesThinkAndFenceAndSkipsBadRows() {
        val plan=planner.parse("<think>hmm</think>\n```json\n{\"images\":[null,{\"tag\":\"1girl\",\"nl\":\"red hair\"}],\"comic\":{\"panels\":[]},\"changes\":[{\"name\":\"A\",\"new\":true,\"fields\":{\"hair\":\"red\"}}]}\n```")!!
        assertEquals(1,plan.images.size); assertEquals("red hair",plan.images.single().nl); assertNotNull(plan.comic); assertTrue(plan.changes.single().isNew)
    }
    @Test fun globalEntriesRenderLockedAndChatCanOverrideUnlocked() {
        val global=CharAppearanceEntry("a","A","global",hair="black",locked=true)
        assertTrue(planner.buildLibraryText(listOf(global),emptyList()).contains("[locked]"))
        assertTrue(planner.buildLibraryText(listOf(global),listOf(global.copy(hair="blue"))).contains("black"))
    }
    @Test fun templateConditionsAndFallback() {
        assertEquals("AyesC",planner.renderTemplate("A{{#nl}}yes{{/nl}}{{^nl}}no{{/nl}}C",true))
        assertEquals("AnoC",planner.renderTemplate("A{{#nl}}yes{{/nl}}{{^nl}}no{{/nl}}C",false))
        assertEquals("red hair",planner.replaceCharacterFallback("@A",mapOf("A" to "red hair")))
    }
}
