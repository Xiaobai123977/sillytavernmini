package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch5TavernDataApiTest {
    private class Fixture {
        val characters = B5FakeCharacterRepository()
        val presets = B5FakePresetRepository()
        val personas = B5FakePersonaRepository()
        val regexes = B5FakeRegexRepository()
        val settings = B5FakeSettingsRepository()
        val chats = B5FakeChatRepository()
        val worldbooks = B5FakeWorldbookRepository()
        val worldbookService = TavernWorldbookService(worldbooks, settings)
        val refreshed = mutableListOf<Pair<ChatId, Int>>()
        val data = TavernDataApiService(
            characters = characters,
            presets = presets,
            personas = personas,
            regexes = regexes,
            settings = settings,
            chats = chats,
            worldbooks = worldbooks,
            worldbookService = worldbookService,
            macros = { text -> text.replace("{{char}}", "Alice").replace("{{user}}", "Bob") },
            displayRefresh = { chatId, index -> refreshed += chatId to index },
        )
        val router = TavernHelperRouter(worldbook = worldbookService, dataApi = data)
        val auth = b5Auth()
        suspend fun call(method: String, params: String = "{}", chatId: ChatId? = null): DomainResult<RawJsonDocument> =
            router.route(auth, b5Request("tavern.data." + method, b5Params(params), chatId = chatId))
    }

    @Test
    fun `character CRUD reads projects creates replaces raw updates and deletes`() = runBlocking {
        val f = Fixture()
        val alice = f.characters.seed("Alice", b5Params("""{"description":"desc1","personality":"calm","first_mes":"hello","alternate_greetings":["alt"],"extensions":{"regex_scripts":[]}}"""))
        f.chats.store[f.chats.store.keys.firstOrNull() ?: ChatId("chat-1")] = b5Snapshot(chatId = ChatId("chat-1"), characterId = alice.summary.id)
        val chatId = ChatId("chat-1")

        val current = f.call("getCharacter", """{"name":"current"}""", chatId).b5Value() as JsonObject
        assertEquals("Alice", current["name"]!!.jsonPrimitive.content)
        assertEquals("char-1.png", current["avatar"]!!.jsonPrimitive.content)
        assertEquals("desc1", current["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("hello", "alt"), current["first_messages"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(current["extensions"] is JsonObject)

        val byName = f.call("getCharacter", """{"name":"Alice"}""").b5Value() as JsonObject
        assertEquals("char-1", byName["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("Alice"), f.call("getCharacterNames").b5Value().jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("char-1"), f.call("getCharacterIds").b5Value().jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Alice", f.call("getCurrentCharacterName", chatId = chatId).b5Value().jsonPrimitive.content)
        assertEquals("char-1", f.call("getCurrentCharacterId", chatId = chatId).b5Value().jsonPrimitive.content)

        val created = f.call("createCharacter", """{"name":"Bob","character":{"description":"bob desc","first_messages":["hi","hi2"],"personality":"cheerful"}}""").b5Value() as JsonObject
        assertEquals("Bob", created["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("hi", "hi2"), created["first_messages"]!!.jsonArray.map { it.jsonPrimitive.content })

        val replaced = f.call("replaceCharacter", """{"name":"Bob","character":{"description":"new desc","personality":"bold","first_messages":["start"]}}""").b5Value() as JsonObject
        assertEquals("new desc", replaced["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("start"), replaced["first_messages"]!!.jsonArray.map { it.jsonPrimitive.content })

        val raw = f.call("getRawCharacter", """{"name":"Bob"}""").b5Value() as JsonObject
        val bobId = (raw["data"]!!.jsonObject)["name"]!!.jsonPrimitive.content
        assertEquals("Bob", bobId)
        val updatedRaw = raw.withB5("spec_version", JsonPrimitive("3.1")).deepCopyMutable()
        updatedRaw["data"] = JsonObject(LinkedHashMap(updatedRaw["data"]!!.jsonObject).also { it["description"] = JsonPrimitive("raw desc") })
        val rawUpdated = f.call("updateRawCharacter", buildJsonObject { put("name", "Bob"); put("raw_character", JsonObject(updatedRaw)) }.toString()).b5Value() as JsonObject
        assertEquals("3.1", rawUpdated["spec_version"]!!.jsonPrimitive.content)
        assertEquals("raw desc", f.call("getCharacter", """{"name":"Bob"}""").b5Value().jsonObject["description"]!!.jsonPrimitive.content)

        assertTrue(f.call("deleteCharacter", """{"name":"Bob"}""").b5Value().jsonPrimitive.boolean)
        assertEquals("not_found", f.call("getCharacter", """{"name":"Bob"}""").b5Error().code)
        assertEquals("missing_character_name", f.call("createCharacter", """{}""").b5Error().code)
    }

    @Test
    fun `preset CRUD loads active preset manages prompts and deletes cleanly`() = runBlocking {
        val f = Fixture()
        f.presets.seed("Default", b5Params("""{"settings":{"temperature":0.7,"max_completion_tokens":500},"prompts":[{"id":"main","content":"sys"}],"extensions":{}}"""))
        assertEquals(listOf("Default"), f.call("getPresetNames").b5Value().jsonArray.map { it.jsonPrimitive.content })
        assertEquals("not_found", f.call("getPreset", """{"name":"in_use"}""").b5Error().code)

        assertTrue(f.call("loadPreset", """{"name":"Default"}""").b5Value().jsonPrimitive.boolean)
        assertEquals("Default", f.call("getLoadedPresetName").b5Value().jsonPrimitive.content)
        val inUse = f.call("getPreset", """{"name":"in_use"}""").b5Value() as JsonObject
        assertEquals(0.7, inUse["settings"]!!.jsonObject["temperature"]!!.jsonPrimitive.double)

        val created = f.call("createPreset", """{"name":"New","preset":{"settings":{"temperature":0.2},"prompts":[]}}""").b5Value() as JsonObject
        assertEquals("New", created["name"]!!.jsonPrimitive.content)
        assertEquals(0.2, created["settings"]!!.jsonObject["temperature"]!!.jsonPrimitive.double)

        f.call("setPresetPrompts", """{"name":"New","prompts":[{"id":"main","content":"new prompt"}]}""")
        val prompts = f.call("getPresetPrompts", """{"name":"New"}""").b5Value().jsonArray
        assertEquals(1, prompts.size)
        assertEquals("new prompt", prompts[0].jsonObject["content"]!!.jsonPrimitive.content)

        val replaced = f.call("replacePreset", """{"name":"New","preset":{"settings":{"temperature":0.9},"prompts":[]}}""").b5Value() as JsonObject
        assertEquals(0.9, replaced["settings"]!!.jsonObject["temperature"]!!.jsonPrimitive.double)
        assertEquals("New", (replaced["name"]!!.jsonPrimitive.content))

        assertTrue(f.call("renamePreset", """{"name":"New","new_name":"Renamed"}""").b5Value().jsonPrimitive.boolean)
        assertTrue(f.call("getPresetNames").b5Value().jsonArray.any { it.jsonPrimitive.content == "Renamed" })

        assertTrue(f.call("deletePreset", """{"name":"Renamed"}""").b5Value().jsonPrimitive.boolean)
        assertFalse(f.call("getPresetNames").b5Value().jsonArray.any { it.jsonPrimitive.content == "Renamed" })
        assertTrue(f.call("deletePreset", """{"name":"Default"}""").b5Value().jsonPrimitive.boolean)
        assertTrue(f.call("getLoadedPresetName").b5Value() is JsonNull)
        assertEquals("missing_preset_name", f.call("loadPreset", """{}""").b5Error().code)
    }

    @Test
    fun `persona CRUD resolves current default and upserts by name`() = runBlocking {
        val f = Fixture()
        f.personas.seed("Main", b5Params("""{"description":"user desc","isDefault":true,"title":"T"}"""))
        f.chats.store[ChatId("chat-1")] = b5Snapshot(chatId = ChatId("chat-1"), personaId = PersonaId("persona-1"))
        val chatId = ChatId("chat-1")

        assertEquals(listOf("Main"), f.call("getPersonaNames").b5Value().jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("persona-1"), f.call("getPersonaIds").b5Value().jsonArray.map { it.jsonPrimitive.content })
        val current = f.call("getPersona", """{"persona_id":"current"}""", chatId).b5Value() as JsonObject
        assertEquals("Main", current["name"]!!.jsonPrimitive.content)
        assertEquals("user desc", current["description"]!!.jsonPrimitive.content)
        assertEquals(2, current["depth"]!!.jsonPrimitive.int)
        assertTrue(current["is_default"]!!.jsonPrimitive.boolean)
        assertEquals("Main", f.call("getCurrentPersonaName", chatId = chatId).b5Value().jsonPrimitive.content)

        val second = f.call("setPersona", """{"name":"Second","persona":{"title":"S2","description":"second desc","depth":6,"role":1,"lorebook":"wb"}}""").b5Value() as JsonObject
        assertEquals("Second", second["name"]!!.jsonPrimitive.content)
        assertEquals("second desc", second["description"]!!.jsonPrimitive.content)
        assertEquals(6, second["depth"]!!.jsonPrimitive.int)
        assertEquals("wb", second["lorebook"]!!.jsonPrimitive.content)
        assertTrue(f.call("getPersonaNames").b5Value().jsonArray.any { it.jsonPrimitive.content == "Second" })

        val updated = f.call("replacePersona", """{"name":"Second","persona":{"description":"updated"}}""").b5Value() as JsonObject
        assertEquals("updated", updated["description"]!!.jsonPrimitive.content)
        assertEquals("S2", updated["title"]!!.jsonPrimitive.content)

        assertTrue(f.call("deletePersona", """{"name":"Second"}""").b5Value().jsonPrimitive.boolean)
        assertEquals("not_found", f.call("getPersona", """{"persona_id":"Second"}""").b5Error().code)
    }

    @Test
    fun `tavern regex CRUD keeps global and character scopes isolated and formats sources`() = runBlocking {
        val f = Fixture()
        f.characters.seed("Alice", b5Params("""{"description":"desc","extensions":{"regex_scripts":[]}}"""))
        val replacement = """[
          {"id":"r1","script_name":"ReplaceFoo","enabled":true,"find_regex":"/foo/gi","trim_strings":[],"replace_string":"bar",
           "source":{"user_input":true,"ai_output":true,"slash_command":false,"world_info":false,"reasoning":false},
           "destination":{"display":true,"prompt":true},"run_on_edit":true,"min_depth":null,"max_depth":null},
          {"id":"r2","script_name":"PromptOnly","enabled":true,"find_regex":"secret","trim_strings":[],"replace_string":"***",
           "source":{"user_input":false,"ai_output":true,"slash_command":false,"world_info":false,"reasoning":false},
           "destination":{"display":false,"prompt":true},"run_on_edit":false,"min_depth":null,"max_depth":null}
        ]"""
        assertTrue(f.call("replaceTavernRegexes", buildJsonObject { put("regexes", Json.parseToJsonElement(replacement)); put("option", buildJsonObject { put("type", "global") }) }.toString()).b5Value().jsonPrimitive.boolean)

        val list = f.call("getTavernRegexes", """{"option":{"type":"global"}}""").b5Value().jsonArray
        assertEquals(2, list.size)
        val first = list.first { it.jsonObject["id"]!!.jsonPrimitive.content == "r1" }.jsonObject
        assertEquals("ReplaceFoo", first["script_name"]!!.jsonPrimitive.content)
        assertEquals("/foo/gi", first["find_regex"]!!.jsonPrimitive.content)
        assertTrue(first["source"]!!.jsonObject["user_input"]!!.jsonPrimitive.boolean)
        assertTrue(first["destination"]!!.jsonObject["prompt"]!!.jsonPrimitive.boolean)

        val promptAi = f.call("formatAsTavernRegexedString", """{"text":"foo secret","source":"ai_output","destination":"prompt"}""").b5Value().jsonPrimitive.content
        assertEquals("bar ***", promptAi)
        val displayAi = f.call("formatAsTavernRegexedString", """{"text":"foo secret","source":"ai_output","destination":"display"}""").b5Value().jsonPrimitive.content
        assertEquals("bar secret", displayAi)
        val promptUser = f.call("formatAsTavernRegexedString", """{"text":"foo secret","source":"user_input","destination":"prompt"}""").b5Value().jsonPrimitive.content
        assertEquals("bar secret", promptUser)

        val charRegex = """[{"id":"cr1","script_name":"Char","enabled":true,"find_regex":"Alice","trim_strings":[],"replace_string":"Char",
          "source":{"user_input":true,"ai_output":true,"slash_command":false,"world_info":false,"reasoning":false},
          "destination":{"display":true,"prompt":true},"run_on_edit":false,"min_depth":null,"max_depth":null}]"""
        assertTrue(f.call("replaceTavernRegexes", buildJsonObject {
            put("regexes", Json.parseToJsonElement(charRegex)); put("option", buildJsonObject { put("type", "character"); put("name", "Alice") })
        }.toString()).b5Value().jsonPrimitive.boolean)
        val charList = f.call("getTavernRegexes", """{"option":{"type":"character","name":"Alice"}}""").b5Value().jsonArray
        assertEquals(1, charList.size)
        assertEquals("cr1", charList[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(2, f.call("getTavernRegexes", """{"option":{"type":"global"}}""").b5Value().jsonArray.size)

        val updatedGlobal = Json.parseToJsonElement(replacement).jsonArray.toMutableList().map { element ->
            val obj = element.jsonObject
            if (obj["id"]!!.jsonPrimitive.content == "r1") JsonObject(LinkedHashMap(obj).also { it["replace_string"] = JsonPrimitive("baz") }) else obj
        }
        f.call("updateTavernRegexesWith", buildJsonObject { put("regexes", JsonArray(updatedGlobal)); put("option", buildJsonObject { put("type", "global") }) }.toString())
        val updatedFirst = f.call("getTavernRegexes", """{"option":{"type":"global"}}""").b5Value().jsonArray.first { it.jsonObject["id"]!!.jsonPrimitive.content == "r1" }.jsonObject
        assertEquals("baz", updatedFirst["replace_string"]!!.jsonPrimitive.content)
    }

    @Test
    fun `displayed messages format retrieve refresh and validate message ids`() = runBlocking {
        val f = Fixture()
        f.call("replaceTavernRegexes", """{"regexes":[{"id":"d1","script_name":"D","enabled":true,"find_regex":"/foo/gi","trim_strings":[],"replace_string":"bar","source":{"user_input":true,"ai_output":true,"slash_command":false,"world_info":false,"reasoning":false},"destination":{"display":true,"prompt":false},"run_on_edit":true,"min_depth":null,"max_depth":null}],"option":{"type":"global"}}""")
        val chatId = ChatId("chat-display")
        f.chats.store[chatId] = b5Snapshot(
            chatId = chatId,
            messages = listOf(
                b5Message("m0", "user", "foo user"),
                b5Message("m1", "assistant", "foo assistant"),
                b5Message("m2", "system", "sys", system = true),
            ),
        )
        val last = f.call("formatAsDisplayedMessage", """{"text":"foo {{char}}","message_id":"last"}""", chatId).b5Value().jsonPrimitive.content
        assertEquals("bar Alice", last)
        val lastUser = f.call("formatAsDisplayedMessage", """{"text":"foo user","message_id":"last_user"}""", chatId).b5Value().jsonPrimitive.content
        assertEquals("bar user", lastUser)
        val negative = f.call("formatAsDisplayedMessage", """{"text":"foo first","message_id":-3}""", chatId).b5Value().jsonPrimitive.content
        assertEquals("bar first", negative)
        val invalid = f.call("formatAsDisplayedMessage", """{"text":"x","message_id":9}""", chatId)
        assertEquals("invalid_message_id", invalid.b5Error().code)

        val retrieved = f.call("retrieveDisplayedMessage", """{"message_id":1}""", chatId).b5Value() as JsonObject
        assertEquals(1, retrieved["message_id"]!!.jsonPrimitive.int)
        assertEquals("assistant", retrieved["role"]!!.jsonPrimitive.content)
        assertEquals("bar assistant", retrieved["display_message"]!!.jsonPrimitive.content)

        val refreshed = f.call("refreshOneMessage", """{"message_id":1}""", chatId).b5Value() as JsonObject
        assertTrue(refreshed["refreshed"]!!.jsonPrimitive.boolean)
        assertEquals(chatId to 1, f.refreshed.single())
    }
}

private fun JsonObject.deepCopyMutable(): LinkedHashMap<String, JsonElement> = LinkedHashMap(this)
