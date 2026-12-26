package com.stmini.core.runtime.tavernhelper

import com.stmini.core.model.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Batch5TavernGenerateApiTest {
    private class RecordingPort : TavernGeneratePort {
        val requests = mutableListOf<TavernGenerateRequest>()
        var events: List<TavernGenerateEvent> = emptyList()
        var result: DomainResult<JsonElement> = DomainResult.Ok(JsonPrimitive("ok"))
        var awaitExternal = false
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = mutableListOf<String>()
        var stopAllCalls = 0

        override suspend fun generate(request: TavernGenerateRequest, onEvent: suspend (TavernGenerateEvent) -> Unit): DomainResult<JsonElement> {
            requests += request
            events.forEach { onEvent(it) }
            if (awaitExternal) {
                started.complete(Unit)
                release.await()
            }
            return result
        }
        override suspend fun stop(generationId: String): Boolean {
            stopped += generationId
            if (!release.isCompleted) release.complete(Unit)
            return true
        }
        override suspend fun stopAll(): Int {
            stopAllCalls += 1
            if (!release.isCompleted) release.complete(Unit)
            return 1
        }
    }

    @Test
    fun `generate parses full request streams events and returns content`() = runBlocking {
        val port = RecordingPort()
        port.events = listOf(
            TavernGenerateEvent("delta", text = "he"),
            TavernGenerateEvent("delta", text = "llo"),
            TavernGenerateEvent("completed", finishReason = "stop"),
        )
        port.result = DomainResult.Ok(JsonPrimitive("hello"))
        val forwarded = mutableListOf<Pair<String, TavernGenerateEvent>>()
        val service = TavernGenerateApiService(
            port = port,
            eventSink = { frameId, scopeEpoch, event, request ->
                forwarded += (frameId + ":" + scopeEpoch + ":" + request.generationId) to event
            },
        )
        val router = TavernHelperRouter(generateApi = service)
        val auth = b5Auth()
        val params = b5Params("""
            {
              "user_input":"hello",
              "generation_id":"gen-fixed",
              "should_stream":true,
              "max_chat_history":3,
              "overrides":{"char_description":"D"},
              "injects":[{"id":"i1","content":"inj","position":"in_chat","depth":1,"role":"user"}],
              "custom_api":{"apiurl":"https://api.example.test/v1","key":"k","model":"m","temperature":0.5,"max_tokens":128},
              "image":"data:image/png;base64,AAAA",
              "tools":[{"type":"function","function":{"name":"toolA","description":"desc","parameters":{"type":"object"}}}],
              "tool_choice":"required"
            }
        """.trimIndent())
        val result = router.route(auth, b5Request("tavern.generate", params, scopeEpoch = 9))
        assertEquals("hello", result.b5Value().jsonPrimitive.content)
        val request = port.requests.single()
        assertEquals(TavernGenerateMode.GENERATE, request.mode)
        assertEquals("gen-fixed", request.generationId)
        assertEquals("hello", request.userInput)
        assertTrue(request.shouldStream)
        assertEquals(3, request.maxChatHistory)
        assertEquals("D", request.overrides!!["char_description"]!!.jsonPrimitive.content)
        assertEquals(1, request.injects.size)
        assertEquals("i1", request.injects[0].id)
        assertEquals("chat", request.injects[0].position)
        assertEquals("https://api.example.test/v1", request.customApi!!.apiUrl)
        assertEquals("k", request.customApi!!.key)
        assertEquals("m", request.customApi!!.model)
        assertEquals(0.5, request.customApi!!.temperature)
        assertEquals(128, request.customApi!!.maxTokens)
        assertEquals(1, request.images.size)
        assertEquals("image/png", request.images[0].mimeType)
        assertEquals("AAAA", request.images[0].base64)
        assertEquals(1, request.tools.size)
        assertEquals("toolA", request.tools[0].name)
        assertEquals("required", request.toolChoice!!.mode)
        assertEquals("stop", forwarded.last().second.finishReason)
        assertEquals("frame:9:gen-fixed", forwarded.first().first)
        assertEquals(listOf("delta", "delta", "completed"), forwarded.map { it.second.type })
        assertEquals("gen-fixed", service.lastGenerationId)
        val lastGeneration = service.handle("getLastGenerationId", JsonObject(emptyMap()), TavernCallContext("r", "frame", "runtime", 1)) as DomainResult.Ok
        assertEquals("gen-fixed", lastGeneration.value.jsonPrimitive.content)
    }

    @Test
    fun `generateRaw parses ordered prompts system prompt custom api and detailed results`() = runBlocking {
        val port = RecordingPort()
        port.result = DomainResult.Ok(buildJsonObject {
            put("content", "answer")
            put("reasoning", "why")
            put("tool_calls", buildJsonArray { addJsonObject { put("id", "c1"); put("type", "function"); putJsonObject("function") { put("name", "t"); put("arguments", "{}") } } })
        })
        val service = TavernGenerateApiService(port = port)
        val router = TavernHelperRouter(generateApi = service)
        val auth = b5Auth()
        val params = b5Params("""
            {
              "generation_id":"raw-1",
              "system_prompt":"sys",
              "ordered_prompts":["world_info_before",{"role":"user","content":"hi"},"user_input"],
              "user_input":"raw input",
              "should_return_reasoning":true,
              "custom_api":{"apiurl":"https://x.test","source":"anthropic","model":"claude-3"}
            }
        """.trimIndent())
        val result = router.route(auth, b5Request("tavern.generateRaw", params))
        val obj = result.b5Value() as JsonObject
        assertEquals("answer", obj["content"]!!.jsonPrimitive.content)
        assertEquals("why", obj["reasoning"]!!.jsonPrimitive.content)
        assertEquals("c1", obj["tool_calls"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        val request = port.requests.single()
        assertEquals(TavernGenerateMode.GENERATE_RAW, request.mode)
        assertEquals("sys", request.systemPrompt)
        assertEquals("raw input", request.userInput)
        assertEquals(3, request.orderedPrompts.size)
        assertEquals("world_info_before", request.orderedPrompts[0].placeholder)
        assertEquals("user", request.orderedPrompts[1].role)
        assertEquals("hi", request.orderedPrompts[1].content)
        assertEquals("user_input", request.orderedPrompts[2].placeholder)
        assertEquals("https://x.test", request.customApi!!.apiUrl)
        assertEquals("anthropic", request.customApi!!.source)
        assertEquals("claude-3", request.customApi!!.model)
        assertTrue(request.shouldReturnReasoning)

        val empty = router.route(auth, b5Request("tavern.generateRaw", JsonObject(emptyMap())))
        assertEquals("empty_prompt", empty.b5Error().code)
        val noPort = TavernHelperRouter().route(auth, b5Request("tavern.generateRaw", b5Params("""{"user_input":"x"}""")))
        assertEquals("capability_unsupported", noPort.b5Error().code)
    }

    @Test
    fun `stopGenerationById cancels in-flight generation and reports cancelled result`() = runBlocking {
        val port = RecordingPort().also { it.awaitExternal = true }
        val service = TavernGenerateApiService(port = port)
        val router = TavernHelperRouter(generateApi = service)
        val auth = b5Auth()
        withTimeout(5000) {
            val pending = async(Dispatchers.Default) {
                router.route(auth, b5Request("tavern.generate", b5Params("""{"generation_id":"g-stop","user_input":"x"}""")))
            }
            port.started.await()
            val stopped = router.route(auth, b5Request("tavern.generate.stopGenerationById", b5Params("""{"id":"g-stop"}""")))
            assertTrue(stopped.b5Value().jsonPrimitive.boolean)
            val result = pending.await()
            assertEquals("cancelled", result.b5Error().code)
            assertTrue(port.stopped.contains("g-stop"))
            assertEquals(0, service.activeCount)
        }
        val stopMissing = router.route(auth, b5Request("tavern.generate.stopGenerationById", b5Params("""{"id":"missing"}""")))
        assertFalse(stopMissing.b5Value().jsonPrimitive.boolean)
        val missingId = router.route(auth, b5Request("tavern.generate.stopGenerationById", JsonObject(emptyMap())))
        assertEquals("missing_generation_id", missingId.b5Error().code)
    }

    @Test
    fun `stopAllGeneration cancels every active generation`() = runBlocking {
        val activeNow = MutableStateFlow(0)
        var stopAllCalls = 0
        val port = object : TavernGeneratePort {
            override suspend fun generate(request: TavernGenerateRequest, onEvent: suspend (TavernGenerateEvent) -> Unit): DomainResult<JsonElement> {
                activeNow.value += 1
                try {
                    delay(60_000)
                } finally {
                    activeNow.value -= 1
                }
                return DomainResult.Ok(JsonPrimitive("never"))
            }
            override suspend fun stopAll(): Int { stopAllCalls += 1; return 2 }
        }
        val service = TavernGenerateApiService(port = port)
        val router = TavernHelperRouter(generateApi = service)
        val auth = b5Auth()
        withTimeout(5000) {
            val first = async(Dispatchers.Default) { router.route(auth, b5Request("tavern.generate", b5Params("""{"generation_id":"g1","user_input":"a"}"""))) }
            val second = async(Dispatchers.Default) { router.route(auth, b5Request("tavern.generate", b5Params("""{"generation_id":"g2","user_input":"b"}"""))) }
            while (activeNow.value < 2) delay(5)
            val stopped = router.route(auth, b5Request("tavern.generate.stopAllGeneration"))
            assertEquals(2, (stopped.b5Value() as JsonObject)["stopped"]!!.jsonPrimitive.int)
            assertEquals("cancelled", first.await().b5Error().code)
            assertEquals("cancelled", second.await().b5Error().code)
            assertEquals(1, stopAllCalls)
            assertEquals(0, service.activeCount)
        }
    }

    @Test
    fun `legacy generate delegate fallback stays compatible when no generate service is wired`() = runBlocking {
        val router = TavernHelperRouter(
            generateDelegate = { _, request ->
                val text = (request.params.root as? JsonObject)?.get("prompt")?.jsonPrimitive?.contentOrNull ?: ""
                DomainResult.Ok(RawJsonDocument.of(JsonPrimitive("delegate:" + text)))
            },
        )
        val result = router.route(b5Auth(), b5Request("tavern.generate", b5Params("""{"prompt":"hello"}""")))
        assertEquals("delegate:hello", result.b5Value().jsonPrimitive.content)
    }
}
