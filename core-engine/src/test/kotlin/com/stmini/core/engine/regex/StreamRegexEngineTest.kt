package com.stmini.core.engine.regex

import com.stmini.core.model.DomainResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class StreamRegexEngineTest {
    @Test fun displayReplacementStreamsIncrementallyAndProtectsPartialTags() {
        val rule = StreamRegexRule(
            id = "bold",
            name = "bold",
            pattern = "/<b>/g",
            replacement = "**",
            applyDisplayReplacement = true,
        )
        val session = StreamRegexSession(listOf(rule))
        assertEquals("<", session.accept("<").displayText)
        assertEquals("<b", session.accept("b").displayText)
        assertEquals("**", session.accept(">").displayText)
        assertEquals("**hi", session.accept("hi").displayText)
        assertEquals("**hi there", session.accept(" there").displayText)
        assertTrue(session.triggers.isEmpty())
    }

    @Test fun displayReplacementGuardKeepsIncompleteClosingTagLiteralSafe() {
        val rule = StreamRegexRule(id = "x", pattern = "/SECRET/g", replacement = "HIDDEN", applyDisplayReplacement = true)
        val session = StreamRegexSession(listOf(rule))
        // Incomplete tag at the end stays untouched while stable prefix still resolves.
        assertEquals("HIDDEN and <sp", session.accept("SECRET and <sp").displayText)
        assertEquals("HIDDEN and <span>ok", session.accept("an>ok").displayText)
    }

    @Test fun automationTriggerFiresOncePerMessageAndCapturesGroups() {
        val rule = StreamRegexRule(
            id = "cat",
            name = "Cat Radar",
            pattern = "/(?<word>CAT)/g",
            automationId = "CAT_QR",
            triggerOncePerMessage = true,
        )
        val session = StreamRegexSession(listOf(rule))
        assertTrue(session.accept("my ").triggers.isEmpty())
        val first = session.accept("CAT is here")
        assertEquals(1, first.triggers.size)
        val event = first.triggers.single()
        assertEquals("cat", event.ruleId)
        assertEquals("Cat Radar", event.ruleName)
        assertEquals("CAT_QR", event.automationId)
        assertEquals("CAT", event.matchedText)
        assertEquals(listOf("CAT"), event.captures)
        assertEquals(listOf("cat"), first.matchedRuleIds)
        assertTrue(session.accept(" CAT again").triggers.isEmpty())
        assertEquals(1, session.triggers.size)
    }

    @Test fun nonOnceRuleEmitsOncePerNewMatch() {
        val rule = StreamRegexRule(
            id = "tick",
            pattern = "/x/g",
            automationId = "TICK",
            triggerOncePerMessage = false,
        )
        val session = StreamRegexSession(listOf(rule))
        assertEquals(1, session.accept("x").triggers.size)
        assertEquals(0, session.accept("").triggers.size)
        assertEquals(1, session.accept("x").triggers.size)
        assertEquals(2, session.triggers.size)
    }

    @Test fun minMatchLengthAndDisabledRulesAndSessionSwitch() {
        val rule = StreamRegexRule(
            id = "long",
            name = "long",
            pattern = "/a+/g",
            automationId = "LONG",
            minMatchLength = 3,
        )
        val session = StreamRegexSession(listOf(rule))
        assertTrue(session.accept("a").triggers.isEmpty())
        assertTrue(session.accept("a").triggers.isEmpty())
        val result = session.accept("a")
        assertEquals(1, result.triggers.size)
        assertEquals("aaa", result.triggers.single().matchedText)

        val disabledRule = rule.copy(enabled = false)
        val disabledSession = StreamRegexSession(listOf(disabledRule))
        assertTrue(disabledSession.accept("aaaa").triggers.isEmpty())

        val offSession = StreamRegexSession(listOf(rule.copy(minMatchLength = 1)), enabled = false)
        assertEquals("raww", offSession.accept("raww").displayText)
        assertTrue(offSession.triggers.isEmpty())

        val rules = listOf(
            StreamRegexRule(id = "d", pattern = "/ab/g", replacement = "X", applyDisplayReplacement = true),
            StreamRegexRule(id = "t", pattern = "/ab/g", automationId = "GO"),
        )
        val mixed = StreamRegexSession(rules)
        val res = mixed.accept("ab")
        assertEquals("X", res.displayText)
        assertEquals(1, res.triggers.size)
        mixed.reset()
        assertEquals("", mixed.rawText)
        assertEquals("", mixed.displayText)
        assertTrue(mixed.triggers.isEmpty())
        assertEquals("ab", mixed.accept("ab").rawText)
    }

    @Test fun cumulativeUpdateMatchesIncrementalSession() {
        val rules = listOf(
            StreamRegexRule(id = "r", pattern = "/foo/g", replacement = "bar", applyDisplayReplacement = true, automationId = "F"),
        )
        val incremental = StreamRegexSession(rules)
        incremental.accept("fo")
        val inc = incremental.accept("o")
        val snapshot = StreamRegexSession(rules)
        val snap = snapshot.update("foo")
        assertEquals(inc.displayText, snap.displayText)
        assertEquals(inc.triggers.single().automationId, snap.triggers.single().automationId)
        assertEquals("bar", snap.displayText)
    }

    @Test fun ruleManagerCrudValidatesIdsAndPatternsAndSerializes() {
        var result = StreamRegexRuleManager.add(emptyList(), regex = "/(?<x>abc)/gi", automationId = "ABC", id = "r1", name = "abc")
        assertTrue(result is DomainResult.Ok)
        var rules = (result as DomainResult.Ok).value
        assertEquals(1, rules.size)
        assertEquals("r1", rules.single().id)
        assertEquals("ABC", rules.single().automationId)

        // Duplicate ID rejected.
        val dup = StreamRegexRuleManager.add(rules, regex = "/z/", automationId = "Z", id = "r1")
        assertTrue(dup is DomainResult.Err)
        assertEquals("stream_regex_duplicate_id", (dup as DomainResult.Err).error.code)

        // Invalid regex rejected.
        val invalid = StreamRegexRuleManager.add(rules, regex = "/[unclosed", automationId = "X", id = "r2")
        assertTrue(invalid is DomainResult.Err)
        assertEquals("stream_regex_invalid_pattern", (invalid as DomainResult.Err).error.code)

        // Missing id for add generates one.
        result = StreamRegexRuleManager.add(rules, regex = "/hello/g", automationId = "HI", name = "hi")
        rules = (result as DomainResult.Ok).value
        assertEquals(2, rules.size)
        assertEquals(2, rules.map { it.id }.distinct().size)

        // Update existing fields and validate regex.
        result = StreamRegexRuleManager.update(rules, id = "r1", regex = "/xyz/g", automationId = "XYZ", name = "xyz", applyDisplayReplacement = true, minMatchLength = 2)
        rules = (result as DomainResult.Ok).value
        val updated = rules.first { it.id == "r1" }
        assertEquals("/xyz/g", updated.pattern)
        assertEquals("XYZ", updated.automationId)
        assertEquals("xyz", updated.name)
        assertTrue(updated.applyDisplayReplacement)
        assertEquals(2, updated.minMatchLength)

        val badUpdate = StreamRegexRuleManager.update(rules, id = "r1", regex = "/(/")
        assertTrue(badUpdate is DomainResult.Err)
        val missingUpdate = StreamRegexRuleManager.update(rules, id = "missing", regex = "/a/")
        assertTrue(missingUpdate is DomainResult.Err)
        assertEquals("not_found", (missingUpdate as DomainResult.Err).error.code)

        // List JSON round-trips.
        val listed = StreamRegexRuleManager.list(rules)
        assertEquals(rules, listed)
        val json = StreamRegexRuleManager.listJson(rules)
        assertEquals(rules, StreamRegexRuleManager.decodeRules(json))

        // Delete returns removed list, missing id errors.
        result = StreamRegexRuleManager.delete(rules, "r1")
        rules = (result as DomainResult.Ok).value
        assertEquals(1, rules.size)
        assertTrue(rules.none { it.id == "r1" })
        val missingDelete = StreamRegexRuleManager.delete(rules, "nope")
        assertTrue(missingDelete is DomainResult.Err)
        assertEquals("not_found", (missingDelete as DomainResult.Err).error.code)
    }
}
