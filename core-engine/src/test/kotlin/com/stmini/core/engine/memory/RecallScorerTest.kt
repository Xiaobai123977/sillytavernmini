package com.stmini.core.engine.memory

import com.stmini.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RecallScorerTest {
    private fun atom(id: String, text: String, triggers: List<String> = emptyList(), alwaysOn: Boolean = false) =
        RecallAtom.of(id, "chat:c", RecallKind.FACT, text, triggers, alwaysOn = alwaysOn, createdAtEpochMs = 1, updatedAtEpochMs = 1)

    @Test fun `always on atoms are selected first and budget is respected`() {
        val rows = RecallScorer().rank("irrelevant query", listOf(atom("z", "ordinary"), atom("pin", "always", alwaysOn = true)), topK = 1)
        assertEquals(listOf("pin"), rows.map { it.atom.id })
    }

    @Test fun `always on atom survives a zero character budget and blank query`() {
        val rows = RecallScorer().rank("", listOf(atom("pin", "always", alwaysOn = true)), budgetChars = 0)
        assertEquals(listOf("pin"), rows.map { it.atom.id })
    }

    @Test fun `BASS CJK and Latin triggers use case insensitive substring matching`() {
        val cjk = atom("cjk", "喜欢猫咪", listOf("猫"))
        val latin = atom("latin", "The user likes tea", listOf("New York"))
        val substring = atom("substring", "A place in the north", listOf("York"))
        val scorer = RecallScorer()
        assertEquals("cjk", scorer.lexical("猫", listOf(cjk)).single().atom.id)
        assertEquals("latin", scorer.lexical("i visited NEW YORK today", listOf(latin)).single().atom.id)
        assertEquals("substring", scorer.lexical("Yorkshire", listOf(substring)).single().atom.id)
    }

    @Test fun `hybrid vector scores include vector-only candidates deterministically`() {
        val rows = listOf(atom("lex", "likes tea often"), atom("vec", "unrelated content"))
        val ranked = RecallScorer(vectorWeight = .8).rank("likes tea", rows, mapOf("vec" to .9), topK = 2)
        assertEquals("vec", ranked.first().atom.id)
    }
}
