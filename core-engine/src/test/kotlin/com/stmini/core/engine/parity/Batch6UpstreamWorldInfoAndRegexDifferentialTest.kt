package com.stmini.core.engine.parity

import com.stmini.core.engine.reasoning.ParsedReasoning
import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.reasoning.ReasoningTemplate
import com.stmini.core.engine.reasoning.ReasoningTemplateCatalog
import com.stmini.core.engine.regex.RegexApplyOptions
import com.stmini.core.engine.regex.RegexEngine
import com.stmini.core.engine.regex.RegexPlacement
import com.stmini.core.engine.regex.RegexScript
import com.stmini.core.engine.regex.RegexScriptParser
import com.stmini.core.engine.regex.RegexScriptScope
import com.stmini.core.engine.regex.RegexSubstitution
import com.stmini.core.engine.regex.ScopedRegexSwitches
import com.stmini.core.engine.regex.StreamRegexRule
import com.stmini.core.engine.regex.StreamRegexRuleManager
import com.stmini.core.engine.regex.StreamRegexSession
import com.stmini.core.engine.worldinfo.TokenCounter
import com.stmini.core.engine.worldinfo.WorldInfoActivationRequest
import com.stmini.core.engine.worldinfo.WorldInfoDecoratorParser
import com.stmini.core.engine.worldinfo.WorldInfoDepthBucket
import com.stmini.core.engine.worldinfo.WorldInfoEngine
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.engine.worldinfo.WorldInfoParser
import com.stmini.core.engine.worldinfo.WorldInfoPosition
import com.stmini.core.engine.worldinfo.WorldInfoSettings
import com.stmini.core.engine.worldinfo.WorldInfoTimedState
import com.stmini.core.model.DomainResult
import com.stmini.core.model.RawJsonDocument
import com.stmini.core.model.ReasoningTemplateConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Batch 6 P0-09: upstream World Info / Regex / Reasoning translations and Golden Fixture assertions.
 * Covers CCv3 @@ / @@@ decorators, minActivations, timedEffects rollback/recompute, useGroupScoring,
 * recursive scanning, token budget, key/content transformers, 3-layer scoped regex, StreamRegex and
 * multi-template ReasoningParser hidden-block extraction/stripping.
 */
