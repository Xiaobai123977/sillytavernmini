package com.stmini.core.engine.stscript

import com.stmini.core.engine.prompt.OpenAiPreset
import com.stmini.core.engine.prompt.OpenAiPrompt
import com.stmini.core.engine.prompt.OpenAiPromptOrderEntry
import com.stmini.core.engine.prompt.PromptInjectionSpec
import com.stmini.core.engine.prompt.PromptInputs
import com.stmini.core.engine.prompt.PromptManager
import com.stmini.core.engine.prompt.PromptMessage
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.ScriptCommandContext
import com.stmini.core.model.ScriptExecutionResult
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StscriptPromptInjectionStoreTest {
    @Test fun `store isolates chats bounds size and removes ephemeral injections`() {
        val store = StscriptPromptInjectionStore(maxPerChat = 2, maxContentChars = 16)
        val first = store.put("chat-a", StscriptPromptInjection("one", "first", StscriptInjectionPosition.IN_CHAT, depth = 2, role = "assistant", scan = true, ephemeral = true))
        val second = store.put("chat-a", StscriptPromptInjection("two", "second", role = "user"))
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(listOf("one", "two"), store.list("chat-a").map { it.id })
        assertEquals(StscriptInjectionPosition.IN_CHAT, store.get("chat-a", "one")?.position)
        assertEquals("assistant", store.get("chat-a", "one")?.role)
        assertTrue(store.get("chat-a", "one")?.scan == true)
        assertTrue(store.get("chat-a", "one")?.ephemeral == true)
        assertTrue(store.list("chat-b").isEmpty())
        // per-chat cap rejects a third id but allows replacing an existing id
        assertNull(store.put("chat-a", StscriptPromptInjection("three", "third")))
        assertNotNull(store.put("chat-a", StscriptPromptInjection("two", "replaced")))
        assertEquals(listOf("one", "two"), store.list("chat-a").map { it.id })
        assertEquals("replaced", store.get("chat-a", "two")?.value)
        // oversized content rejected
        assertNull(store.put("chat-c", StscriptPromptInjection("big", "x".repeat(17))))
        // ephemeral removal keeps durable ones
        assertEquals(listOf("one"), store.removeEphemeral("chat-a").map { it.id })
        assertEquals(listOf("two"), store.list("chat-a").map { it.id })
        // flush by id then flush all
        assertEquals(1, store.flush("chat-a", "two"))
        assertTrue(store.list("chat-a").isEmpty())
        store.put("chat-a", StscriptPromptInjection("a", "v"))
        store.put("chat-a", StscriptPromptInjection("b", "v"))
        assertEquals(2, store.flush("chat-a"))
        assertTrue(store.list("chat-a").isEmpty())
    }

    @Test fun `store normalizes role and position parsing`() {
        assertEquals(StscriptInjectionPosition.BEFORE, StscriptInjectionPosition.parse("before"))
        assertEquals(StscriptInjectionPosition.IN_CHAT, StscriptInjectionPosition.parse("in_chat"))
        assertEquals(StscriptInjectionPosition.IN_CHAT, StscriptInjectionPosition.parse("chat"))
        assertEquals(StscriptInjectionPosition.NONE, StscriptInjectionPosition.parse("none"))
        assertEquals(StscriptInjectionPosition.AFTER, StscriptInjectionPosition.parse("unknown"))
        assertEquals("system", StscriptPromptInjection.normalizeRole("weird"))
        assertEquals("user", StscriptPromptInjection.normalizeRole(" USER "))
        assertEquals("assistant", StscriptPromptInjection.normalizeRole("assistant"))
    }
}

