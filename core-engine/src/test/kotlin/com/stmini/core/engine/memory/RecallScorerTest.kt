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

    @Test fun `CJK bigrams and Latin trigger boundaries match`() {
        val cjk = atom("cjk", "喜欢猫咪", listOf("猫"))
        val latin = atom("latin", "The user likes tea", listOf("New York"))
        val scorer = RecallScorer()
        assertEquals("cjk", scorer.lexical("猫", listOf(cjk)).single().atom.id)
        assertEquals("latin", scorer.lexical("I visited New York today", listOf(latin)).single().atom.id)
        assertTrue(scorer.lexical("Yorkshire", listOf(latin)).isEmpty())
    }

    @Test fun `hybrid vector scores include vector-only candidates deterministically`() {
        val rows = listOf(atom("lex", "likes tea often"), atom("vec", "unrelated content"))
        val ranked = RecallScorer(vectorWeight = .8).rank("likes tea", rows, mapOf("vec" to .9), topK = 2)
        assertEquals("vec", ranked.first().atom.id)
    }
}
