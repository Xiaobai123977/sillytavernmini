package com.stmini.core.engine.parity

import com.stmini.core.engine.ejs.EjsCharacterInfo
import com.stmini.core.engine.ejs.EjsChatMessage
import com.stmini.core.engine.ejs.EjsEvaluationContext
import com.stmini.core.engine.ejs.EjsFeatures
import com.stmini.core.engine.ejs.EjsHostDataProvider
import com.stmini.core.engine.ejs.InMemoryEjsWorldInfoProvider
import com.stmini.core.engine.ejs.EjsJsonPatch
import com.stmini.core.engine.ejs.EjsMacroExpander
import com.stmini.core.engine.ejs.EjsPresetPrompt
import com.stmini.core.engine.ejs.EjsQuickReplyItem
import com.stmini.core.engine.ejs.EjsQuickReplySet
import com.stmini.core.engine.ejs.EjsTemplateEngine
import com.stmini.core.engine.ejs.EjsValue
import com.stmini.core.engine.ejs.EjsValues
import com.stmini.core.engine.ejs.EjsVariableStore
import com.stmini.core.engine.ejs.SimpleEjsHostDataProvider
import com.stmini.core.engine.group.GroupActivationStrategy
import com.stmini.core.engine.group.GroupChatActivator
import com.stmini.core.engine.group.GroupMember
import com.stmini.core.engine.group.GroupMessage
import com.stmini.core.engine.group.GroupSettings
import com.stmini.core.engine.stscript.StscriptExecutor
import com.stmini.core.engine.stscript.StscriptPromptInjection
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.engine.worldinfo.WorldInfoEntry
import com.stmini.core.model.DomainResult
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Batch 6 P0-09: upstream STscript pure-logic, Group Chat activation strategies,
 * and ST-Prompt-Template EJS golden vectors.
 */