class StscriptUiBrokerTest {
    @Test fun `headless fallback answers immediately and keeps clipboard background state`() = runBlocking {
        val broker = StscriptUiBroker()
        assertTrue(broker.activeHost() is StscriptUiBroker.FallbackUiHost)
        assertEquals("abc", broker.input(StscriptInputRequest("prompt", defaultValue = "abc")))
        assertEquals(StscriptPopupResult.CONFIRMED, broker.popup(StscriptPopupRequest("message")))
        assertEquals(StscriptPopupResult.CANCELLED, broker.popup(StscriptPopupRequest("message", cancelButton = "No")))
        assertEquals(emptyList<String>(), broker.buttons(StscriptButtonsRequest("msg", listOf(StscriptButtonLabel("A")))))
        broker.clipboardSet("clip")
        assertEquals("clip", broker.clipboardGet())
        assertEquals("bg.png", broker.background("bg.png", "chat-1"))
        assertEquals("bg.png", broker.background(null, "chat-1"))
        assertEquals("", broker.background(null, "chat-2"))
        broker.beep("chat-1")
        assertEquals(1, (broker.activeHost() as StscriptUiBroker.FallbackUiHost).beepCount)
        broker.setInput("draft", "chat-1")
        assertEquals("draft", (broker.activeHost() as StscriptUiBroker.FallbackUiHost).lastInput)
        broker.echo("Title", "notice", "info", 1000, "chat-1")
        assertEquals("notice", (broker.activeHost() as StscriptUiBroker.FallbackUiHost).lastEcho)
        assertNull(broker.pickIcon("chat-1"))
    }

    @Test fun `hanging host is bounded by timeout and falls back`() = runBlocking {
        val hanging = object : StscriptUiHost {
            override suspend fun input(request: StscriptInputRequest): String? {
                awaitCancellation()
            }
        }
        val broker = StscriptUiBroker(timeoutMs = 60L, host = hanging)
        val started = System.nanoTime()
        withTimeout(2000) {
            assertEquals("", broker.input(StscriptInputRequest("prompt", defaultValue = "fallback")))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 1500, "broker must not hang: ${elapsedMs}ms")
    }

    @Test fun `installed fake host receives modal requests and clipboard calls`() = runBlocking {
        var lastInput: StscriptInputRequest? = null
        var lastButtons: StscriptButtonsRequest? = null
        val host = object : StscriptUiHost {
            override suspend fun input(request: StscriptInputRequest): String { lastInput = request; return "typed" }
            override suspend fun buttons(request: StscriptButtonsRequest): List<String> { lastButtons = request; return listOf("B") }
            override suspend fun clipboardGet(): String = "from-host"
        }
        val broker = StscriptUiBroker(host = host)
        assertEquals("typed", broker.input(StscriptInputRequest("p", defaultValue = "d")))
        assertEquals("p", lastInput?.prompt)
        assertEquals(listOf("B"), broker.buttons(StscriptButtonsRequest("m", listOf(StscriptButtonLabel("B")))))
        assertEquals(1, lastButtons?.labels?.size)
        assertEquals("from-host", broker.clipboardGet())
        broker.clearHost()
        assertTrue(broker.activeHost() is StscriptUiBroker.FallbackUiHost)
    }
}

class StscriptExecutorBatch4Test {
    @Test fun `rich bridge receives named arguments closures and calling executor`() = runBlocking {
        var namedReceived: Map<String, String> = emptyMap()
        var closuresReceived = 0
        var callerReceived: StscriptExecutor? = null
        val bridge = object : StscriptHostBridge {
            override suspend fun execute(commandName: String, context: ScriptCommandContext): DomainResult<ScriptExecutionResult> =
                DomainResult.Ok(ScriptExecutionResult("plain", null))
            override suspend fun execute(
                commandName: String,
                context: ScriptCommandContext,
                namedArguments: Map<String, String>,
                closures: Map<String, StscriptClosure>,
                caller: StscriptExecutor?,
            ): DomainResult<ScriptExecutionResult> {
                namedReceived = namedArguments
                closuresReceived = closures.size
                callerReceived = caller
                return DomainResult.Ok(ScriptExecutionResult("rich", null))
            }
        }
        val executor = StscriptExecutor(hostBridge = bridge)
        assertEquals("rich", ok(executor.execute("/inject id=abc position=chat filter={: /pass true :} hello world")))
        assertEquals("abc", namedReceived["id"])
        assertEquals("chat", namedReceived["position"])
        assertEquals(1, closuresReceived)
        assertTrue(callerReceived === executor)
    }

