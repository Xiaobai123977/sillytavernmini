package com.stmini.core.engine.worldinfo

import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.regex.RegexApplyOptions
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScript
import com.stmini.core.model.RawJsonDocument
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WorldInfoEngineTest {
    private fun entry(uid: String, key: String, content: String = "<$uid>", vararg extras: Pair<String, JsonElement>) = WorldInfoParser.parse(
        RawJsonDocument.fromJsonObject(JsonObject(mapOf("entries" to JsonObject(mapOf(uid to buildJsonObject {
            put("key", JsonArray(listOf(JsonPrimitive(key))))
            put("content", content)
            extras.forEach { (k, v) -> put(k, v) }
        }))))), "test"
    ).single()

    @Test fun `reasoning text is stripped before world info matching and placements run`() {
        val reasoningScript = RegexScript(findRegex = "secret", replaceString = "masked", placement = setOf(RegexPlacement.REASONING.value))
        val worldInfoScript = RegexScript(findRegex = "alias", replaceString = "dragon", placement = setOf(RegexPlacement.WORLD_INFO.value))
        val source = "<think>secret and alias</think> hello alias"
        val parsed = ReasoningParser.parseStreaming(source, strict = false)
        val scanned = RegexEngine.apply(listOf(worldInfoScript), parsed.content, RegexApplyOptions(RegexPlacement.WORLD_INFO))
        val reasoning = RegexEngine.apply(listOf(reasoningScript), parsed.reasoning, RegexApplyOptions(RegexPlacement.REASONING))
        assertFalse(WorldInfoEngine().activate(listOf(entry("secret", "secret")), listOf(scanned)).activated.isNotEmpty())
        assertEquals("masked and alias", reasoning)
        assertTrue(WorldInfoEngine().activate(listOf(entry("dragon", "dragon")), listOf(scanned)).activated.isNotEmpty())
    }

    @Test fun parsesStandaloneAliasesAndRetainsUnknownFields() {
        val doc = RawJsonDocument.fromJsonString("""{"entries":{"17":{"keys":["alpha"],"secondary_keys":["beta"],"name":"memo","content":"body","insertion_order":9,"position":"at_depth","depth":7,"role":"user","enabled":false,"probability":45,"useProbability":false,"extensions":{"prevent_recursion":true,"outlet_name":"x","future_field":{"v":1}},"mystery":23}}}""")
        val parsed = WorldInfoParser.parse(doc).single()
        assertEquals("17", parsed.uid); assertEquals(listOf("alpha"), parsed.key); assertEquals(listOf("beta"), parsed.secondaryKeys)
        assertEquals("memo", parsed.comment); assertEquals(9, parsed.order); assertEquals(WorldInfoPosition.AT_DEPTH, parsed.position)
        assertEquals("user", parsed.role); assertTrue(parsed.disabled); assertTrue(parsed.preventRecursion); assertEquals("x", parsed.outletName)
        assertEquals(23, parsed.raw["mystery"]?.jsonPrimitive?.int)
    }

    @Test fun parsesObjectArrayAndAllPositionEnums() {
        val positions = listOf("before_char", "after_char", "ANTop", "ANBottom", "at_depth", "EMTop", "EMBottom", "outlet")
        val entries = positions.mapIndexed { i, p -> """{"uid":"$i","position":"$p","content":"c$i"}""" }.joinToString(",")
        val doc = RawJsonDocument.fromJsonString("""{"entries":[$entries]}""")
        assertEquals(WorldInfoPosition.entries, WorldInfoParser.parse(doc).map { it.position })
        val numeric = RawJsonDocument.fromJsonString("""{"entries":{"x":{"position":7}}}""")
        assertEquals(WorldInfoPosition.OUTLET, WorldInfoParser.parse(numeric).single().position)
    }

    @Test fun parsesAllThreeCommunityFixturesWithoutDroppingEntries() {
        val fixtureDir = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.exists(it.resolve("docs_archive/test_cards")) }.resolve("docs_archive/test_cards")
        val expectedCounts = mapOf("xiaobaix_chicago_world.json" to 25, "world_simulator_render_card.json" to 26, "mvu_sample_card.json" to 4)
        for ((name, fixtureCount) in expectedCounts) {
            val path = fixtureDir.resolve(name).toAbsolutePath().normalize()
            assertTrue(Files.exists(path), "fixture missing $path")
            val root = RawJsonDocument.fromJsonString(Files.readString(path))
            val parsed = WorldInfoParser.parse(root, name)
            val json = root.root.jsonObject
            val data = json["data"]?.jsonObject
            val expected = (json["entries"] ?: json["character_book"]?.jsonObject?.get("entries") ?: data?.get("character_book")?.jsonObject?.get("entries"))
                ?.let { if (it is JsonArray) it.size else if (it is JsonObject) it.size else 0 } ?: 0
            assertEquals(fixtureCount, expected, "$name fixture entry count")
            assertEquals(expected, parsed.size, name)
            assertTrue(parsed.all { it.source == name })
        }
    }

    @Test fun mvuExtensionsOverridePositionAndNumericRoleUsesPromptRoleNames() {
        val fixtureDir = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { Files.exists(it.resolve("docs_archive/test_cards")) }.resolve("docs_archive/test_cards")
        val parsed = WorldInfoParser.parse(RawJsonDocument.fromJsonString(Files.readString(fixtureDir.resolve("mvu_sample_card.json"))))
        val depthEntries = parsed.filter { it.uid in setOf("1", "2", "3") }
        assertEquals(3, depthEntries.size)
        assertTrue(depthEntries.all { it.position == WorldInfoPosition.AT_DEPTH && it.role == "system" })
    }

    @Test fun selectiveLogicImplementsAllFourModes() {
        fun run(logic: Int, secondaries: List<String>, text: String): Boolean {
            val e = entry("e", "primary", "hit", "selective" to JsonPrimitive(true), "selectiveLogic" to JsonPrimitive(logic), "keysecondary" to JsonArray(secondaries.map(::JsonPrimitive)))
            return WorldInfoEngine().activate(listOf(e), listOf(text)).activated.isNotEmpty()
        }
        assertTrue(run(0, listOf("yes", "no"), "primary yes")); assertFalse(run(0, listOf("yes"), "primary"))
        assertTrue(run(1, listOf("yes", "no"), "primary yes")); assertFalse(run(1, listOf("yes"), "primary yes"))
        assertTrue(run(2, listOf("yes", "no"), "primary")); assertFalse(run(2, listOf("yes"), "primary yes"))
        assertTrue(run(3, listOf("yes", "no"), "primary yes no")); assertFalse(run(3, listOf("yes", "no"), "primary yes"))
    }

    @Test fun globalAndEntryScanDepthLimitHistoryAndContextFlagsControlScanning() {
        val tooOld = entry("old", "ancient", "old")
        assertTrue(WorldInfoEngine().activate(listOf(tooOld), listOf("recent", "middle", "ancient"), scanDepth = 2).activated.isEmpty())
        val perEntry = tooOld.copy(scanDepth = 3)
        assertEquals("old", WorldInfoEngine().activate(listOf(perEntry), listOf("recent", "middle", "ancient"), scanDepth = 1).activated.single().uid)

        val persona = entry("persona", "persona-term", "persona hit", "matchPersonaDescription" to JsonPrimitive(true))
        val character = entry("character", "character-term", "character hit", "matchCharacterDescription" to JsonPrimitive(true))
        val noFlag = entry("no-flag", "hidden-term", "hidden hit")
        val result = WorldInfoEngine().activate(
            listOf(persona, character, noFlag), emptyList(),
            personaDescription = "persona-term", characterDescription = "character-term", scenario = "hidden-term",
        )
        assertEquals(setOf("persona", "character"), result.activated.map { it.uid }.toSet())
    }

    @Test fun delayLevelsAdvanceOnlyAfterAnEmptyPassAndGroupsExcludeEarlierActivations() {
        val first = entry("first", "start", "seed", "group" to JsonPrimitive("shared"))
        val next = entry("next", "seed", "branch")
        val delayed = entry("delayed", "start", "late", "delayUntilRecursion" to JsonPrimitive(1))
        val delayedResult = WorldInfoEngine().activate(
            listOf(first, next, delayed), listOf("start"),
            settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 8),
        )
        assertEquals(listOf("first", "next", "delayed"), delayedResult.activated.map { it.uid })
        assertTrue(delayedResult.recursionPasses >= 4)

        val crossStep = entry("cross", "seed", "cross", "group" to JsonPrimitive("shared"))
        val groupResult = WorldInfoEngine().activate(
            listOf(first, crossStep), listOf("start"),
            settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 5),
        )
        assertEquals(listOf("first"), groupResult.activated.map { it.uid })
    }

    @Test fun regexCaseAndWholeWordMatching() {
        val regex = entry("r", "/c.t/i", "regex")
        assertEquals(1, WorldInfoEngine().activate(listOf(regex), listOf("A CAT here")).activated.size)
        val sensitive = entry("s", "Cat", "s", "caseSensitive" to JsonPrimitive(true))
        assertTrue(WorldInfoEngine().activate(listOf(sensitive), listOf("cat")).activated.isEmpty())
        val whole = entry("w", "cat", "w", "matchWholeWords" to JsonPrimitive(true))
        assertTrue(WorldInfoEngine().activate(listOf(whole), listOf("concatenate")).activated.isEmpty())
        assertEquals(1, WorldInfoEngine().activate(listOf(whole), listOf("猫cat!猫")).activated.size)
    }

    @Test fun recursionHonorsExcludePreventAndDelayedLevels() {
        val first = entry("a", "start", "seed")
        val normal = entry("b", "seed", "normal")
        val excluded = entry("c", "seed", "excluded", "excludeRecursion" to JsonPrimitive(true))
        val delayed = entry("d", "seed", "delayed", "delayUntilRecursion" to JsonPrimitive(2))
        val settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 5)
        val result = WorldInfoEngine().activate(listOf(first, normal, excluded, delayed), listOf("start"), settings = settings)
        assertEquals(setOf("a", "b", "d"), result.activated.map { it.uid }.toSet())
        val prevented = entry("p", "start", "secret seed", "preventRecursion" to JsonPrimitive(true))
        val dependent = entry("q", "secret", "dependent")
        assertTrue(WorldInfoEngine().activate(listOf(prevented, dependent), listOf("start"), settings = settings).activated.map { it.uid }.toSet().contains("p"))
        assertFalse(WorldInfoEngine().activate(listOf(prevented, dependent), listOf("start"), settings = settings).activated.map { it.uid }.contains("q"))
    }

    @Test fun recursionBufferDoesNotReintroduceChatOutsideScanDepth() {
        val a = entry("a", "launch", "branch")
        val b = entry("b", "branch", "deeper branch")
        val c = entry("c", "ancient_secret", "secret activated")
        val result = WorldInfoEngine().activate(
            listOf(a, b, c),
            listOf("launch", "message two", "message three", "message four", "ancient_secret"),
            settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 5),
            scanDepth = 1,
        )
        assertEquals(setOf("a", "b"), result.activated.map { it.uid }.toSet())
    }

    @Test fun minActivationsRunsRecursionBeforeExpandingChatDepth() {
        val a = entry("a", "launch", "branch")
        val b = entry("b", "branch", "deeper branch")
        val c = entry("c", "older_match", "older activated")
        val result = WorldInfoEngine().activate(
            listOf(a, b, c), listOf("launch", "message two", "older_match"),
            settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 6, minActivations = 2),
            scanDepth = 1,
        )
        assertEquals(setOf("a", "b"), result.activated.map { it.uid }.toSet())
    }

    @Test fun minActivationsExpandsGlobalDepthButKeepsExplicitEntryDepthBounded() {
        val bounded = entry("bounded", "older_only", "bounded", "scanDepth" to JsonPrimitive(1))
        val expanded = entry("expanded", "ancient", "expanded")
        val result = WorldInfoEngine().activate(
            listOf(bounded, expanded), listOf("recent", "older_only", "ancient"),
            settings = WorldInfoSettings(minActivations = 1, minActivationsDepthMax = 3),
            scanDepth = 1,
        )
        assertEquals(listOf("expanded"), result.activated.map { it.uid })
        assertTrue(result.recursionPasses >= 3)

        assertTrue(WorldInfoEngine().activate(
            listOf(expanded), listOf("recent", "middle", "ancient"),
            settings = WorldInfoSettings(minActivations = 1, minActivationsDepthMax = 2), scanDepth = 2,
        ).activated.isEmpty())
    }

    @Test fun minActivationsScansOlderMessagesAndRespectsMaximumDepth() {
        val lore = entry("e", "ancient", "found")
        val result = WorldInfoEngine().activate(entries = listOf(lore), chat = listOf("recent", "ancient"), settings = WorldInfoSettings(minActivations = 1, minActivationsDepthMax = 2), scanDepth = 1)
        assertEquals("e", result.activated.single().uid)
        assertTrue(WorldInfoEngine().activate(listOf(lore), listOf("recent", "ancient"), settings = WorldInfoSettings(minActivations = 1, minActivationsDepthMax = 1), scanDepth = 1).activated.isEmpty())
    }

    @Test fun groupsOverrideWeightAndScoring() {
        val high = entry("high", "alpha", "high", "group" to JsonPrimitive("g"), "groupOverride" to JsonPrimitive(true), "order" to JsonPrimitive(1))
        val lowOverride = entry("low", "beta", "low", "group" to JsonPrimitive("g"), "groupOverride" to JsonPrimitive(true), "order" to JsonPrimitive(8))
        assertEquals("low", WorldInfoEngine().activate(listOf(high, lowOverride), listOf("alpha beta")).activated.single().uid)
        val weightedA = entry("a", "alpha", "A", "group" to JsonPrimitive("g"), "groupWeight" to JsonPrimitive(100))
        val weightedB = entry("b", "beta", "B", "group" to JsonPrimitive("g"), "groupWeight" to JsonPrimitive(1))
        assertEquals("b", WorldInfoEngine(random = { 0.999 }).activate(listOf(weightedA, weightedB), listOf("alpha beta")).activated.single().uid)
        val scoreA = entry("sa", "alpha", "A", "group" to JsonPrimitive("g"), "useGroupScoring" to JsonPrimitive(true))
        val scoreB = entry("sb", "alpha", "B", "group" to JsonPrimitive("g"), "useGroupScoring" to JsonPrimitive(true), "key" to JsonArray(listOf(JsonPrimitive("alpha"), JsonPrimitive("beta"))))
        assertEquals("sb", WorldInfoEngine().activate(listOf(scoreA, scoreB), listOf("alpha beta")).activated.single().uid)
    }

    @Test fun andAllSecondaryMatchesContributeToGroupScoring() {
        val primaryOnly = entry(
            "primary-only", "alpha", "primary", "group" to JsonPrimitive("scored"),
            "useGroupScoring" to JsonPrimitive(true),
        )
        val andAll = entry(
            "and-all", "alpha", "and all", "group" to JsonPrimitive("scored"),
            "useGroupScoring" to JsonPrimitive(true), "selective" to JsonPrimitive(true),
            "selectiveLogic" to JsonPrimitive(3),
            "keysecondary" to JsonArray(listOf(JsonPrimitive("beta"), JsonPrimitive("gamma"))),
        )
        val result = WorldInfoEngine().activate(listOf(primaryOnly, andAll), listOf("alpha beta gamma"))
        assertEquals(listOf("and-all"), result.activated.map { it.uid })
    }

    @Test fun groupScoringUsesEachEntriesScanDepthAndContextFlags() {
        val recentWinner = entry(
            "recent", "shared", "recent", "group" to JsonPrimitive("contexts"),
            "useGroupScoring" to JsonPrimitive(true), "scanDepth" to JsonPrimitive(1),
            "key" to JsonArray(listOf(JsonPrimitive("shared"), JsonPrimitive("recent_mark"))),
        )
        val contextualWinner = entry(
            "contextual", "shared", "contextual", "group" to JsonPrimitive("contexts"),
            "useGroupScoring" to JsonPrimitive(true), "scanDepth" to JsonPrimitive(2),
            "matchScenario" to JsonPrimitive(true),
            "key" to JsonArray(listOf(JsonPrimitive("shared"), JsonPrimitive("older_mark"), JsonPrimitive("scenario_mark"))),
        )
        val result = WorldInfoEngine().activate(
            listOf(recentWinner, contextualWinner), listOf("shared recent_mark", "older_mark"),
            scanDepth = 1, scenario = "scenario_mark",
        )
        assertEquals(listOf("contextual"), result.activated.map { it.uid })
    }

    @Test fun timedEffectsPersistAcrossTurns() {
        val sticky = entry("s", "ping", "sticky", "sticky" to JsonPrimitive(2), "cooldown" to JsonPrimitive(3))
        val engine = WorldInfoEngine()
        val first = engine.activate(listOf(sticky), listOf("ping"), turn = 1)
        assertEquals(1, first.activated.size)
        assertEquals(1, engine.activate(listOf(sticky), listOf("none"), turn = 2, timedState = first.timedState).activated.size)
        val afterSticky = engine.activate(listOf(sticky), listOf("ping"), turn = 4, timedState = first.timedState)
        assertTrue(afterSticky.activated.isEmpty())
        assertEquals(1, engine.activate(listOf(sticky), listOf("ping"), turn = 7, timedState = first.timedState).activated.size)
        val delayed = entry("d", "ping", "delayed", "delay" to JsonPrimitive(2))
        val delayedState = engine.activate(listOf(delayed), listOf("ping"), turn = 1).timedState
        assertTrue(engine.activate(listOf(delayed), listOf("ping"), turn = 2, timedState = delayedState).activated.isEmpty())
        assertEquals(1, engine.activate(listOf(delayed), listOf("ping"), turn = 4, timedState = delayedState).activated.size)
    }

    @Test fun probabilityBudgetAndIgnoreBudgetAreDeterministic() {
        val maybe = entry("p", "x", "p", "useProbability" to JsonPrimitive(true), "probability" to JsonPrimitive(0))
        assertTrue(WorldInfoEngine(random = { 0.5 }).activate(listOf(maybe), listOf("x")).activated.isEmpty())
        val regular = entry("r", "x", "123456", "order" to JsonPrimitive(2))
        val ignored = entry("i", "x", "ignored", "ignoreBudget" to JsonPrimitive(true), "order" to JsonPrimitive(1))
        val got = WorldInfoEngine(tokenCounter = TokenCounter { it.length }).activate(listOf(regular, ignored), listOf("x"), settings = WorldInfoSettings(budget = 5))
        assertEquals(listOf("i"), got.activated.map { it.uid })
    }

    @Test fun emitsEveryInjectionBucketInOrder() {
        val values = WorldInfoPosition.entries.mapIndexed { i, p -> entry("$i", "x", "v$i", "position" to JsonPrimitive(p.upstreamValue), "depth" to JsonPrimitive(3), "role" to JsonPrimitive("assistant"), "outletName" to JsonPrimitive("slot")) }
        val buckets = WorldInfoEngine().activate(values, listOf("x")).buckets
        assertEquals(listOf("v0"), buckets.beforeChar); assertEquals(listOf("v1"), buckets.afterChar)
        assertEquals(listOf("v2"), buckets.beforeAn); assertEquals(listOf("v3"), buckets.afterAn)
        assertEquals(listOf("v5"), buckets.beforeEm); assertEquals(listOf("v6"), buckets.afterEm)
        assertEquals(WorldInfoDepthBucket(3, "assistant", listOf("v4")), buckets.atDepth.single())
        assertEquals(listOf("v7"), buckets.outlets["slot"])
    }
}