class Batch6UpstreamWorldInfoAndRegexDifferentialTest {
    private val golden: JsonObject by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/golden/upstream_parity_golden.json")) {
            "Missing golden fixture /golden/upstream_parity_golden.json"
        }
        Json.parseToJsonElement(stream.bufferedReader(Charsets.UTF_8).use { it.readText() }).jsonObject
    }
    private val worldInfoGolden: JsonObject get() = golden.getValue("worldInfo").jsonObject

    private fun str(obj: JsonObject, key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun bool(obj: JsonObject, key: String): Boolean = obj[key]?.jsonPrimitive?.booleanOrNull ?: false
    private fun int(obj: JsonObject, key: String): Int? = (obj[key] as? JsonPrimitive)?.intOrNull
    private fun stringList(element: JsonElement?): List<String> = (element as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()

    private fun parseEntries(entries: JsonObject, source: String = "parity"): List<WorldInfoEntry> =
        WorldInfoParser.parse(RawJsonDocument.fromJsonObject(JsonObject(mapOf("entries" to entries))), source)

    private fun settingsFrom(obj: JsonObject?): WorldInfoSettings {
        if (obj == null) return WorldInfoSettings()
        return WorldInfoSettings(
            recursive = bool(obj, "recursive"),
            maxRecursionSteps = int(obj, "maxRecursionSteps") ?: 0,
            minActivations = int(obj, "minActivations") ?: 0,
            minActivationsDepthMax = int(obj, "minActivationsDepthMax") ?: 0,
            budget = int(obj, "budget") ?: Int.MAX_VALUE,
            budgetPercent = (obj["budgetPercent"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            maxContext = int(obj, "maxContext") ?: 0,
            budgetCap = int(obj, "budgetCap") ?: 0,
            caseSensitive = bool(obj, "caseSensitive"),
            matchWholeWords = bool(obj, "matchWholeWords"),
            useGroupScoring = bool(obj, "useGroupScoring"),
            trigger = str(obj, "trigger"),
            prioritizeInclusion = bool(obj, "prioritizeInclusion"),
            isDryRun = bool(obj, "isDryRun"),
        )
    }

    private fun transformer(spec: JsonObject?): ((String) -> String)? {
        if (spec == null) return null
        val from = str(spec, "from").orEmpty()
        val to = str(spec, "to").orEmpty()
        return { value: String -> value.replace(from, to) }
    }

    @Test
    fun `upstream ccv3 decorator golden vectors parse and strip exactly`() {
        val vectors = worldInfoGolden.getValue("decoratorVectors").jsonArray
        assertTrue(vectors.size >= 4)
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val parsed = WorldInfoDecoratorParser.parse(str(vector, "input").orEmpty())
            val dec = parsed.decorators
            val expected = vector.getValue("expected").jsonObject
            for ((key, value) in expected) {
                when (key) {
                    "activate" -> assertEquals(value.jsonPrimitive.booleanOrNull, dec.activate, name + ".activate")
                    "dontActivate" -> assertEquals(value.jsonPrimitive.booleanOrNull, dec.dontActivate, name + ".dontActivate")
                    "keepActivateAfterMatch" -> assertEquals(value.jsonPrimitive.booleanOrNull, dec.keepActivateAfterMatch, name + ".keepActivateAfterMatch")
                    "dontActivateAfterMatch" -> assertEquals(value.jsonPrimitive.booleanOrNull, dec.dontActivateAfterMatch, name + ".dontActivateAfterMatch")
                    "ignoreOnMaxContext" -> assertEquals(value.jsonPrimitive.booleanOrNull, dec.ignoreOnMaxContext, name + ".ignoreOnMaxContext")
                    "activateOnlyAfter" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.activateOnlyAfter, name + ".activateOnlyAfter")
                    "activateOnlyEvery" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.activateOnlyEvery, name + ".activateOnlyEvery")
                    "isGreeting" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.isGreeting, name + ".isGreeting")
                    "scanDepth" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.scanDepth, name + ".scanDepth")
                    "reverseDepth" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.reverseDepth, name + ".reverseDepth")
                    "instructDepth" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.instructDepth, name + ".instructDepth")
                    "depth" -> assertEquals((value as? JsonPrimitive)?.intOrNull, dec.depth, name + ".depth")
                    "role" -> assertEquals(str(expected, "role"), dec.role, name + ".role")
                    "position" -> assertEquals(str(expected, "position"), dec.position?.name, name + ".position")
                    "positionName" -> assertEquals(str(expected, "positionName"), dec.positionName, name + ".positionName")
                    "unknownDecorators" -> assertEquals(stringList(value), dec.unknownDecorators, name + ".unknownDecorators")
                    "appliedDecorators" -> assertEquals(stringList(value), dec.appliedDecorators, name + ".appliedDecorators")
                    "additionalKeys" -> assertEquals(value.jsonArray.map { stringList(it) }, dec.additionalKeys, name + ".additionalKeys")
                    "excludeKeys" -> assertEquals(stringList(value), dec.excludeKeys, name + ".excludeKeys")
                    "excludeKeysAll" -> assertEquals(stringList(value), dec.excludeKeysAll, name + ".excludeKeysAll")
                    else -> error("Unhandled decorator expectation key " + key)
                }
            }
            if (vector.containsKey("expectedContent")) {
                assertEquals(str(vector, "expectedContent"), parsed.content, name + ".content")
            }
        }
    }

    @Test
    fun `upstream world info activation golden vectors including minActivations budget group scoring recursion and transformers`() {
        val vectors = worldInfoGolden.getValue("activationVectors").jsonArray
        assertTrue(vectors.size >= 10)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val entries = parseEntries(vector.getValue("entries").jsonObject)
            val tokenCounter = if (str(vector, "tokenCounter") == "length") TokenCounter { it.length } else TokenCounter { it.trim().split(' ').count { token -> token.isNotEmpty() } }
            val engine = WorldInfoEngine(tokenCounter = tokenCounter)
            val keyTransformer = transformer(vector["keyTransformer"] as? JsonObject)
            val contentTransformer = transformer(vector["contentTransformer"] as? JsonObject)
            val request = WorldInfoActivationRequest(
                entries = entries,
                chat = stringList(vector["chat"]),
                turn = int(vector, "turn") ?: 0,
                settings = settingsFrom(vector["settings"] as? JsonObject),
                scanDepth = int(vector, "scanDepth") ?: 2,
                personaDescription = str(vector, "personaDescription").orEmpty(),
                characterDescription = str(vector, "characterDescription").orEmpty(),
                characterPersonality = str(vector, "characterPersonality").orEmpty(),
                scenario = str(vector, "scenario").orEmpty(),
                creatorNotes = str(vector, "creatorNotes").orEmpty(),
                characterDepthPrompt = str(vector, "characterDepthPrompt").orEmpty(),
                authorsNote = str(vector, "authorsNote").orEmpty(),
                assistantMessageCount = int(vector, "assistantMessageCount"),
                activeGreetingIndex = int(vector, "activeGreetingIndex"),
                chatMessageCount = int(vector, "chatMessageCount"),
                atMaxContext = bool(vector, "atMaxContext"),
                keyTransformer = keyTransformer,
                contentTransformer = contentTransformer,
            )
            val result = engine.activate(request)
            val expectedActivated = stringList(vector["expectedActivated"]).toSet()
            val actualActivated = result.activated.map { it.uid }.toSet()
            if (actualActivated != expectedActivated) {
                failures += name + ": activated expected=" + expectedActivated + " actual=" + actualActivated
            }
            (vector["expectedReason"] as? JsonObject)?.forEach { (uid, reason) ->
                val trace = result.traces.firstOrNull { it.uid == uid }
                if (trace?.reason?.name != reason.jsonPrimitive.content) {
                    failures += name + ": reason for " + uid + " expected=" + reason.jsonPrimitive.content + " actual=" + trace?.reason
                }
            }
            (vector["expectedAdditionalKeys"] as? JsonObject)?.forEach { (uid, keys) ->
                val trace = result.traces.firstOrNull { it.uid == uid }
                if (trace?.matchedAdditionalKeys != stringList(keys)) {
                    failures += name + ": additionalKeys for " + uid + " expected=" + stringList(keys) + " actual=" + trace?.matchedAdditionalKeys
                }
            }
            vector["expectedAfterChar"]?.let { expected ->
                if (result.buckets.afterChar != stringList(expected)) failures += name + ": afterChar mismatch " + result.buckets.afterChar
            }
            vector["expectedBeforeCharContains"]?.let { expected ->
                for (item in stringList(expected)) if (item !in result.buckets.beforeChar) failures += name + ": beforeChar missing " + item + " in " + result.buckets.beforeChar
            }
            (vector["expectedAtDepth"] as? JsonArray)?.forEach { rawBucket ->
                val bucket = rawBucket.jsonObject
                val expectedBucket = WorldInfoDepthBucket(int(bucket, "depth") ?: 0, str(bucket, "role").orEmpty(), stringList(bucket["contents"]))
                if (expectedBucket !in result.buckets.atDepth) failures += name + ": atDepth missing " + expectedBucket + " in " + result.buckets.atDepth
            }
            int(vector, "expectedRecursionPassesAtLeast")?.let { minimum ->
                if (result.recursionPasses < minimum) failures += name + ": recursionPasses " + result.recursionPasses + " < " + minimum
            }
        }
        assertTrue(failures.isEmpty(), "WorldInfo activation differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream timed effects sticky cooldown delay rollback and dry run golden sequences`() {
        val vectors = worldInfoGolden.getValue("timedVectors").jsonArray
        assertTrue(vectors.size >= 5)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val entries = parseEntries(vector.getValue("entries").jsonObject, "parity")
            val settings = settingsFrom(vector["settings"] as? JsonObject)
            val engine = WorldInfoEngine()
            var timedState = WorldInfoTimedState()
            for (rawStep in vector.getValue("steps").jsonArray) {
                val step = rawStep.jsonObject
                val result = engine.activate(
                    WorldInfoActivationRequest(
                        entries = entries,
                        chat = stringList(step["chat"]),
                        turn = int(step, "turn") ?: 0,
                        settings = settings,
                        timedState = timedState,
                        chatMessageCount = int(step, "chatMessageCount"),
                    ),
                )
                val expected = stringList(step["expectedActivated"]).toSet()
                val actual = result.activated.map { it.uid }.toSet()
                if (actual != expected) failures += name + "/turn=" + int(step, "turn") + ": activated expected=" + expected + " actual=" + actual
                (step["expectedStickyUntil"] as? JsonObject)?.forEach { (key, value) ->
                    if (result.timedState.stickyUntil[key] != (value as? JsonPrimitive)?.intOrNull) failures += name + ": stickyUntil " + key + " expected=" + value + " actual=" + result.timedState.stickyUntil[key]
                }
                (step["expectedCooldownProtected"] as? JsonObject)?.forEach { (key, value) ->
                    if (result.timedState.cooldownRecords[key]?.protected != value.jsonPrimitive.booleanOrNull) failures += name + ": cooldownProtected " + key
                }
                (step["expectedReason"] as? JsonObject)?.forEach { (uid, reason) ->
                    val trace = result.traces.firstOrNull { it.uid == uid }
                    if (trace?.reason?.name != reason.jsonPrimitive.content) failures += name + ": reason " + uid + " expected=" + reason.jsonPrimitive.content
                }
                if (bool(step, "expectedEmptyTimedState") && result.timedState != WorldInfoTimedState()) failures += name + ": dry run mutated timedState " + result.timedState
                timedState = result.timedState
            }
            (vector["rollback"] as? JsonObject)?.let { rollback ->
                val targetTurn = int(rollback, "targetTurn") ?: 0
                val inclusive = bool(rollback, "inclusive")
                val rolled = timedState.rollbackToTurn(targetTurn, inclusive)
                for (key in stringList(rollback["expectCooldownAbsent"])) {
                    if (key in rolled.cooldownRecords) failures += name + ": rollback kept cooldown " + key
                }
            }
        }
        assertTrue(failures.isEmpty(), "WorldInfo timed effects differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream world info recursion exclude prevent delay and parser use_regex semantics`() {
        val entries = parseEntries(
            JsonObject(
                mapOf(
                    "a" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("start"))), "content" to JsonPrimitive("seed"))),
                    "b" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("seed"))), "content" to JsonPrimitive("normal"))),
                    "c" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("seed"))), "content" to JsonPrimitive("excluded"), "excludeRecursion" to JsonPrimitive(true))),
                    "d" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("seed"))), "content" to JsonPrimitive("delayed"), "delayUntilRecursion" to JsonPrimitive(2))),
                ),
            ),
        )
        val result = WorldInfoEngine().activate(entries, listOf("start"), settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 5))
        assertEquals(setOf("a", "b", "d"), result.activated.map { it.uid }.toSet())

        val prevented = parseEntries(
            JsonObject(
                mapOf(
                    "p" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("start"))), "content" to JsonPrimitive("secret seed"), "preventRecursion" to JsonPrimitive(true))),
                    "q" to JsonObject(mapOf("key" to JsonArray(listOf(JsonPrimitive("secret"))), "content" to JsonPrimitive("dependent"))),
                ),
            ),
        )
        val preventedResult = WorldInfoEngine().activate(prevented, listOf("start"), settings = WorldInfoSettings(recursive = true, maxRecursionSteps = 5)).activated.map { it.uid }
        assertTrue("p" in preventedResult)
        assertFalse("q" in preventedResult)

        val ccv3 = RawJsonDocument.fromJsonString(
            """{"spec":"lorebook_v3","data":{"name":"CCv3 Standalone","entries":[{"id":"dec-1","keys":["hero"],"content":"@@depth 2\n@@role assistant\n\nRemember the oath.","enabled":true,"insertion_order":50,"use_regex":true},{"id":"lit","keys":["/c.t/i"],"content":"literal","enabled":true,"use_regex":false}]}}""",
        )
        val parsed = WorldInfoParser.parse(ccv3, "ccv3-book")
        assertEquals(2, parsed.size)
        val dec = parsed.first { it.uid == "dec-1" }
        assertEquals("Remember the oath.", dec.content)
        assertEquals(2, dec.decorators.depth)
        assertEquals("assistant", dec.decorators.role)
        assertEquals("@@depth 2\n@@role assistant\n\nRemember the oath.", (dec.raw["content"] as JsonPrimitive).content)
        val literal = parsed.first { it.uid == "lit" }
        assertFalse(literal.useRegex)
        assertTrue(WorldInfoEngine().activate(listOf(literal), listOf("cat")).activated.isEmpty())
        assertEquals(1, WorldInfoEngine().activate(listOf(literal), listOf("say /c.t/i please")).activated.size)

        val selective = parseEntries(
            JsonObject(
                mapOf(
                    "e" to JsonObject(
                        mapOf(
                            "key" to JsonArray(listOf(JsonPrimitive("primary"))),
                            "keysecondary" to JsonArray(listOf(JsonPrimitive("yes"), JsonPrimitive("no"))),
                            "selective" to JsonPrimitive(true),
                            "selectiveLogic" to JsonPrimitive(0),
                            "content" to JsonPrimitive("hit"),
                        ),
                    ),
                ),
            ),
        ).single()
        assertTrue(WorldInfoEngine().activate(listOf(selective), listOf("primary yes")).activated.isNotEmpty())
        assertTrue(WorldInfoEngine().activate(listOf(selective), listOf("primary")).activated.isEmpty())
        val all = selective.copy(selectiveLogic = 3)
        assertTrue(WorldInfoEngine().activate(listOf(all), listOf("primary yes no")).activated.isNotEmpty())
        assertTrue(WorldInfoEngine().activate(listOf(all), listOf("primary yes")).activated.isEmpty())
    }

    @Test
    fun `upstream regex quadrant depth trim and macro substitution golden vectors`() {
        val vectors = golden.getValue("regex").jsonArray
        assertTrue(vectors.size >= 25)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val scripts = RegexScriptParser.parseArray(vector.getValue("scripts"))
            val mode = str(vector, "mode") ?: "plain"
            val options = RegexApplyOptions(
                placement = RegexPlacement.AI_OUTPUT,
                isMarkdown = mode == "markdown",
                isPrompt = mode == "prompt",
                isEdit = bool(vector, "isEdit"),
                depth = int(vector, "depth"),
            )
            val macros = (vector["macros"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val actual = RegexEngine.apply(scripts, str(vector, "input").orEmpty(), options) { value ->
                macros.entries.fold(value) { acc, entry -> acc.replace(entry.key, entry.value) }
            }
            val expected = str(vector, "expected").orEmpty()
            if (actual != expected) failures += name + ": expected=" + JsonPrimitive(expected) + " actual=" + JsonPrimitive(actual)
        }
        assertTrue(failures.isEmpty(), "Regex golden differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream three layer regex scope order switches and streaming engine incremental semantics`() {
        val global = listOf(RegexScript(scriptName = "global", findRegex = "/a/g", replaceString = "b", placement = setOf(2), scope = RegexScriptScope.GLOBAL))
        val preset = listOf(RegexScript(scriptName = "preset", findRegex = "/b/g", replaceString = "c", placement = setOf(2), scope = RegexScriptScope.PRESET))
        val character = listOf(RegexScript(scriptName = "character", findRegex = "/c/g", replaceString = "d", placement = setOf(2), scope = RegexScriptScope.SCOPED_CHARACTER))
        val options = RegexApplyOptions(RegexPlacement.AI_OUTPUT)
        // Upstream SCRIPT_TYPES order is GLOBAL(0), PRESET(2), SCOPED(1).
        assertEquals(listOf("global", "preset", "character"), RegexEngine.collectScopedScripts(global, preset, character).map { it.scriptName })
        assertEquals("d", RegexEngine.applyScoped(global, preset, character, "a", options))
        assertEquals("b", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(enablePreset = false)))
        assertEquals("c", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(enableCharacter = false)))
        assertEquals("d", RegexEngine.applyScoped(global, preset, character, "b", options, ScopedRegexSwitches(enableGlobal = false)))
        assertEquals("a", RegexEngine.applyScoped(global, preset, character, "a", options, ScopedRegexSwitches(false, false, false)))

        val presetDoc = RawJsonDocument.fromJsonString(
            """{"extensions":{"regex_scripts":[{"scriptName":"preset-rule","findRegex":"/foo/g","replaceString":"bar","placement":[2],"markdownOnly":true,"runOnEdit":true,"minDepth":1,"maxDepth":5}]}}""",
        )
        val parsedPreset = RegexScriptParser.parsePreset(presetDoc).single()
        assertEquals(RegexScriptScope.PRESET, parsedPreset.scope)
        assertEquals(setOf(2), parsedPreset.placement)
        assertTrue(parsedPreset.markdownOnly)
        assertEquals(1, parsedPreset.minDepth)
        assertEquals(5, parsedPreset.maxDepth)

        val cardDoc = RawJsonDocument.fromJsonString("""{"data":{"extensions":{"regex_scripts":[{"findRegex":"/c/g","replaceString":"d","placement":2}]}}}""")
        assertEquals(RegexScriptScope.SCOPED_CHARACTER, RegexScriptParser.parseCard(cardDoc).single().scope)
        val globalDoc = RawJsonDocument.fromJsonString("""{"regex":[{"findRegex":"/e/","replaceString":"f","placement":[1],"disabled":true}]}""")
        val parsedGlobal = RegexScriptParser.parseGlobal(globalDoc).single()
        assertTrue(parsedGlobal.disabled)
        assertEquals(RegexScriptScope.GLOBAL, parsedGlobal.scope)
        val cardField = RawJsonDocument.fromJsonString("""{"data":{"extensions":{"regex_scripts":[{"findRegex":"/x/i","replaceString":"y","placement":[5],"substituteRegex":2,"minDepth":-1,"maxDepth":4}]}}}""")
        val cardScript = RegexScriptParser.parseCard(cardField).single()
        assertEquals(5, cardScript.placement.single())
        assertEquals(RegexSubstitution.ESCAPED.value, cardScript.substituteRegex)
        assertEquals(-1, cardScript.minDepth)
        assertEquals(4, cardScript.maxDepth)

        // Streaming display replacement protects incomplete tags and triggers automation once per message.
        val displayRule = StreamRegexRule(id = "bold", name = "bold", pattern = "/<b>/g", replacement = "**", applyDisplayReplacement = true)
        val session = StreamRegexSession(listOf(displayRule))
        assertEquals("<", session.accept("<").displayText)
        assertEquals("<b", session.accept("b").displayText)
        assertEquals("**", session.accept(">").displayText)
        assertEquals("**hi", session.accept("hi").displayText)
        assertTrue(session.triggers.isEmpty())

        val triggerRule = StreamRegexRule(id = "cat", name = "Cat Radar", pattern = "/(?<word>CAT)/g", automationId = "CAT_QR", triggerOncePerMessage = true)
        val triggerSession = StreamRegexSession(listOf(triggerRule))
        assertTrue(triggerSession.accept("my ").triggers.isEmpty())
        val triggered = triggerSession.accept("CAT is here")
        assertEquals(1, triggered.triggers.size)
        assertEquals("CAT", triggered.triggers.single().matchedText)
        assertEquals(listOf("CAT"), triggered.triggers.single().captures)
        assertTrue(triggerSession.accept(" CAT again").triggers.isEmpty())

        var managed = (StreamRegexRuleManager.add(emptyList(), regex = "/foo/g", automationId = "FOO", id = "r1", name = "foo") as DomainResult.Ok).value
        assertTrue(StreamRegexRuleManager.add(managed, regex = "/bar/", automationId = "BAR", id = "r1") is DomainResult.Err)
        assertTrue(StreamRegexRuleManager.add(managed, regex = "/[unclosed", automationId = "BAD", id = "r2") is DomainResult.Err)
        managed = (StreamRegexRuleManager.update(managed, id = "r1", regex = "/xyz/g", automationId = "XYZ", applyDisplayReplacement = true, minMatchLength = 2) as DomainResult.Ok).value
        assertEquals("/xyz/g", managed.single().pattern)
    }

    @Test
    fun `upstream multi template reasoning parser golden vectors extract stream strip and format`() {
        val vectors = golden.getValue("reasoning").jsonArray
        assertTrue(vectors.size >= 14)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val template = (vector["template"] as? JsonObject)?.let { spec ->
                ReasoningTemplate(str(spec, "prefix").orEmpty(), str(spec, "suffix").orEmpty(), str(spec, "separator").orEmpty())
            } ?: ReasoningTemplate()
            val customTemplates = (vector["customTemplates"] as? JsonArray)?.map { element ->
                val spec = element.jsonObject
                ReasoningTemplateConfig(str(spec, "name").orEmpty(), str(spec, "prefix").orEmpty(), str(spec, "suffix").orEmpty(), str(spec, "separator").orEmpty())
            }.orEmpty()
            val text = str(vector, "text").orEmpty()
            val strict = if (vector.containsKey("strict")) bool(vector, "strict") else true
            when (val operation = str(vector, "operation")) {
                "parse" -> {
                    val parsed: ParsedReasoning = ReasoningParser.parse(text, template, strict)
                    val expectedReasoning = str(vector, "expectedReasoning").orEmpty()
                    val expectedContent = str(vector, "expectedContent").orEmpty()
                    val expectedMatched = bool(vector, "expectedMatched")
                    if (parsed.reasoning != expectedReasoning || parsed.content != expectedContent || parsed.matched != expectedMatched) {
                        failures += name + ": parse expected=(" + expectedMatched + "," + expectedReasoning + "," + expectedContent + ") actual=(" + parsed.matched + "," + parsed.reasoning + "," + parsed.content + ")"
                    }
                }
                "parseAuto" -> {
                    val parsed = ReasoningParser.parseAuto(text, template, customTemplates, bool(vector, "autoParse"), strict)
                    val expectedReasoning = str(vector, "expectedReasoning").orEmpty()
                    val expectedContent = str(vector, "expectedContent").orEmpty()
                    val expectedMatched = bool(vector, "expectedMatched")
                    if (parsed.reasoning != expectedReasoning || parsed.content != expectedContent || parsed.matched != expectedMatched) {
                        failures += name + ": parseAuto expected=(" + expectedMatched + "," + expectedReasoning + "," + expectedContent + ") actual=(" + parsed.matched + "," + parsed.reasoning + "," + parsed.content + ")"
                    }
                }
                "parseStreaming" -> {
                    val parsed = ReasoningParser.parseStreaming(text, template, strict)
                    val expectedReasoning = str(vector, "expectedReasoning").orEmpty()
                    val expectedContent = str(vector, "expectedContent").orEmpty()
                    val expectedMatched = bool(vector, "expectedMatched")
                    val expectedOpen = bool(vector, "expectedOpen")
                    if (parsed.reasoning != expectedReasoning || parsed.content != expectedContent || parsed.matched != expectedMatched || parsed.isOpen != expectedOpen) {
                        failures += name + ": parseStreaming expected=(" + expectedMatched + "," + expectedOpen + "," + expectedReasoning + "," + expectedContent + ") actual=(" + parsed.matched + "," + parsed.isOpen + "," + parsed.reasoning + "," + parsed.content + ")"
                    }
                }
                "stripForPrompt" -> {
                    val actual = ReasoningParser.stripForPrompt(text, template, bool(vector, "addToPrompts"))
                    if (actual != str(vector, "expectedContent")) failures += name + ": stripForPrompt expected=" + str(vector, "expectedContent") + " actual=" + actual
                }
                "stripForPromptAuto" -> {
                    val actual = ReasoningParser.stripForPromptAuto(text, template, customTemplates, bool(vector, "autoParse"), bool(vector, "stripReasoning"), bool(vector, "addToPrompts"))
                    if (actual != str(vector, "expectedContent")) failures += name + ": stripForPromptAuto expected=" + str(vector, "expectedContent") + " actual=" + actual
                }
                "format" -> {
                    val actual = ReasoningParser.format(str(vector, "reasoning").orEmpty(), str(vector, "content").orEmpty(), template)
                    if (actual != str(vector, "expected")) failures += name + ": format expected=" + str(vector, "expected") + " actual=" + actual
                }
                else -> error("Unhandled reasoning operation " + operation)
            }
        }
        assertTrue(failures.isEmpty(), "Reasoning golden differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `reasoning catalog streaming auto fallback and whitespace only hidden blocks`() {
        val deepseek = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.DEEPSEEK_R1)
        val claude = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.CLAUDE)
        val gemini = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.GEMINI_THOUGHT)
        val bracketed = ReasoningTemplateCatalog.resolveByName(ReasoningTemplateCatalog.BRACKETED)
        assertTrue(deepseek.prefix.isNotEmpty() && deepseek.suffix.isNotEmpty())
        assertEquals("<thinking>", claude.prefix)
        assertEquals("<thought>", gemini.prefix)
        assertEquals("[think]", bracketed.prefix)
        assertTrue(ReasoningTemplateCatalog.templateNames().containsAll(listOf("DeepSeek R1", "Claude", "Gemini / Thought", "Bracketed", "Custom")))

        val streaming = ReasoningParser.parseStreamingAuto(claude.prefix + "mid" + claude.suffix + "final", deepseek, autoParse = true)
        assertTrue(streaming.matched)
        assertEquals("mid", streaming.reasoning)
        assertEquals("final", streaming.content)
        assertFalse(streaming.isOpen)

        val open = ReasoningParser.parseStreamingAuto(gemini.prefix + "partial", deepseek, autoParse = true)
        assertTrue(open.matched && open.isOpen)
        assertEquals("partial", open.reasoning)
        assertEquals("", open.content)

        val whitespace = ReasoningParser.parse("<thinking>    </thinking>visible", claude)
        assertTrue(whitespace.matched)
        assertEquals("", whitespace.reasoning)
        assertEquals("visible", whitespace.content)
        assertNull(ReasoningParser.parse("<thinking>unterminated", claude).reasoning.takeIf { it.isNotEmpty() })
    }
}