class Batch6UpstreamStscriptGroupEjsDifferentialTest {
    private val golden: JsonObject by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/golden/upstream_parity_golden.json"))
        Json.parseToJsonElement(stream.bufferedReader(Charsets.UTF_8).use { it.readText() }).jsonObject
    }

    private fun str(obj: JsonObject, key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun bool(obj: JsonObject, key: String): Boolean = obj[key]?.jsonPrimitive?.booleanOrNull ?: false
    private fun int(obj: JsonObject, key: String): Int? = (obj[key] as? JsonPrimitive)?.intOrNull

    @Test
    fun `upstream stscript golden vectors execute with deterministic output`() = runBlocking {
        withTimeout(20_000) {
            val vectors = golden.getValue("stscript").jsonArray
            assertTrue(vectors.size >= 35)
            val failures = mutableListOf<String>()
            for (raw in vectors) {
                val vector = raw.jsonObject
                val name = str(vector, "name").orEmpty()
                val script = str(vector, "script").orEmpty()
                val expected = str(vector, "expected").orEmpty()
                val result = StscriptExecutor().execute(script)
                val actual = when (result) {
                    is DomainResult.Ok -> result.value.output.orEmpty()
                    is DomainResult.Err -> "<ERR:" + result.error.code + ":" + result.error.message + ">"
                }
                if (actual != expected) failures += name + ": script=" + JsonPrimitive(script) + " expected=" + JsonPrimitive(expected) + " actual=" + JsonPrimitive(actual)
            }
            assertTrue(failures.isEmpty(), "STscript golden differential failures:\n" + failures.joinToString("\n"))
        }
    }

    @Test
    fun `upstream stscript control flow closures while and variable scope semantics`() = runBlocking {
        withTimeout(10_000) {
            val executor = StscriptExecutor()
            suspend fun out(script: String): String = (executor.execute(script) as DomainResult.Ok).value.output.orEmpty()
            assertEquals("outer", out("/let x outer | /times 1 {: /let x inner | /var x :} | /var x"))
            assertEquals("second", out("/let repeated first | /let repeated second | /var repeated"))
            assertEquals("yes", out("/if true {: /pass yes :}"))
            assertEquals("no", out("/if false {: /pass yes :} {: /pass no :}"))
            assertEquals("done", out("/times 5 {: /break done :}"))
            assertEquals("returned", out("/times 2 {: /return returned :} | /pass after"))
            assertEquals("done", out("/while true {: /break done :}"))
            // Nested closures and named closure arguments translate upstream /if named syntax.
            val parsed = StscriptExecutor().execute("/if true then={: /pass yes :}")
            assertEquals("yes", (parsed as DomainResult.Ok).value.output)
            // Step limit remains bounded for infinite while.
            val bounded = StscriptExecutor(maxSteps = 16).execute("/while true {: /pass loop :}")
            assertTrue(bounded is DomainResult.Err)
            assertEquals("stscript_step_limit", (bounded as DomainResult.Err).error.code)
            // /ejs failure is explicit
            val ejsFailure = executor.execute("/ejs <% throw new Error('boom') %>")
            assertTrue(ejsFailure is DomainResult.Err)
            assertEquals("ejs_eval_failed", (ejsFailure as DomainResult.Err).error.code)
        }
    }

    @Test
    fun `upstream inject store enforces roles positions ephemeral cleanup and flush`() = runBlocking {
        withTimeout(10_000) {
            val store = StscriptPromptInjectionStore(maxPerChat = 2, maxContentChars = 16)
            val first = store.put("chat-a", StscriptPromptInjection("one", "first", com.stmini.core.engine.stscript.StscriptInjectionPosition.IN_CHAT, depth = 2, role = "assistant", scan = true, ephemeral = true))
            val second = store.put("chat-a", StscriptPromptInjection("two", "second", role = "user"))
            assertNotNull(first)
            assertNotNull(second)
            assertEquals(listOf("one", "two"), store.list("chat-a").map { it.id })
            assertEquals("assistant", store.get("chat-a", "one")?.role)
            assertTrue(store.get("chat-a", "one")?.scan == true)
            assertNull(store.put("chat-a", StscriptPromptInjection("three", "third")))
            assertEquals(listOf("one"), store.list("chat-a").map { it.id }.filter { it == "one" })
            assertEquals(listOf("one"), store.removeEphemeral("chat-a").map { it.id })
            assertEquals(1, store.flush("chat-a", "two"))
            assertTrue(store.list("chat-a").isEmpty())
            store.put("chat-b", StscriptPromptInjection("a", "v"))
            store.put("chat-b", StscriptPromptInjection("b", "v"))
            assertEquals(2, store.flush("chat-b"))
            assertTrue(store.list("chat-b").isEmpty())
            assertEquals("user", StscriptPromptInjection.normalizeRole(" USER "))
            assertEquals("system", StscriptPromptInjection.normalizeRole("weird"))
        }
    }

    @Test
    fun `upstream group chat golden activation vectors`() {
        val vectors = golden.getValue("groupChat").jsonArray
        assertTrue(vectors.size >= 8)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val strategy = when (str(vector, "strategy")) {
                "LIST" -> GroupActivationStrategy.LIST
                "MANUAL" -> GroupActivationStrategy.MANUAL
                "POOLED" -> GroupActivationStrategy.POOLED
                else -> GroupActivationStrategy.NATURAL
            }
            val members = vector.getValue("members").jsonArray.map { element ->
                val member = element.jsonObject
                GroupMember(
                    id = str(member, "id").orEmpty(),
                    name = str(member, "name").orEmpty(),
                    talkativeness = (member["talkativeness"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
                    enabled = if (member.containsKey("enabled")) bool(member, "enabled") else true,
                )
            }
            val messages = (vector["messages"] as? JsonArray)?.map { element ->
                val message = element.jsonObject
                GroupMessage(
                    memberId = str(message, "memberId"),
                    text = str(message, "text").orEmpty(),
                    isUser = bool(message, "isUser"),
                    isSystem = bool(message, "isSystem"),
                    isNarrator = bool(message, "isNarrator"),
                )
            }.orEmpty()
            val settings = GroupSettings(
                activationStrategy = strategy,
                disabledMemberIds = (vector["disabledMemberIds"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty().toSet(),
                allowSelfResponses = bool(vector, "allowSelfResponses"),
                autoMode = bool(vector, "autoMode"),
                defaultTalkativeness = (vector["defaultTalkativeness"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.5,
            )
            val selected = GroupChatActivator(Random(1)).select(members, messages, input = str(vector, "input").orEmpty(), settings = settings)
            val expected = (vector.getValue("expected") as JsonArray).map { it.jsonPrimitive.content }
            val matches = if (strategy == GroupActivationStrategy.NATURAL) selected.toSet() == expected.toSet() else selected == expected
            if (!matches) failures += name + ": expected=" + expected + " actual=" + selected
        }
        assertTrue(failures.isEmpty(), "Group chat golden differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream group chat pooled depletion reset disabled members and manual strategy`() {
        val members = listOf(GroupMember("a", "Alice", 0.0), GroupMember("b", "Bob", 0.0), GroupMember("c", "Cara", 0.0))
        val activator = GroupChatActivator(Random(4))
        val settings = GroupSettings(activationStrategy = GroupActivationStrategy.POOLED, disabledMemberIds = setOf("c"))
        val first = activator.select(members, emptyList(), settings = settings).single()
        val second = activator.select(members, emptyList(), settings = settings).single()
        assertTrue(first != second, "pooled activation depletes distinct members")
        assertTrue(activator.select(members, emptyList(), settings = settings).single() in setOf("a", "b"))
        assertTrue(activator.select(members, emptyList(), settings = settings).single() in setOf("a", "b"))
        assertEquals(listOf("a", "b"), GroupChatActivator().select(members, emptyList(), settings = GroupSettings(activationStrategy = GroupActivationStrategy.LIST, disabledMemberIds = setOf("c"))))
        assertTrue(GroupChatActivator().select(members, emptyList(), settings = GroupSettings(activationStrategy = GroupActivationStrategy.MANUAL)).isEmpty())
        assertEquals(1, GroupChatActivator(Random(2)).select(members, emptyList(), settings = GroupSettings(activationStrategy = GroupActivationStrategy.MANUAL, autoMode = true)).size)
        assertTrue(GroupChatActivator().select(emptyList(), emptyList()).isEmpty())
        // Natural previous-speaker exclusion and self-response flag.
        val history = listOf(GroupMessage("a", "hello"))
        val excluded = GroupChatActivator(Random(3)).select(
            listOf(GroupMember("a", "Alice", 0.0), GroupMember("b", "Bob", 1.0)),
            history,
            settings = GroupSettings(defaultTalkativeness = 0.0),
        )
        assertEquals(listOf("b"), excluded)
        val allowed = GroupChatActivator(Random(3)).select(
            listOf(GroupMember("a", "Alice", 0.0), GroupMember("b", "Bob", 1.0)),
            history,
            input = "Alice",
            settings = GroupSettings(defaultTalkativeness = 0.0, allowSelfResponses = true),
        )
        assertTrue("a" in allowed && "b" in allowed)
    }

    private fun parseVarObj(raw: String?): EjsValue.Obj =
        if (raw.isNullOrBlank()) EjsValue.Obj() else EjsJsonPatch.parseJsonLenient(raw) as EjsValue.Obj

    private fun hostFrom(vector: JsonObject): EjsHostDataProvider {
        val hostObj = vector["host"] as? JsonObject ?: return EjsHostDataProvider.EMPTY
        val messages = (hostObj["messages"] as? JsonArray)?.map { element ->
            val obj = element.jsonObject
            EjsChatMessage(int(obj, "index") ?: 0, str(obj, "role").orEmpty(), str(obj, "content").orEmpty(), str(obj, "name").orEmpty())
        }.orEmpty()
        val characters = (hostObj["characters"] as? JsonArray)?.map { element ->
            val obj = element.jsonObject
            EjsCharacterInfo(str(obj, "name").orEmpty(), str(obj, "description").orEmpty(), str(obj, "personality").orEmpty())
        }.orEmpty()
        val presets = (hostObj["presetPrompts"] as? JsonArray)?.map { element ->
            val obj = element.jsonObject
            EjsPresetPrompt(str(obj, "identifier").orEmpty(), str(obj, "name").orEmpty(), str(obj, "content").orEmpty())
        }.orEmpty()
        val quickReplies = (hostObj["quickReplySets"] as? JsonArray)?.map { element ->
            val obj = element.jsonObject
            EjsQuickReplySet(
                str(obj, "name").orEmpty(),
                (obj["items"] as? JsonArray)?.map { item ->
                    val itemObj = item.jsonObject
                    EjsQuickReplyItem(str(itemObj, "label").orEmpty(), str(itemObj, "message").orEmpty())
                }.orEmpty(),
            )
        }.orEmpty()
        return SimpleEjsHostDataProvider(
            userName = str(hostObj, "userName") ?: "User",
            charName = str(hostObj, "charName").orEmpty(),
            generatingModel = str(hostObj, "generatingModel").orEmpty(),
            messages = messages,
            characters = characters,
            presetPrompts = presets,
            quickReplySets = quickReplies,
        )
    }

    @Test
    fun `upstream ST-Prompt-Template golden template vectors evaluate identically`() {
        val engine = EjsTemplateEngine()
        val vectors = golden.getValue("ejs").jsonObject.getValue("templateVectors").jsonArray
        assertTrue(vectors.size >= 8)
        val failures = mutableListOf<String>()
        for (raw in vectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            val store = EjsVariableStore(
                globalVars = parseVarObj(str(vector, "globalVarsJson")),
                initialVars = parseVarObj(str(vector, "initialVarsJson")),
                localVars = parseVarObj(str(vector, "localVarsJson")),
            )
            val books = (vector["worldInfoBooks"] as? JsonObject)?.mapValues { (bookName, entriesElement) ->
                (entriesElement as JsonArray).map { element ->
                    val obj = element.jsonObject
                    WorldInfoEntry(
                        uid = str(obj, "uid").orEmpty(),
                        comment = str(obj, "comment").orEmpty(),
                        key = (obj["key"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
                        content = str(obj, "content").orEmpty(),
                        source = str(obj, "source") ?: bookName,
                    )
                }
            }.orEmpty()
            val macroMap = (vector["macroMap"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val context = EjsEvaluationContext(
                variables = store,
                hostData = hostFrom(vector),
                worldInfo = if (books.isEmpty()) com.stmini.core.engine.ejs.EjsWorldInfoProvider.EMPTY else InMemoryEjsWorldInfoProvider(books),
                macroExpander = EjsMacroExpander { text -> macroMap.entries.fold(text) { acc, entry -> acc.replace(entry.key, entry.value) } },
            )
            val result = engine.evalTemplateSafe(str(vector, "template").orEmpty(), context)
            val actual = if (result.success) result.output.trim() else "<ERR:" + result.error?.message + ">"
            val expected = str(vector, "expected").orEmpty().trim()
            if (actual != expected) failures += name + ": expected=" + JsonPrimitive(expected) + " actual=" + JsonPrimitive(actual)
        }
        assertTrue(failures.isEmpty(), "EJS template golden differential failures:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `upstream ST-Prompt-Template initial variables golden vectors parse json yaml and honor disabled`() {
        val engine = EjsTemplateEngine()
        val vectors = golden.getValue("ejs").jsonObject.getValue("initialVariablesVectors").jsonArray
        for (raw in vectors) {
            val vector = raw.jsonObject
            val entries = vector.getValue("entries").jsonArray.map { element ->
                val obj = element.jsonObject
                WorldInfoEntry(
                    uid = str(obj, "uid").orEmpty(),
                    comment = str(obj, "comment").orEmpty(),
                    content = str(obj, "content").orEmpty(),
                    disabled = bool(obj, "disabled"),
                    source = "main_book",
                )
            }
            val store = EjsVariableStore()
            val context = EjsEvaluationContext(
                variables = store,
                worldInfo = InMemoryEjsWorldInfoProvider(mapOf("main_book" to entries)),
            )
            val result = EjsFeatures.handleInitialVariables(context, entries = entries, engine = engine)
            assertTrue(result.errors.isEmpty(), str(vector, "name") + " errors=" + result.errors.joinToString())
            val checks = vector.getValue("checks").jsonObject
            for ((path, expectedElement) in checks) {
                val value = store.getVariable(path)
                if (expectedElement is JsonNull) {
                    assertTrue(value == null || value === EjsValue.Undefined || value is EjsValue.Null, str(vector, "name") + " expected missing " + path + " actual=" + value)
                } else {
                    assertNotNull(value, str(vector, "name") + " missing " + path)
                    val expected = expectedElement.jsonPrimitive.content
                    val actual = when (value) {
                        is EjsValue.Arr -> value.elements.joinToString(",") { EjsValues.toJsString(it) }
                        else -> EjsValues.toJsString(value!!)
                    }
                    assertEquals(expected, actual, str(vector, "name") + " path=" + path)
                }
            }
        }
    }

    @Test
    fun `upstream lenient parseJSON and RFC 6902 jsonPatch golden vectors`() {
        val jsonPatchVectors = golden.getValue("ejs").jsonObject.getValue("jsonPatchVectors").jsonArray
        for (raw in jsonPatchVectors) {
            val vector = raw.jsonObject
            val name = str(vector, "name").orEmpty()
            when {
                name.contains("lenient") -> {
                    val parsed = EjsJsonPatch.parseJsonLenient(str(vector, "input").orEmpty()) as EjsValue.Obj
                    assertEquals("Alice", EjsValues.toJsString(parsed.getProp("name")!!))
                    assertEquals(EjsValue.Bool(true), parsed.getProp("active"))
                    assertEquals(EjsValue.Null, parsed.getProp("empty"))
                    val tags = parsed.getProp("tags") as EjsValue.Arr
                    assertEquals(listOf("mage", "healer"), tags.elements.map { EjsValues.toJsString(it) })
                    val meta = parsed.getProp("meta") as EjsValue.Obj
                    assertEquals("99", EjsValues.toJsString(meta.getProp("score")!!))
                }
                name.contains("all ops") -> {
                    val original = EjsJsonPatch.parseJsonLenient(str(vector, "document").orEmpty()) as EjsValue.Obj
                    val patch = EjsJsonPatch.parseJsonLenient(str(vector, "patch").orEmpty())
                    val patched = EjsJsonPatch.applyJsonPatch(original, patch) as EjsValue.Obj
                    assertEquals(EjsValue.Str("Alice"), original.getProp("name"))
                    assertEquals(EjsValue.Num(100.0), original.getProp("hp"))
                    assertFalse(patched.hasOwn("name"))
                    assertEquals("85", EjsValues.toJsString(patched.getProp("hp")!!))
                    val items = (patched.getProp("items") as EjsValue.Arr).elements.map { EjsValues.toJsString(it) }
                    assertEquals(listOf("shield", "potion", "sword"), items)
                    val meta = patched.getProp("meta") as EjsValue.Obj
                    assertEquals("42", EjsValues.toJsString(meta.getProp("a/b")!!))
                    assertFalse(meta.hasOwn("old"))
                    assertEquals("2", EjsValues.toJsString(patched.getProp("copiedTilde")!!))
                    assertEquals("val", EjsValues.toJsString(patched.getProp("movedKey")!!))
                }
                else -> {
                    val original = EjsJsonPatch.parseJsonLenient(str(vector, "document").orEmpty())
                    val patch = EjsJsonPatch.parseJsonLenient(str(vector, "patch").orEmpty())
                    val patched = EjsJsonPatch.applyJsonPatch(original, patch) as EjsValue.Obj
                    assertEquals("100", EjsValues.toJsString(patched.getProp("hp")!!))
                }
            }
        }
    }

    @Test
    fun `upstream at inject handles pos target regex outlet probability and if decorators`() {
        val store = EjsVariableStore(
            localVars = EjsValue.Obj().apply {
                setProp("danger", EjsValue.Bool(true))
                setProp("mood", EjsValue.Str("紧张"))
            },
        )
        val entries = listOf(
            WorldInfoEntry(uid = "p0", comment = "@INJECT pos=0 role=system", content = "TOP_SYSTEM", order = 10),
            WorldInfoEntry(
                uid = "t1",
                comment = "@INJECT target=user index=-1 at=after role=system",
                content = "@@if getvar('danger')\n[警报] 情绪=<%= getvar('mood') %>",
                order = 20,
            ),
            WorldInfoEntry(
                uid = "t_skip",
                comment = "@INJECT target=user index=-1 at=before role=system",
                content = "@@if !getvar('danger')\nSHOULD_NOT_INJECT",
                order = 5,
            ),
            WorldInfoEntry(
                uid = "r1",
                comment = "@INJECT regex=\"密室\" at=before role=system",
                content = "[场景提示] 暗门已开启",
                order = 30,
            ),
            WorldInfoEntry(
                uid = "prob_fail",
                comment = "@INJECT pos=0 role=system",
                content = "LOW_PROB",
                order = 40,
                useProbability = true,
                probability = 10.0,
            ),
            WorldInfoEntry(uid = "out1", comment = "@INJECT outlet=hud role=system", content = "HUD:<%= getvar('mood') %>", order = 1),
        )
        val context = EjsEvaluationContext(variables = store)
        val messages = listOf(
            com.stmini.core.engine.ejs.EjsPromptMessage("system", "System prompt {{outletPromptsInjected:hud}}"),
            com.stmini.core.engine.ejs.EjsPromptMessage("user", "我们走进了密室"),
            com.stmini.core.engine.ejs.EjsPromptMessage("assistant", "四周一片漆黑。"),
            com.stmini.core.engine.ejs.EjsPromptMessage("user", "打开手电筒"),
        )
        val result = EjsFeatures.handleInjectPrompt(
            messages = messages,
            context = context,
            entries = entries,
            engine = EjsTemplateEngine(),
            randomPercentProvider = { 50 },
        )
        assertEquals(4, result.injectedCount)
        assertEquals(listOf("HUD:紧张"), result.outlets["hud"])
        val rendered = result.messages.map { it.role + ":" + it.content }
        assertEquals(
            listOf(
                "system:TOP_SYSTEM",
                "system:System prompt HUD:紧张",
                "system:[场景提示] 暗门已开启",
                "user:我们走进了密室",
                "assistant:四周一片漆黑。",
                "user:打开手电筒",
                "system:[警报] 情绪=紧张",
            ),
            rendered,
        )
    }
}
