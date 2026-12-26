package com.stmini.core.engine.worldinfo

import com.stmini.core.model.RawJsonDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WorldInfoParityTest {
    private fun entry(uid: String, key: List<String>, content: String, vararg extras: Pair<String, JsonElement>) =
        WorldInfoParser.parse(
            RawJsonDocument.fromJsonObject(
                JsonObject(
                    mapOf(
                        "entries" to JsonObject(
                            mapOf(
                                uid to buildJsonObject {
                                    put("key", JsonArray(key.map(::JsonPrimitive)))
                                    put("content", content)
                                    extras.forEach { (k, v) -> put(k, v) }
                                },
                            ),
                        ),
                    ),
                ),
            ),
            "parity",
        ).single()

    @Test
    fun activateAndDontActivateAndGatingDecoratorsFollowCcv3Semantics() {
        val forceOn = entry("on", emptyList(), "@@activate\n@@dont_activate\nAlways on")
        val forceOff = entry("off", listOf("trigger"), "@@dont_activate\nSuppressed")
        val after = entry("after", listOf("trigger"), "@@activate_only_after 3\nLate bloomer")
        val every = entry("every", listOf("trigger"), "@@activate_only_every 2\nPeriodic")
        val greeting1 = entry("g1", listOf("trigger"), "@@is_greeting 1\nGreeting one only")
        val maxCtx = entry("max", listOf("trigger"), "@@ignore_on_max_context\nTrim at max")

        val engine = WorldInfoEngine()

        val turn2 = engine.activate(
            WorldInfoActivationRequest(
                entries = listOf(forceOn, forceOff, after, every, greeting1, maxCtx),
                chat = listOf("trigger"),
                turn = 2,
                assistantMessageCount = 2,
                activeGreetingIndex = 0,
                atMaxContext = true,
            ),
        )
        assertEquals(setOf("on", "every"), turn2.activated.map { it.uid }.toSet())
        assertEquals(WorldInfoActivationReason.DECORATOR, turn2.traces.first { it.uid == "on" }.reason)

        val turn3 = engine.activate(
            WorldInfoActivationRequest(
                entries = listOf(forceOn, forceOff, after, every, greeting1, maxCtx),
                chat = listOf("trigger"),
                turn = 3,
                assistantMessageCount = 3,
                activeGreetingIndex = 1,
                atMaxContext = false,
            ),
        )
        assertEquals(setOf("on", "after", "g1", "max"), turn3.activated.map { it.uid }.toSet())
    }

    @Test
    fun keepAndDontActivateAfterMatchUseTimedHistoryAndSurviveLaterRegenerate() {
        val stickyMatch = entry("keep", listOf("rune"), "@@keep_activate_after_match\nKept forever")
        val oneShot = entry("once", listOf("rune"), "@@dont_activate_after_match\nOnly once")
        val engine = WorldInfoEngine()

        val t1 = engine.activate(listOf(stickyMatch, oneShot), listOf("rune"), turn = 1)
        assertEquals(setOf("keep", "once"), t1.activated.map { it.uid }.toSet())

        val t2 = engine.activate(listOf(stickyMatch, oneShot), listOf("nothing here"), turn = 2, timedState = t1.timedState)
        assertEquals(listOf("keep"), t2.activated.map { it.uid })
        assertEquals(WorldInfoActivationReason.DECORATOR, t2.traces.single().reason)

        // Regenerate turn 2: turn 1 match history must still be intact!
        val t2Regen = engine.activate(listOf(stickyMatch, oneShot), listOf("rune"), turn = 2, timedState = t2.timedState)
        assertEquals(listOf("keep"), t2Regen.activated.map { it.uid })
    }

    @Test
    fun additionalKeysAndExcludeKeysAndExcludeKeysAllControlMatching() {
        val multiAdditional = entry(
            "add",
            listOf("sword"),
            "@@additional_keys fire, ice\n@@additional_keys forged\nEnchanted blade",
        )
        val excludeAny = entry("ex-any", listOf("sword"), "@@exclude_keys cursed, broken\nClean blade")
        val excludeAll = entry("ex-all", listOf("sword"), "@@exclude_keys_all rust, dull\nUsable blade")

        val engine = WorldInfoEngine()
        val res1 = engine.activate(listOf(multiAdditional, excludeAny, excludeAll), listOf("sword ice forged rust"))
        assertEquals(setOf("add", "ex-any", "ex-all"), res1.activated.map { it.uid }.toSet())
        assertEquals(listOf("ice", "forged"), res1.traces.first { it.uid == "add" }.matchedAdditionalKeys)

        val res2 = engine.activate(listOf(multiAdditional, excludeAny, excludeAll), listOf("sword ice cursed rust dull"))
        assertTrue(res2.activated.isEmpty())
    }

    @Test
    fun positionDepthReverseDepthRoleAndScanDepthDecoratorsApplyPrecedence() {
        val byDepth = entry("d", listOf("x"), "@@depth 2\n@@role assistant\nDepth body")
        val byReverse = entry("rev", listOf("x"), "@@reverse_depth 1\n@@role user\nReverse body")
        val posOverridesDepth = entry("pos", listOf("x"), "@@position after_desc\n@@depth 9\nAfter desc body")
        val boundedScan = entry("scan", listOf("old"), "@@scan_depth 1\nShould not match")

        val result = WorldInfoEngine().activate(
            entries = listOf(byDepth, byReverse, posOverridesDepth, boundedScan),
            chat = listOf("x", "middle", "old"),
            scanDepth = 3,
        )

        assertEquals(setOf("d", "rev", "pos"), result.activated.map { it.uid }.toSet())
        assertEquals(listOf("After desc body"), result.buckets.afterChar)
        assertTrue(result.buckets.atDepth.contains(WorldInfoDepthBucket(2, "assistant", listOf("Depth body"))))
        // chat.size = 3, reverse_depth = 1 -> effective depth = 3 - 1 = 2
        assertTrue(result.buckets.atDepth.contains(WorldInfoDepthBucket(2, "user", listOf("Reverse body"))))
    }

    @Test
    fun minActivationsExpandsDepthEvenWhenNonRecursiveAndInitialPassPartiallyActivates() {
        val recent = entry("r", listOf("turn1"), "recent")
        val older = entry("o", listOf("turn3"), "older")
        val result = WorldInfoEngine().activate(
            entries = listOf(recent, older),
            chat = listOf("turn1", "turn2", "turn3"),
            settings = WorldInfoSettings(recursive = false, minActivations = 2, minActivationsDepthMax = 3),
            scanDepth = 1,
        )
        assertEquals(listOf("r", "o"), result.activated.map { it.uid })
        assertEquals(3, result.recursionPasses)
    }

    @Test
    fun groupFilteringGivesStickyPrecedenceAndSupportsGlobalPrioritizeInclusion() {
        val stickyWinner = entry(
            "sticky",
            listOf("seed"),
            "sticky body",
            "group" to JsonPrimitive("faction"),
            "sticky" to JsonPrimitive(2),
            "order" to JsonPrimitive(1),
            "useGroupScoring" to JsonPrimitive(true),
        )
        val highScoreRival = entry(
            "rival",
            listOf("a", "b", "c"),
            "rival body",
            "group" to JsonPrimitive("faction"),
            "groupOverride" to JsonPrimitive(true),
            "order" to JsonPrimitive(99),
            "useGroupScoring" to JsonPrimitive(true),
        )
        val engine = WorldInfoEngine()
        val turn1 = engine.activate(listOf(stickyWinner, highScoreRival), listOf("seed"), turn = 1)
        assertEquals(listOf("sticky"), turn1.activated.map { it.uid })

        // On turn 2, stickyWinner is sticky so it MUST beat rival despite rival having higher score & groupOverride!
        val turn2 = engine.activate(listOf(stickyWinner, highScoreRival), listOf("a b c"), turn = 2, timedState = turn1.timedState)
        assertEquals(listOf("sticky"), turn2.activated.map { it.uid })

        // Global prioritizeInclusion deterministically chooses highest order regardless of random roll.
        val low = entry("low", listOf("go"), "low", "group" to JsonPrimitive("g"), "order" to JsonPrimitive(10), "groupWeight" to JsonPrimitive(100))
        val high = entry("high", listOf("go"), "high", "group" to JsonPrimitive("g"), "order" to JsonPrimitive(50), "groupWeight" to JsonPrimitive(1))
        val prioRes = WorldInfoEngine(random = { 0.0 }).activate(
            listOf(low, high),
            listOf("go"),
            settings = WorldInfoSettings(prioritizeInclusion = true),
        )
        assertEquals(listOf("high"), prioRes.activated.map { it.uid })
    }

    @Test
    fun timedStateSupportsCooldownOneTurnNonExtendingStickyRollbackRecomputeDryRunAndSerialization() {
        val cooldownOne = entry("cd1", listOf("ping"), "cd1", "cooldown" to JsonPrimitive(1))
        val stickyAndCd = entry("sc", listOf("spark"), "sc", "sticky" to JsonPrimitive(2), "cooldown" to JsonPrimitive(2))
        val delayed = entry("del", listOf("go"), "del", "delay" to JsonPrimitive(3))
        val engine = WorldInfoEngine()

        // Cooldown = 1 blocks for 1 full turn, then restarts cleanly on re-activation!
        val c1 = engine.activate(listOf(cooldownOne), listOf("ping"), turn = 1)
        assertEquals(1, c1.activated.size)
        val c2 = engine.activate(listOf(cooldownOne), listOf("ping"), turn = 2, timedState = c1.timedState)
        assertTrue(c2.activated.isEmpty())
        val c3 = engine.activate(listOf(cooldownOne), listOf("ping"), turn = 3, timedState = c2.timedState)
        assertEquals(1, c3.activated.size)
        val c4 = engine.activate(listOf(cooldownOne), listOf("ping"), turn = 4, timedState = c3.timedState)
        assertTrue(c4.activated.isEmpty())

        // Sticky does NOT self-extend while active, and transitions into protected cooldown when expired.
        val s1 = engine.activate(listOf(stickyAndCd), listOf("spark"), turn = 1)
        val s2 = engine.activate(listOf(stickyAndCd), listOf("none"), turn = 2, timedState = s1.timedState)
        val s3 = engine.activate(listOf(stickyAndCd), listOf("none"), turn = 3, timedState = s2.timedState)
        assertEquals(1, s2.activated.size)
        assertEquals(1, s3.activated.size)
        assertEquals(3, s3.timedState.stickyUntil["parity:sc"])
        val s4 = engine.activate(listOf(stickyAndCd), listOf("spark"), turn = 4, timedState = s3.timedState)
        assertTrue(s4.activated.isEmpty())
        assertTrue(s4.timedState.cooldownRecords["parity:sc"]?.protected == true)
        // Regenerate at turn 4 keeps protected cooldown!
        val s4Regen = engine.activate(listOf(stickyAndCd), listOf("spark"), turn = 4, timedState = s4.timedState)
        assertTrue(s4Regen.activated.isEmpty())
        // Regenerate at turn 1 drops unprotected sticky!
        val s1Regen = engine.activate(listOf(stickyAndCd), listOf("none"), turn = 1, timedState = s1.timedState)
        assertTrue(s1Regen.activated.isEmpty())

        // Delete rollback back to turn 1 drops later protected cooldown.
        val rolledBack = s4.timedState.rollbackToTurn(1, inclusive = false)
        assertFalse("parity:sc" in rolledBack.cooldownRecords)

        // Dry run does not mutate timedState.
        val dry = engine.activate(
            listOf(cooldownOne),
            listOf("ping"),
            turn = 1,
            settings = WorldInfoSettings(isDryRun = true),
        )
        assertEquals(1, dry.activated.size)
        assertEquals(WorldInfoTimedState(), dry.timedState)

        // SillyTavern initial delay when chatMessageCount is provided.
        val dBlocked = engine.activate(WorldInfoActivationRequest(listOf(delayed), listOf("go"), turn = 2, chatMessageCount = 2))
        assertTrue(dBlocked.activated.isEmpty())
        val dReady = engine.activate(WorldInfoActivationRequest(listOf(delayed), listOf("go"), turn = 3, chatMessageCount = 3))
        assertEquals(1, dReady.activated.size)

        // Full replay via recomputeTimedState matches sequential runs.
        val replayed = engine.recomputeTimedState(
            entries = listOf(stickyAndCd),
            turns = listOf(
                1 to listOf("spark"),
                2 to listOf("none", "spark"),
                3 to listOf("none", "none", "spark"),
                4 to listOf("spark", "none", "none", "spark"),
            ),
        )
        assertTrue(replayed.cooldownRecords["parity:sc"]?.protected == true)
        assertEquals(5, replayed.cooldownUntil["parity:sc"])

        // JSON serialization round-trip (direct API + KSerializer).
        val jsonText = s4.timedState.toJsonString()
        assertEquals(s4.timedState, WorldInfoTimedState.fromJsonString(jsonText))
        val encoded = Json.encodeToString(WorldInfoTimedStateSerializer, s4.timedState)
        assertEquals(s4.timedState, Json.decodeFromString(WorldInfoTimedStateSerializer, encoded))
    }

    @Test
    fun tracesRecordReasonsKeysRecursionDepthAndBucketsEmitAscendingOrder() {
        val lowOrder = entry("low", listOf("hello"), "first-in-prompt", "order" to JsonPrimitive(10))
        val highOrder = entry("high", listOf("hello"), "second-in-prompt seed", "order" to JsonPrimitive(20))
        val recursive = entry("rec", listOf("seed"), "from-recursion", "order" to JsonPrimitive(30))
        val constant = entry("const", emptyList(), "always", "constant" to JsonPrimitive(true), "order" to JsonPrimitive(5))

        val result = WorldInfoEngine(tokenCounter = TokenCounter { it.length }).activate(
            WorldInfoActivationRequest(
                entries = listOf(lowOrder, highOrder, recursive, constant),
                chat = listOf("hello"),
                settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 4),
            ),
        )

        // Buckets emit ascending order (matching SillyTavern unshift & CCv3 spec).
        assertEquals(
            listOf("always", "first-in-prompt", "second-in-prompt seed", "from-recursion"),
            result.buckets.beforeChar,
        )

        val byUid = result.traces.associateBy { it.uid }
        assertEquals(WorldInfoActivationReason.CONSTANT, byUid.getValue("const").reason)
        assertEquals(WorldInfoActivationReason.KEYWORD, byUid.getValue("high").reason)
        assertEquals(listOf("hello"), byUid.getValue("high").matchedPrimaryKeys)
        assertEquals(0, byUid.getValue("high").recursionDepth)
        assertEquals(WorldInfoActivationReason.RECURSION, byUid.getValue("rec").reason)
        assertEquals(listOf("seed"), byUid.getValue("rec").matchedPrimaryKeys)
        assertEquals(1, byUid.getValue("rec").recursionDepth)
        assertEquals("from-recursion".length, byUid.getValue("rec").estimatedTokens)
        assertEquals(result.traces.sumOf { it.estimatedTokens }, result.totalTokens)
    }

    @Test
    fun parserRespectsUseRegexFalseAndExtensionJsonNullFallbackAndMacroTransformers() {
        val doc = RawJsonDocument.fromJsonString(
            """
            {
              "character_book": {
                "entries": [
                  {
                    "id": "lit-regex",
                    "keys": ["/c.t/i"],
                    "content": "literal slash key",
                    "enabled": true,
                    "use_regex": false,
                    "position": "after_char",
                    "extensions": {
                      "position": null,
                      "role": "Assistant",
                      "prioritize_inclusion": true
                    }
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        val parsed = WorldInfoParser.parse(doc, "card").single()
        assertFalse(parsed.useRegex)
        assertEquals(WorldInfoPosition.AFTER_CHAR, parsed.position)
        assertEquals("assistant", parsed.role)
        assertTrue(parsed.prioritizeInclusion)

        val engine = WorldInfoEngine()
        assertTrue(engine.activate(listOf(parsed), listOf("cat")).activated.isEmpty())
        assertEquals(1, engine.activate(listOf(parsed), listOf("say /c.t/i please")).activated.size)

        // Macro keyTransformer + contentTransformer feed recursion properly.
        val macroKeyEntry = entry("mk", listOf("{{hero}}"), "Summons {{ally}}")
        val allyEntry = entry("ally", listOf("Merlin"), "Wizard arrived")
        val transformed = engine.activate(
            WorldInfoActivationRequest(
                entries = listOf(macroKeyEntry, allyEntry),
                chat = listOf("Arthur enters"),
                settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 3),
                keyTransformer = { it.replace("{{hero}}", "Arthur") },
                contentTransformer = { it.replace("{{ally}}", "Merlin") },
            ),
        )
        assertEquals(setOf("mk", "ally"), transformed.activated.map { it.uid }.toSet())
        assertTrue(transformed.buckets.beforeChar.contains("Summons Merlin"))
    }
}