    @Test fun `trimtokens trims both directions with TokenizerEngine`() = runBlocking {
        val executor = StscriptExecutor()
        val engine = TokenizerEngine()
        val text = "one two three four five six seven eight nine ten"
        assertEquals(engine.trimTextToTokens(text, 3, fromStart = false), ok(executor.execute("/trimtokens limit=3 direction=end $text")))
        assertEquals(engine.trimTextToTokens(text, 3, fromStart = true), ok(executor.execute("/trimtokens limit=3 direction=start $text")))
        assertEquals("", ok(executor.execute("/trimtokens limit=0 direction=end $text")))
        assertEquals("short", ok(executor.execute("/trimtokens limit=100 direction=end short")))
        assertEquals(text, ok(executor.execute("/pass $text | /trimtokens limit=1000 direction=start")))
        assertEquals("", ok(executor.execute("/trimtokens limit=3 direction=end")))
    }

    @Test fun `ejs evaluates template strings immediately`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("Hello 3", ok(executor.execute("/ejs Hello <%= 1 + 2 %>")))
        val failure = executor.execute("/ejs <% throw new Error('boom') %>")
        assertTrue(failure is DomainResult.Err)
        assertEquals("ejs_eval_failed", (failure as DomainResult.Err).error.code)
    }

    @Test fun `trimstart and trimend trim to sentence boundaries`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("Second part.", ok(executor.execute("/trimstart First part. Second part.")))
        assertEquals("First part.", ok(executor.execute("/trimend First part. Second unfinished")))
        assertEquals("No boundary here", ok(executor.execute("/trimstart No boundary here")))
        assertEquals("No boundary here", ok(executor.execute("/trimend No boundary here")))
    }

    @Test fun `fuzzy matches first and best candidates`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("up", ok(executor.execute("/fuzzy list=[\"down\",\"left\",\"up\",\"right\"] \"he looks up\"")))
        assertEquals("right", ok(executor.execute("/fuzzy list=[\"left\",\"right\"] threshold=0.5 mode=best \"rigth\"")))
        assertEquals("", ok(executor.execute("/fuzzy list=[\"abc\"] threshold=0 \"zzz\"")))
        assertEquals("", ok(executor.execute("/fuzzy \"hello\"")))
    }

    @Test fun `prompt post processing returns mode or transforms piped text deterministically`() = runBlocking {
        val executor = StscriptExecutor()
        assertEquals("none", ok(executor.execute("/prompt-post-processing")))
        assertEquals("hello", ok(executor.execute("/pass hello | /prompt-post-processing none")))
        assertEquals("hello world", ok(executor.execute("/prompt-post-processing none hello world")))
        assertEquals("hello", ok(executor.execute("/pass hello | /prompt-post-processing single")))
    }

    private fun ok(result: DomainResult<ScriptExecutionResult>): String = when (result) {
        is DomainResult.Ok -> result.value.output.orEmpty()
        is DomainResult.Err -> error("Unexpected error ${result.error.code}: ${result.error.message}")
    }
}

class PromptManagerBatch4Test {
    @Test fun `script injections are placed before after in-chat and skipped for none`() {
        val preset = OpenAiPreset(
            prompts = listOf(
                OpenAiPrompt("system", "Main", "system", "MAIN", true, false, 0, 4, 100, false, true, JsonObject(emptyMap())),
                OpenAiPrompt("chatHistory", "Chat History", "system", "", true, true, 0, 4, 100, false, true, JsonObject(emptyMap())),
            ),
            promptOrder = listOf(OpenAiPromptOrderEntry("system", true), OpenAiPromptOrderEntry("chatHistory", true)),
            raw = JsonObject(emptyMap()),
            unknownFields = JsonObject(emptyMap()),
        )
        val inputs = PromptInputs(
            chatHistory = listOf(PromptMessage("user", JsonPrimitive("u1")), PromptMessage("assistant", JsonPrimitive("a1"))),
            promptInjections = listOf(
                PromptInjectionSpec("b", "BEFORE", "before", 4, "system"),
                PromptInjectionSpec("a", "AFTER", "after", 4, "system"),
                PromptInjectionSpec("c", "INCHAT", "chat", 1, "assistant"),
                PromptInjectionSpec("n", "HIDDEN", "none", 0, "system"),
            ),
        )
        val assembled = PromptManager().assemble(preset, inputs)
        val pairs = assembled.messages.map { message -> message.role to message.content.jsonPrimitive.content }
        assertEquals(listOf("system" to "BEFORE", "system" to "MAIN", "system" to "AFTER", "user" to "u1", "assistant" to "INCHAT", "assistant" to "a1"), pairs)
        assertTrue(assembled.messages.none { it.content.jsonPrimitive.content == "HIDDEN" })
    }

