package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch5TavernWorldbookApiTest {
    @Test
    fun `binding codec preserves unique scripts and normalizes binding entry`() {
        val root = b5Params("""{"entries":{"0":{"uid":0,"comment":"normal","content":"c","displayIndex":0}}}""")
        val binding = b5Params("""{"scripts":[{"id":"s1","type":"script"},{"id":"s1","type":"dup"},{"id":"s2","type":"folder"}]}""")
        val written = WorldbookBindingCodec.writeBinding(root, binding)
        val entries = WorldbookBindingCodec.entriesOf(written)
        assertEquals(2, entries.size)
        val bindingEntry = entries.first { WorldbookBindingCodec.isBindingEntry(it) }
        assertEquals(WorldbookBindingCodec.BINDING_UID, bindingEntry["uid"]!!.jsonPrimitive.int)
        assertEquals(true, bindingEntry["disable"]!!.jsonPrimitive.boolean)
        assertEquals(true, bindingEntry["vectorized"]!!.jsonPrimitive.boolean)
        assertEquals(0, bindingEntry["probability"]!!.jsonPrimitive.int)
        assertEquals(WorldbookBindingCodec.BINDING_ENTRY_NAME, bindingEntry["comment"]!!.jsonPrimitive.content)
        assertTrue(WorldbookBindingCodec.isBindingEntry(bindingEntry))
        assertTrue((bindingEntry["extra"]!!.jsonObject["tavern_helper"] as JsonObject)["scripts"] is JsonArray)

        val merged = WorldbookBindingCodec.readBinding(written)
        assertNotNull(merged)
        val ids = merged!!["scripts"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("s1", "s2"), ids)

        // Duplicate binding entries merge with uid BINDING_UID first.
        val duplicateRoot = written.withB5("entries", JsonObject(LinkedHashMap(written["entries"]!!.jsonObject).also { map ->
            map["999"] = buildJsonObject {
                put("uid", 999); put("comment", "copy")
                put("extra", buildJsonObject { put("tavern_helper", buildJsonObject { put("scripts", buildJsonArray { addJsonObject { put("id", "s2"); put("dup", true) }; addJsonObject { put("id", "s3") } }) }) })
            }
        }))
        val mergedDup = WorldbookBindingCodec.readBinding(duplicateRoot)!!["scripts"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertEquals(listOf("s1", "s2", "s3"), mergedDup)

        val cleared = WorldbookBindingCodec.writeBinding(written, null)
        assertEquals(1, WorldbookBindingCodec.entriesOf(cleared).size)
        assertNull(WorldbookBindingCodec.readBinding(cleared))
        assertEquals(cleared, WorldbookBindingCodec.normalizeBinding(cleared))
    }

    @Test
    fun `lorebook entry codec maps original raw entries both directions and supports worldbook shape`() {
        val raw = b5Params("""{"uid":4,"displayIndex":2,"comment":"Name","disable":false,"constant":false,"vectorized":false,"selective":true,"key":["alpha","beta"],"keysecondary":["gamma"],"selectiveLogic":3,"content":"Body","position":4,"role":2,"depth":3,"order":55,"probability":80,"scanDepth":null,"caseSensitive":true,"matchWholeWords":null,"useGroupScoring":null,"automationId":"","excludeRecursion":true,"preventRecursion":false,"delayUntilRecursion":2,"group":"g","groupOverride":true,"groupWeight":70,"sticky":5,"cooldown":0,"delay":null}""")
        val entry = TavernLorebookEntryCodec.toLorebookEntry(raw)
        assertEquals(4, entry["uid"]!!.jsonPrimitive.int)
        assertEquals("Name", entry["comment"]!!.jsonPrimitive.content)
        assertEquals(true, entry["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("selective", entry["type"]!!.jsonPrimitive.content)
        assertEquals("at_depth_as_assistant", entry["position"]!!.jsonPrimitive.content)
        assertEquals(3, entry["depth"]!!.jsonPrimitive.int)
        assertEquals(listOf("alpha", "beta"), entry["keys"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("and_all", entry["logic"]!!.jsonPrimitive.content)
        assertEquals(true, entry["case_sensitive"]!!.jsonPrimitive.boolean)
        assertTrue(entry["scan_depth"]!!.jsonPrimitive.content == "same_as_global")
        assertEquals(5, entry["sticky"]!!.jsonPrimitive.int)
        assertTrue(entry["cooldown"] is JsonNull)

        val patched = JsonObject(LinkedHashMap(entry).also {
            it["content"] = JsonPrimitive("Updated")
            it["type"] = JsonPrimitive("constant")
            it["position"] = JsonPrimitive("before_author_note")
            it["depth"] = JsonPrimitive(9)
        })
        val encoded = TavernLorebookEntryCodec.fromAnyEntry(patched, uid = 7, displayIndex = 3, existing = raw)
        assertEquals(7, encoded["uid"]!!.jsonPrimitive.int)
        assertEquals(3, encoded["displayIndex"]!!.jsonPrimitive.int)
        assertEquals("Updated", encoded["content"]!!.jsonPrimitive.content)
        assertEquals(true, encoded["constant"]!!.jsonPrimitive.boolean)
        assertEquals(2, encoded["position"]!!.jsonPrimitive.int)
        assertEquals(listOf("alpha", "beta"), encoded["key"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("g", encoded["group"]!!.jsonPrimitive.content)

        val worldbookShape = b5Params("""{"uid":8,"name":"WB","enabled":true,"strategy":{"type":"constant","keys":["k"],"keys_secondary":{"logic":"not_any","keys":["s"]},"scan_depth":4},"position":{"type":"at_depth","role":"user","depth":6,"order":12},"content":"C","probability":90,"recursion":{"prevent_incoming":true,"prevent_outgoing":true,"delay_until":2},"effect":{"sticky":3}}""")
        val converted = TavernLorebookEntryCodec.fromAnyEntry(worldbookShape, uid = 8, displayIndex = 0)
        assertEquals("WB", converted["comment"]!!.jsonPrimitive.content)
        assertEquals(true, converted["constant"]!!.jsonPrimitive.boolean)
        assertEquals(4, converted["position"]!!.jsonPrimitive.int)
        assertEquals(1, converted["role"]!!.jsonPrimitive.int)
        assertEquals(6, converted["depth"]!!.jsonPrimitive.int)
        assertEquals(12, converted["order"]!!.jsonPrimitive.int)
        assertEquals(true, converted["excludeRecursion"]!!.jsonPrimitive.boolean)
        assertEquals(3, converted["sticky"]!!.jsonPrimitive.int)
    }

    @Test
    fun `worldbook router handles names bindings lorebook entry CRUD and replace`() = runBlocking {
        val worldbooks = B5FakeWorldbookRepository()
        val settings = B5FakeSettingsRepository()
        val service = TavernWorldbookService(worldbooks, settings)
        val router = TavernHelperRouter(worldbook = service)
        val auth = b5Auth()
        worldbooks.seed("A", buildJsonObject { put("entries", JsonObject(mapOf("0" to buildJsonObject { put("uid", 0); put("comment", "initial"); put("content", "old"); put("displayIndex", 0) }))) })
        worldbooks.seed("B")
        suspend fun call(method: String, params: String = "{}", chatId: ChatId? = null, baseRevision: Long = 0): DomainResult<RawJsonDocument> =
            router.route(auth, b5Request("tavern.worldbook." + method, b5Params(params), chatId = chatId, baseRevision = baseRevision))

        assertEquals(setOf("A", "B"), call("getWorldbookNames").b5Value().jsonArray.map { it.jsonPrimitive.content }.toSet())
        val rebindGlobal = call("rebindGlobalWorldbooks", """{"worldbook_names":["A"]}""").b5Value() as JsonObject
        assertTrue(rebindGlobal["revision"]!!.jsonPrimitive.long > 0)
        assertEquals(listOf("A"), call("getGlobalWorldbookNames").b5Value().jsonArray.map { it.jsonPrimitive.content })

        call("rebindCharWorldbooks", """{"character_id":"char-1","char_worldbooks":{"primary":"A","additional":["B"]}}""")
        val charNames = call("getCharWorldbookNames", """{"character_id":"char-1"}""").b5Value() as JsonObject
        assertEquals("A", charNames["primary"]!!.jsonPrimitive.content)
        assertEquals(listOf("B"), charNames["additional"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("A", "B"), charNames["names"]!!.jsonArray.map { it.jsonPrimitive.content })

        call("rebindChatWorldbook", """{"worldbook_name":"A"}""", chatId = ChatId("chat-1"))
        assertEquals("A", call("getChatWorldbookName", chatId = ChatId("chat-1")).b5Value().jsonPrimitive.content)
        call("rebindChatWorldbook", """{"worldbook_name":"B"}""", chatId = ChatId("chat-1"))
        assertEquals("B", call("getChatWorldbookName", chatId = ChatId("chat-1")).b5Value().jsonPrimitive.content)
        val noChat = call("getChatWorldbookName")
        assertEquals("missing_chat_id", noChat.b5Error().code)

        val entriesBefore = call("getLorebookEntries", """{"worldbook_name":"A"}""").b5Value().jsonArray
        assertEquals(1, entriesBefore.size)
        assertEquals("initial", entriesBefore[0].jsonObject["comment"]!!.jsonPrimitive.content)

        val created = call("createLorebookEntries", """{"worldbook_name":"A","entries":[{"comment":"new","content":"body","keys":["k1"],"position":"after_character_definition","type":"selective","enabled":true,"order":50}]}""").b5Value() as JsonObject
        assertEquals(listOf(1), created["new_uids"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(2, created["entries"]!!.jsonArray.size)
        val newEntry = created["entries"]!!.jsonArray.first { it.jsonObject["uid"]!!.jsonPrimitive.int == 1 }.jsonObject
        assertEquals("new", newEntry["comment"]!!.jsonPrimitive.content)
        assertEquals("body", newEntry["content"]!!.jsonPrimitive.content)
        assertEquals(listOf("k1"), newEntry["keys"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("after_character_definition", newEntry["position"]!!.jsonPrimitive.content)

        val setEntries = call("setLorebookEntries", """{"worldbook_name":"A","entries":[{"uid":1,"content":"changed"}]}""").b5Value().jsonArray
        assertEquals("changed", setEntries.first { it.jsonObject["uid"]!!.jsonPrimitive.int == 1 }.jsonObject["content"]!!.jsonPrimitive.content)

        val replaced = call("replaceWorldbook", """{"worldbook_name":"A","entries":[{"uid":5,"comment":"r","content":"c","position":"at_depth_as_assistant","depth":2,"keys":["x"],"type":"constant","enabled":true,"order":10}]}""").b5Value().jsonArray
        assertEquals(1, replaced.size)
        val replacedEntry = replaced[0].jsonObject
        assertEquals(5, replacedEntry["uid"]!!.jsonPrimitive.int)
        assertEquals("at_depth_as_assistant", replacedEntry["position"]!!.jsonPrimitive.content)
        assertEquals(2, replacedEntry["depth"]!!.jsonPrimitive.int)
        assertEquals("constant", replacedEntry["type"]!!.jsonPrimitive.content)

        val deleted = call("deleteLorebookEntries", """{"worldbook_name":"A","uids":[5]}""").b5Value() as JsonObject
        assertTrue(deleted["delete_occurred"]!!.jsonPrimitive.boolean)
        assertEquals(0, deleted["entries"]!!.jsonArray.size)

        val missing = call("getLorebookEntries", """{"worldbook_name":"Absent"}""")
        assertEquals("not_found", missing.b5Error().code)
        val unknownBind = call("rebindCharWorldbooks", """{"character_id":"char-1","char_worldbooks":{"primary":"Absent"}}""")
        assertEquals("not_found", unknownBind.b5Error().code)
        assertEquals("missing_worldbook_name", call("replaceWorldbook", """{"entries":[]}""").b5Error().code)
    }

    @Test
    fun `replaceWorldbook preserves embedded binding scripts while rewriting entries`() = runBlocking {
        val worldbooks = B5FakeWorldbookRepository()
        val service = TavernWorldbookService(worldbooks, B5FakeSettingsRepository())
        val boundRoot = b5Params("""{"entries":{"0":{"uid":0,"comment":"old","content":"old","displayIndex":0}}}""")
        val withBinding = WorldbookBindingCodec.writeBinding(boundRoot, b5Params("""{"scripts":[{"id":"bound-1","type":"script"}]}"""))
        worldbooks.seed("C", withBinding)
        val result = service.replaceWorldbookEntries("C", listOf(b5Params("""{"uid":2,"comment":"fresh","content":"fresh body"}""")))
        assertTrue(result is DomainResult.Ok)
        val storedRoot = (worldbooks.get(WorldbookId("wb-1")) as DomainResult.Ok).value.rawDocument.root as JsonObject
        val scripts = WorldbookBindingCodec.readBinding(storedRoot)!!["scripts"]!!.jsonArray
        assertEquals(listOf("bound-1"), scripts.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        val lorebookUids = (result as DomainResult.Ok).value.map { it["uid"]!!.jsonPrimitive.int }
        assertTrue(lorebookUids.contains(2))
    }
}
