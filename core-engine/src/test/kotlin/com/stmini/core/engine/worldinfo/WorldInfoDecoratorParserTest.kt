package com.stmini.core.engine.worldinfo

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WorldInfoDecoratorParserTest {
    @Test
    fun parsesAllSupportedCcv3DecoratorsAndStripsHeaderBlock() {
        val raw = """
            @@activate
            @@dont_activate
            @@activate_only_after 3
            @@activate_only_every 2
            @@keep_activate_after_match
            @@dont_activate_after_match
            @@additional_keys alpha, beta
            @@additional_keys gamma
            @@exclude_keys ban1, ban2
            @@exclude_keys_all req1, req2
            @@is_greeting 1
            @@ignore_on_max_context
            @@scan_depth 5
            @@reverse_depth 2
            @@instruct_depth 40
            @@depth 3
            @@role assistant
            @@position after_desc

            Clean lorebook body line 1
            Clean lorebook body line 2
        """.trimIndent()

        val result = WorldInfoDecoratorParser.parse(raw)
        val dec = result.decorators

        assertTrue(dec.activate)
        assertTrue(dec.dontActivate)
        assertEquals(3, dec.activateOnlyAfter)
        assertEquals(2, dec.activateOnlyEvery)
        assertTrue(dec.keepActivateAfterMatch)
        assertTrue(dec.dontActivateAfterMatch)
        assertEquals(listOf(listOf("alpha", "beta"), listOf("gamma")), dec.additionalKeys)
        assertEquals(listOf("ban1", "ban2"), dec.excludeKeys)
        assertEquals(listOf("req1", "req2"), dec.excludeKeysAll)
        assertEquals(1, dec.isGreeting)
        assertTrue(dec.ignoreOnMaxContext)
        assertEquals(5, dec.scanDepth)
        assertEquals(2, dec.reverseDepth)
        assertEquals(40, dec.instructDepth)
        assertEquals(3, dec.depth)
        assertEquals("assistant", dec.role)
        assertEquals(WorldInfoPosition.AFTER_CHAR, dec.position)
        assertEquals("after_desc", dec.positionName)
        assertTrue(dec.unknownDecorators.isEmpty())
        assertEquals("Clean lorebook body line 1\nClean lorebook body line 2", result.content)
    }

    @Test
    fun unknownDecoratorTriggersChainedFallbacksAndStopsAfterFirstMatch() {
        val raw = """
            @@risu_only_decorator 4
            @@@agn_only_decorator 4
            @@@activate_only_after 6
            @@@activate_only_every 3
            @@depth 5
            @@@instruct_depth 99

            Payload text
        """.trimIndent()

        val result = WorldInfoDecoratorParser.parse(raw)
        val dec = result.decorators

        assertEquals(6, dec.activateOnlyAfter)
        assertNull(dec.activateOnlyEvery)
        assertEquals(5, dec.depth)
        assertNull(dec.instructDepth)
        assertEquals(listOf("@@risu_only_decorator 4", "@@agn_only_decorator 4"), dec.unknownDecorators)
        assertEquals(listOf("@@activate_only_after 6", "@@depth 5"), dec.appliedDecorators)
        assertEquals("Payload text", result.content)
    }

    @Test
    fun invalidArgumentTriggersFallbackAndOrphanFallbackIsIgnored() {
        val raw = """
            @@@activate
            @@role moderator
            @@@role user
            @@activate_only_every 0
            @@@activate_only_every 4
            @@position nonexistent_slot
            @@@position before_desc
            @@depth not_a_number
            @@@depth 2

            Body
        """.trimIndent()

        val result = WorldInfoDecoratorParser.parse(raw)
        val dec = result.decorators

        assertFalse(dec.activate)
        assertEquals("user", dec.role)
        assertEquals(4, dec.activateOnlyEvery)
        assertEquals(WorldInfoPosition.BEFORE_CHAR, dec.position)
        assertEquals("before_desc", dec.positionName)
        assertEquals(2, dec.depth)
        assertEquals("Body", result.content)
    }

    @Test
    fun duplicateSingleDecoratorsKeepFirstWhileAdditionalKeysAccumulates() {
        val raw = """
            @@depth 2
            @@depth 9
            @@role system
            @@role user
            @@additional_keys one, two
            @@additional_keys three

            Final content
        """.trimIndent()

        val result = WorldInfoDecoratorParser.parse(raw)
        val dec = result.decorators

        assertEquals(2, dec.depth)
        assertEquals("system", dec.role)
        assertEquals(listOf(listOf("one", "two"), listOf("three")), dec.additionalKeys)
        assertEquals("Final content", result.content)
    }

    @Test
    fun nonDecoratorContentIsUntouchedAndCrlfAndOnlyDecoratorContentWork() {
        val plain = "  Leading spaces\n@@not_at_top\nLine 3  "
        val plainResult = WorldInfoDecoratorParser.parse(plain)
        assertTrue(plainResult.decorators.isEmpty)
        assertEquals(plain, plainResult.content)

        val crlf = "@@depth 1\r\n@@role user\r\n\r\nHello world"
        val crlfResult = WorldInfoDecoratorParser.parse(crlf)
        assertEquals(1, crlfResult.decorators.depth)
        assertEquals("user", crlfResult.decorators.role)
        assertEquals("Hello world", crlfResult.content)

        val onlyDecorators = "@@activate\n@@role system"
        val onlyResult = WorldInfoDecoratorParser.parse(onlyDecorators)
        assertTrue(onlyResult.decorators.activate)
        assertEquals("system", onlyResult.decorators.role)
        assertEquals("", onlyResult.content)
    }

    @Test
    fun worldInfoParserStripsDecoratorsWithoutMutatingRawJson() {
        val doc = RawJsonDocument.fromJsonString(
            """
            {
              "spec": "lorebook_v3",
              "data": {
                "name": "CCv3 Standalone",
                "entries": [
                  {
                    "id": "dec-1",
                    "keys": ["hero"],
                    "content": "@@depth 2\n@@role assistant\n\nRemember the oath.",
                    "enabled": true,
                    "insertion_order": 50,
                    "use_regex": true
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val parsed = WorldInfoParser.parse(doc, "ccv3-book").single()
        assertEquals("dec-1", parsed.uid)
        assertEquals("Remember the oath.", parsed.content)
        assertEquals(2, parsed.decorators.depth)
        assertEquals("assistant", parsed.decorators.role)
        assertEquals(
            "@@depth 2\n@@role assistant\n\nRemember the oath.",
            parsed.raw["content"]?.jsonPrimitive?.content,
        )
    }
}
