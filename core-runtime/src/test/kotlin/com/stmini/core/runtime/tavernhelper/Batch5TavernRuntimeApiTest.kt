package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch5TavernRuntimeApiTest {
    @Test
    fun `runtime injections are chat scoped ephemeral capable and routable`() = runBlocking {
        val runtime = TavernRuntimeApiService()
        val router = TavernHelperRouter(runtimeApi = runtime)
        val auth = b5Auth()
        val chatA = ChatId("chat-a")
        val injected = router.route(auth, b5Request(
            "tavern.runtime.injectPrompts",
            b5Params("""{"prompts":[{"id":"p1","content":"hello {{char}}","position":"in_chat","depth":2,"role":"user","should_scan":true},{"content":"second"}]}"""),
            chatId = chatA,
        ))
        val ids = (injected.b5Value() as JsonObject)["ids"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(2, ids.size)
        assertEquals("p1", ids[0])
        assertTrue(ids[1].startsWith("th-inject-"))
        val stored = runtime.listInjections("chat-a")
        assertEquals(2, stored.size)
        assertEquals("chat", stored[0].position)
        assertEquals(2, stored[0].depth)
        assertEquals("user", stored[0].role)
        assertTrue(stored[0].shouldScan)

        val otherChatList = router.route(auth, b5Request("tavern.runtime.listInjections", chatId = ChatId("chat-b")))
        assertEquals(0, otherChatList.b5Value().jsonArray.size)

        router.route(auth, b5Request(
            "tavern.runtime.injectPrompts",
            b5Params("""{"prompts":[{"id":"e1","content":"ephemeral"}],"once":true}"""),
            chatId = chatA,
        ))
        assertTrue(runtime.listInjections("chat-a").first { it.id == "e1" }.ephemeral)
        val removedEphemeral = runtime.removeEphemeralInjections("chat-a")
        assertEquals(1, removedEphemeral)
        assertTrue(runtime.listInjections("chat-a").none { it.id == "e1" })

        val removed = router.route(auth, b5Request("tavern.runtime.uninjectPrompts", b5Params("""{"ids":["p1"]}"""), chatId = chatA))
        assertEquals(1, (removed.b5Value() as JsonObject)["removed"]!!.jsonPrimitive.int)
        assertEquals(1, runtime.listInjections("chat-a").size)

        val missingPrompts = router.route(auth, b5Request("tavern.runtime.injectPrompts", JsonObject(emptyMap()), chatId = chatA))
        assertEquals("missing_prompts", missingPrompts.b5Error().code)
    }

    @Test
    fun `macros and macro-like rules substitute and replace deterministically`() = runBlocking {
        val runtime = TavernRuntimeApiService(macroResolver = TavernMacroResolver { text, _ -> text.replace("{{host}}", "STMINI") })
        val router = TavernHelperRouter(runtimeApi = runtime)
        val auth = b5Auth()
        val substitute = router.route(auth, b5Request("tavern.runtime.substitudeMacros", b5Params(
            """{"text":"{{char}}/{{user}}/{{lastMessageId}}/{{host}}","context":{"char":"Alice","user":"Bob","lastMessageId":"7"}}"""
        )))
        assertEquals("Alice/Bob/7/STMINI", substitute.b5Value().jsonPrimitive.content)

        val register = router.route(auth, b5Request("tavern.runtime.registerMacroLike", b5Params(
            """{"regex":{"source":"\\{\\{upper:([a-z]+)\\}\\}","flags":"i"},"replacement":"[$1]"}"""
        )))
        val id = (register.b5Value() as JsonObject)["id"]!!.jsonPrimitive.content
        assertTrue(id.isNotBlank())
        val replaced = router.route(auth, b5Request("tavern.runtime.replaceMacroLike", b5Params("""{"text":"hi {{upper:bob}}"}""")))
        assertEquals("hi [bob]", replaced.b5Value().jsonPrimitive.content)
        val both = router.route(auth, b5Request("tavern.runtime.substitudeMacros", b5Params("""{"text":"{{char}} {{upper:ann}}","context":{"char":"Cleo"}}""")))
        assertEquals("Cleo [ann]", both.b5Value().jsonPrimitive.content)

        val unregister = router.route(auth, b5Request("tavern.runtime.unregisterMacroLike", b5Params("""{"id":"$id"}""")))
        assertTrue(unregister.b5Value().jsonPrimitive.boolean)
        val afterUnregister = router.route(auth, b5Request("tavern.runtime.replaceMacroLike", b5Params("""{"text":"hi {{upper:bob}}"}""")))
        assertEquals("hi {{upper:bob}}", afterUnregister.b5Value().jsonPrimitive.content)
    }

    @Test
    fun `versions last generation id and unknown runtime operations behave as contract`() = runBlocking {
        val runtime = TavernRuntimeApiService(lastGenerationIdProvider = { "gen-42" })
        val router = TavernHelperRouter(runtimeApi = runtime)
        val auth = b5Auth()
        assertEquals("4.8.0", router.route(auth, b5Request("tavern.runtime.getTavernHelperVersion")).b5Value().jsonPrimitive.content)
        assertEquals("1.12.0", router.route(auth, b5Request("tavern.runtime.getTavernVersion")).b5Value().jsonPrimitive.content)
        assertEquals("gen-42", router.route(auth, b5Request("tavern.runtime.getLastGenerationId")).b5Value().jsonPrimitive.content)
        val unsupported = router.route(auth, b5Request("tavern.runtime.unknownOp"))
        assertEquals("capability_unsupported", unsupported.b5Error().code)
        val excluded = router.route(auth, b5Request("tavern.developer.open"))
        assertEquals("capability_unsupported", excluded.b5Error().code)
    }

    @Test
    fun `audio state machine tracks playlist playback settings and notifies host`() = runBlocking {
        val hostStates = mutableListOf<TavernAudioState>()
        val runtime = TavernRuntimeApiService(audioHost = TavernAudioHostPort { hostStates += it })
        val router = TavernHelperRouter(runtimeApi = runtime)
        val auth = b5Auth()
        val play = router.route(auth, b5Request("tavern.runtime.playAudio", b5Params(
            """{"type":"bgm","audio":{"url":"https://example.test/song.mp3"}}"""
        )))
        val current = play.b5Value() as JsonObject
        assertEquals("https://example.test/song.mp3", current["src"]!!.jsonPrimitive.content)
        assertEquals("song", current["title"]!!.jsonPrimitive.content)
        assertTrue(current["playing"]!!.jsonPrimitive.boolean)
        assertTrue(hostStates.isNotEmpty())

        val list = router.route(auth, b5Request("tavern.runtime.getAudioList", b5Params("""{"type":"bgm"}""")))
        assertEquals(1, list.b5Value().jsonArray.size)
        val ambient = router.route(auth, b5Request("tavern.runtime.getAudioList", b5Params("""{"type":"ambient"}""")))
        assertEquals(0, ambient.b5Value().jsonArray.size)

        val settings = router.route(auth, b5Request("tavern.runtime.setAudioSettings", b5Params("""{"type":"bgm","settings":{"volume":180,"muted":false,"mode":"shuffle"}}""")))
        assertEquals(100, runtime.getAudioSettings("bgm").volume)
        assertEquals("shuffle", runtime.getAudioSettings("bgm").mode)

        router.route(auth, b5Request("tavern.runtime.pauseAudio", b5Params("""{"type":"bgm"}""")))
        assertFalse(runtime.getCurrentAudio("bgm").playing)
        router.route(auth, b5Request("tavern.runtime.stopAudio", b5Params("""{"type":"bgm"}""")))
        assertEquals("", runtime.getCurrentAudio("bgm").src)

        router.route(auth, b5Request("tavern.runtime.appendAudioList", b5Params("""{"type":"ambient","audio_list":[{"url":"https://example.test/a.ogg","title":"A"}]}""")))
        assertEquals(listOf("A"), runtime.getAudioList("ambient").map { it.title })
        router.route(auth, b5Request("tavern.runtime.replaceAudioList", b5Params("""{"type":"ambient","audio_list":[{"url":"https://example.test/b.ogg"}]}""")))
        assertEquals(listOf("b"), runtime.getAudioList("ambient").map { it.title })

        val invalid = router.route(auth, b5Request("tavern.runtime.playAudio", b5Params("""{"type":"music","audio":{"url":"x"}}""")))
        assertEquals("invalid_audio_type", invalid.b5Error().code)
        val missingUrl = router.route(auth, b5Request("tavern.runtime.playAudio", b5Params("""{"type":"bgm","audio":{}}""")))
        assertEquals("missing_audio_url", missingUrl.b5Error().code)
    }

    @Test
    fun `raw imports delegate to host port and validate payloads`() = runBlocking {
        var importedCharacterBytes: ByteArray? = null
        val calls = mutableListOf<String>()
        val port = object : TavernRawImportPort {
            override suspend fun importCharacter(name: String, bytes: ByteArray, fileName: String): DomainResult<JsonElement> {
                importedCharacterBytes = bytes
                calls += "character:" + name + ":" + fileName
                return DomainResult.Ok(JsonObject(mapOf("imported" to JsonPrimitive(true))))
            }
            override suspend fun importWorldbook(name: String, content: String): DomainResult<Boolean> {
                calls += "worldbook:" + name + ":" + content
                return DomainResult.Ok(true)
            }
            override suspend fun importPreset(name: String, content: String): DomainResult<Boolean> {
                calls += "preset:" + name + ":" + content
                return DomainResult.Ok(true)
            }
            override suspend fun importTavernRegex(name: String, content: String): DomainResult<Boolean> {
                calls += "regex:" + name + ":" + content
                return DomainResult.Ok(true)
            }
        }
        val runtime = TavernRuntimeApiService(rawImport = port)
        val router = TavernHelperRouter(runtimeApi = runtime)
        val auth = b5Auth()
        val rawJson = """{"spec":"chara_card_v3","spec_version":"3.0","data":{"name":"Alice"}}"""
        val base64 = java.util.Base64.getEncoder().encodeToString(rawJson.toByteArray(Charsets.UTF_8))
        val imported = router.route(auth, b5Request("tavern.runtime.importRawCharacter", b5Params("""{"name":"alice","content":"data:application/json;base64,$base64"}""")))
        assertEquals(true, (imported.b5Value() as JsonObject)["imported"]!!.jsonPrimitive.boolean)
        assertEquals(rawJson, importedCharacterBytes!!.toString(Charsets.UTF_8))
        assertTrue(calls.any { it == "character:alice:alice.json" })

        val wb = router.route(auth, b5Request("tavern.runtime.importRawWorldbook", b5Params("""{"name":"book","content":{"entries":{}}}""")))
        assertTrue(wb.b5Value().jsonPrimitive.boolean)
        val preset = router.route(auth, b5Request("tavern.runtime.importRawPreset", b5Params("""{"name":"p","content":"{}"}""")))
        assertTrue(preset.b5Value().jsonPrimitive.boolean)
        val regexTrue = router.route(auth, b5Request("tavern.runtime.importRawTavernRegex", b5Params("""{"name":"r","content":"{\"findRegex\":\"/a/g\",\"replaceString\":\"b\"}"}""")))
        assertTrue(regexTrue.b5Value().jsonPrimitive.boolean)
        val regexFalse = router.route(auth, b5Request("tavern.runtime.importRawTavernRegex", b5Params("""{"name":"r","content":"{\"foo\":1}"}""")))
        assertFalse(regexFalse.b5Value().jsonPrimitive.boolean)
        assertTrue(calls.any { it.startsWith("worldbook:book:") })
        assertTrue(calls.any { it.startsWith("preset:p:") })
        assertTrue(calls.any { it.startsWith("regex:r:") })

        val unavailable = TavernRuntimeApiService()
        val noPort = TavernHelperRouter(runtimeApi = unavailable).route(auth, b5Request("tavern.runtime.importRawPreset", b5Params("""{"name":"p","content":"{}"}""")))
        assertEquals("capability_unsupported", noPort.b5Error().code)
    }
}
