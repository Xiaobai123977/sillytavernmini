package com.stmini.core.model

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Batch5CoreModelsTest {
    @Test
    fun `event constants match SillyTavern and TavernHelper wire names`() {
        assertEquals(16, TavernEventType.ALL.size)
        assertEquals(16, TavernEventType.ALL_SET.size)
        assertEquals("generation_started", TavernEventType.GENERATION_STARTED)
        assertEquals("generation_ended", TavernEventType.GENERATION_ENDED)
        assertEquals("generation_stopped", TavernEventType.GENERATION_STOPPED)
        assertEquals("chat_completion_prompt_ready", TavernEventType.CHAT_COMPLETION_PROMPT_READY)
        assertEquals("world_info_activated", TavernEventType.WORLD_INFO_ACTIVATED)
        assertEquals("character_message_rendered", TavernEventType.CHARACTER_MESSAGE_RENDERED)
        assertEquals("user_message_rendered", TavernEventType.USER_MESSAGE_RENDERED)
        assertEquals("chat_id_changed", TavernEventType.CHAT_CHANGED)
        assertEquals("message_sent", TavernEventType.MESSAGE_SENT)
        assertEquals("message_received", TavernEventType.MESSAGE_RECEIVED)
        assertEquals("message_updated", TavernEventType.MESSAGE_UPDATED)
        assertEquals("message_deleted", TavernEventType.MESSAGE_DELETED)
        assertEquals("message_swiped", TavernEventType.MESSAGE_SWIPED)
        assertEquals("message_swipe_deleted", TavernEventType.MESSAGE_SWIPE_DELETED)
        assertEquals("variable_updated", TavernEventType.VARIABLE_UPDATED)
        assertEquals("GENERATION_AFTER_COMMANDS", TavernEventType.GENERATION_AFTER_COMMANDS)
        assertEquals(TavernEventType.GENERATION_STARTED, TavernEventType.asMap()["GENERATION_STARTED"])
        assertEquals(TavernEventType.CHAT_CHANGED, TavernEventType.asMap()["CHAT_CHANGED"])
        val event = TavernEvent.of(TavernEventType.MESSAGE_SENT, ChatId("c1"), mapOf("messageId" to "m1"))
        assertEquals(ChatId("c1"), event.chatId)
        assertEquals("m1", event.payload["messageId"])
    }

    @Test
    fun `context assembler exposes SillyTavern getContext fields and caps chat snapshot`() {
        val chatId = ChatId("chat-1")
        val characterId = CharacterId("char-1")
        val summary = CharacterSummary.of(characterId, "Ada", "creator", emptyList(), CardContainerFormat.JSON, CardSpecVersion.V3, false, false, 1, 0)
        val character = CharacterDetail.of(summary, "desc", "pers", "scenario", "hi", emptyList(), "", "", "", null, RawJsonDocument.empty())
        val messages = (1..4).map { i ->
            ChatMessage.of(
                MessageId("m$i"), if (i % 2 == 0) "assistant" else "user", if (i % 2 == 0) "Ada" else "You",
                if (i % 2 == 0) characterId else null, "text-$i", listOf("text-$i", "alt-$i"), 0, false, i * 10L, RawJsonDocument.empty(),
            )
        }
        val snapshot = ChatSessionSnapshot.of(
            ChatSessionSummary(chatId, characterId, null, "Chat", messages.size, 3, 0),
            messages, null, emptyList(),
        )
        val variables = RawJsonDocument.fromJsonString("""{"hp":10}""")
        val context = TavernContextAssembler.assemble(
            snapshot = snapshot,
            character = character,
            userName = "Player",
            model = "model-x",
            variables = variables,
            maxChatMessages = 2,
        )
        assertEquals("chat-1", context.chatId)
        assertEquals("char-1", context.characterId)
        assertEquals("Player", context.name1)
        assertEquals("Ada", context.name2)
        assertEquals(4, context.chatCount)
        assertEquals(2, context.chat.size)
        assertEquals("text-3", context.chat.first().message)
        assertEquals(16, context.eventTypes.size)
        val json = context.toJson()
        assertEquals("chat-1", json["chatId"]?.jsonPrimitive?.content)
        assertEquals("char-1", json["characterId"]?.jsonPrimitive?.content)
        assertEquals("Player", json["name1"]?.jsonPrimitive?.content)
        assertEquals("Ada", json["name2"]?.jsonPrimitive?.content)
        assertEquals("model-x", json["model"]?.jsonPrimitive?.content)
        assertEquals(4, json["chatCount"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, json["chat"]?.jsonArray?.size)
        assertEquals("generation_started", json["eventTypes"]?.jsonObject?.get("GENERATION_STARTED")?.jsonPrimitive?.content)
        assertEquals(10, json["variables"]?.jsonObject?.get("hp")?.jsonPrimitive?.intOrNull)
        val jsonMessage = json["chat"]!!.jsonArray.first().jsonObject
        assertEquals("You", jsonMessage["name"]?.jsonPrimitive?.content)
        assertTrue(jsonMessage["is_user"]?.jsonPrimitive?.booleanOrNull == true)
        assertEquals("text-3", jsonMessage["mes"]?.jsonPrimitive?.content)
        assertEquals(0, jsonMessage["swipe_id"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `variable schema validator checks types required additional properties and fills defaults`() {
        val schema = RawJsonDocument.fromJsonString("""
            {
              "type": "object",
              "required": ["name"],
              "properties": {
                "name": {"type": "string", "minLength": 2},
                "level": {"type": "integer", "default": 1, "minimum": 0},
                "tags": {"type": "array", "items": {"type": "string"}},
                "nested": {
                  "type": "object",
                  "properties": {"flag": {"type": "boolean", "default": true}}
                }
              },
              "additionalProperties": false
            }
        """.trimIndent())
        val filled = VariableSchemaValidator.validate(
            RawJsonDocument.fromJsonString("""{"name":"Ada","nested":{},"tags":["a"]}"""),
            schema,
        )
        assertTrue(filled.valid)
        val root = filled.data.root.jsonObject
        assertEquals(1, root["level"]?.jsonPrimitive?.intOrNull)
        assertTrue(root["nested"]!!.jsonObject["flag"]!!.jsonPrimitive.booleanOrNull == true)

        val invalid = VariableSchemaValidator.validate(
            RawJsonDocument.fromJsonString("""{"level":"high","extra":true,"tags":[1]}"""),
            schema,
        )
        assertFalse(invalid.valid)
        val codes = invalid.issues.map { it.code }.toSet()
        assertTrue("required_missing" in codes)
        assertTrue("type_mismatch" in codes)
        assertTrue("additional_property" in codes)

        val nonObject = VariableSchemaValidator.validate(RawJsonDocument.of(JsonPrimitive("x")), schema)
        assertFalse(nonObject.valid)
        assertEquals("variable_schema_violation", invalid.toDomainError().code)
    }

    @Test
    fun `interceptor registry orders rewrites samples isolates failures timeouts and chain length`() = runBlocking {
        withTimeout(10_000) {
            val registry = GenerationInterceptorRegistry()
            val initialMessages = listOf(LlmMessage("user", "hello"))
            val request = GenerationInterceptorRequest(
                chatId = ChatId("chat"),
                sessionKey = "chat",
                generationId = "g1",
                messages = initialMessages,
                sampling = SamplingConfig.of(temperature = 0.7),
                modelId = "model",
            )

            val offLate = registry.register("late", order = 20) { req ->
                GenerationInterceptorResult.proceed(req, messages = req.messages.map { it.copy(content = it.content + "-late") })
            }
            val offEarly = registry.register("early", order = 10) { req ->
                GenerationInterceptorResult.proceed(
                    req,
                    messages = req.messages.map { it.copy(content = it.content + "-early") },
                    sampling = SamplingConfig.of(temperature = 0.25, topP = req.sampling.topP),
                )
            }
            assertEquals(listOf("early", "late"), registry.ids())
            val outcome = registry.run(request)
            assertFalse(outcome.aborted)
            assertEquals(2, outcome.executed)
            assertEquals("hello-early-late", outcome.request.messages.single().content)
            assertEquals(0.25, outcome.request.sampling.temperature)
            assertTrue(outcome.failures.isEmpty())

            // A throwing interceptor is isolated; later interceptors still run.
            val failing = registry.register("boom", order = 5) { _ -> error("boom") }
            val isolated = registry.run(request)
            assertEquals(2, isolated.executed)
            assertEquals(1, isolated.failures.size)
            assertEquals("boom", isolated.failures.single().interceptorId)
            assertEquals("interceptor_failed", isolated.failures.single().code)
            assertEquals("hello-early-late", isolated.request.messages.single().content)
            failing.close()

            // Timeout is isolated and recorded without hanging the chain.
            val slow = registry.register("slow", order = 1) { req ->
                delay(5_000)
                GenerationInterceptorResult.proceed(req)
            }
            val timed = registry.run(request, timeoutMs = 30)
            assertEquals(2, timed.executed)
            assertTrue(timed.failures.any { it.interceptorId == "slow" && it.code == "interceptor_timeout" })
            slow.close()

            // Chain length cap stops execution and records the guard failure.
            val capped = registry.register("cap", order = 30) { req -> GenerationInterceptorResult.proceed(req) }
            val limited = registry.run(request, maxChainLength = 2)
            assertEquals(2, limited.executed)
            assertTrue(limited.failures.any { it.code == "chain_limit_exceeded" })
            capped.close()

            // Abort short-circuits subsequent interceptors.
            var afterAbortRan = false
            val afterAbort = registry.register("after-abort", order = 40) { req ->
                afterAbortRan = true
                GenerationInterceptorResult.proceed(req)
            }
            val aborting = registry.register("abort", order = 15) { req ->
                GenerationInterceptorResult.abort(req, "blocked")
            }
            val aborted = registry.run(request)
            assertTrue(aborted.aborted)
            assertEquals("blocked", aborted.abortReason)
            assertFalse(afterAbortRan)
            assertNotNull(initialMessages.single())
            aborting.close(); afterAbort.close(); offEarly.close(); offLate.close()
            assertEquals(0, registry.size())
        }
    }
}