    @Test fun `prompt entry resolution and toggle documents follow preset prompt order`() {
        val manager = PromptManager()
        val root = Json.parseToJsonElement(
            """{"name":"P","prompts":[{"identifier":"main","name":"Main","enabled":true},{"identifier":"jb","name":"Jailbreak","enabled":true}],"prompt_order":[{"character_id":"100001","order":[{"identifier":"main","enabled":true},{"identifier":"jb","enabled":true}]}]}"""
        ).jsonObject
        val preset = com.stmini.core.engine.prompt.OpenAiPresetParser.parse(com.stmini.core.model.RawJsonDocument.fromJsonObject(root))
        assertEquals(listOf(true, true), manager.promptEntryStates(preset).map { it.enabled })
        assertEquals(mapOf("main" to true, "jb" to true), manager.resolvePromptEntryStates(preset, listOf("main"), listOf("Jailbreak")))
        assertTrue(manager.resolvePromptEntryStates(preset, emptyList(), emptyList()).isEmpty())

        val off = manager.updatePromptOrderDocument(root, null, listOf("jb"), emptyList(), "off")
        assertNotNull(off)
        val offOrder = off!!["prompt_order"]!!.jsonArray[0].jsonObject["order"]!!.jsonArray
        assertFalse(offOrder[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
        assertTrue(offOrder[0].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
        // toggling again from the updated doc turns it back on
        val on = manager.updatePromptOrderDocument(off, null, emptyList(), listOf("Jailbreak"), "toggle")
        assertTrue(on!!["prompt_order"]!!.jsonArray[0].jsonObject["order"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
        // no matching target returns null
        assertNull(manager.updatePromptOrderDocument(root, null, listOf("missing"), emptyList(), "on"))
        // a character-specific order entry is updated in place
        val charRoot = Json.parseToJsonElement(
            """{"name":"P","prompts":[{"identifier":"main","name":"Main","enabled":true},{"identifier":"jb","name":"Jailbreak","enabled":true}],"prompt_order":[{"character_id":"100001","order":[{"identifier":"main","enabled":true},{"identifier":"jb","enabled":true}]},{"character_id":"char-1","order":[{"identifier":"main","enabled":true},{"identifier":"jb","enabled":false}]}]}"""
        ).jsonObject
        val charUpdated = manager.updatePromptOrderDocument(charRoot, "char-1", listOf("jb"), emptyList(), "on")
        assertNotNull(charUpdated)
        val orders = charUpdated!!["prompt_order"]!!.jsonArray
        assertEquals("char-1", orders[1].jsonObject["character_id"]!!.jsonPrimitive.content)
        assertTrue(orders[1].jsonObject["order"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
        assertTrue(orders[0].jsonObject["order"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
        // missing prompt_order is created with defaults
        val bareRoot = Json.parseToJsonElement(
            """{"name":"Bare","prompts":[{"identifier":"main","name":"Main","enabled":true},{"identifier":"jb","name":"Jailbreak","enabled":true}]}"""
        ).jsonObject
        val created = manager.updatePromptOrderDocument(bareRoot, null, listOf("jb"), emptyList(), "off")
        assertNotNull(created)
        val createdOrder = created!!["prompt_order"]!!.jsonArray[0].jsonObject
        assertEquals("100001", createdOrder["character_id"]!!.jsonPrimitive.content)
        assertFalse(createdOrder["order"]!!.jsonArray[1].jsonObject["enabled"]!!.jsonPrimitive.booleanOrNull!!)
    }
}
