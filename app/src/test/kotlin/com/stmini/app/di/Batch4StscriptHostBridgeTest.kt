package com.stmini.app.di

import com.stmini.app.feature.chat.ChatDraftStore
import com.stmini.app.feature.chat.ChatViewModel
import com.stmini.app.feature.chat.StscriptUiPrompt
import com.stmini.core.engine.stscript.StscriptButtonsRequest
import com.stmini.core.engine.stscript.StscriptInputRequest
import com.stmini.core.engine.stscript.StscriptPopupRequest
import com.stmini.core.engine.stscript.StscriptPopupResult
import com.stmini.core.engine.stscript.StscriptPromptInjectionStore
import com.stmini.core.engine.stscript.StscriptUiBroker
import com.stmini.core.engine.stscript.StscriptUiHost
import com.stmini.core.engine.tokenizer.TokenizerEngine
import com.stmini.core.model.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class Batch4StscriptHostBridgeTest {
    @BeforeEach fun resetShared() {
        StscriptPromptInjectionStore.shared.clearAll()
        StscriptUiBroker.shared.clearHost()
    }

    @AfterEach fun cleanupShared() {
        StscriptPromptInjectionStore.shared.clearAll()
        StscriptUiBroker.shared.clearHost()
    }

    @Test fun `inject list flush filter and ephemeral cleanup flow through preview and gen`() = runBlocking {
        withTempContainer { dir ->
            val llm = CapturingLlm()
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = llm)
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id

            val injected = text(container.stscriptExecutor.execute("/inject id=temp position=chat depth=1 role=assistant ephemeral=true scan=true hidden words"))
            assertEquals("temp", injected)
            val listJson = Json.parseToJsonElement(text(container.stscriptExecutor.execute("/listinjects"))).jsonObject
            val entry = listJson["temp"]!!.jsonObject
            assertEquals("hidden words", entry["value"]!!.jsonPrimitive.content)
            assertEquals("chat", entry["position"]!!.jsonPrimitive.content)
            assertEquals(1, entry["depth"]!!.jsonPrimitive.content.toInt())
            assertEquals("assistant", entry["role"]!!.jsonPrimitive.content)
            assertTrue(entry["scan"]!!.jsonPrimitive.booleanOrNull!!)
            assertTrue(entry["ephemeral"]!!.jsonPrimitive.booleanOrNull!!)
            assertTrue(text(container.stscriptExecutor.execute("/listinjects return=text")).contains("temp: hidden words"))

            // preview consumes the injection without clearing ephemeral
            val preview = ok(container.chatFacade.previewPrompt(chatId))
            assertTrue(preview.conversationMessages.any { it.role == "assistant" && it.content == "hidden words" })
            val gen = text(container.stscriptExecutor.execute("/gen hello"))
            assertEquals("GEN:hello", gen)
            val sentMessages = llm.lastRequest!!.messages
            assertTrue(sentMessages.any { it.role == "assistant" && it.content == "hidden words" }, "prompt build should include injection")
            // ephemeral removed after generation
            assertEquals("{}", text(container.stscriptExecutor.execute("/listinjects")))

            // non-ephemeral + filter closure + flush by id/all
            assertEquals("keep", text(container.stscriptExecutor.execute("/inject id=keep position=after keep-me")))
            assertEquals("fyes", text(container.stscriptExecutor.execute("/inject id=fyes filter={: /pass true :} yes-inject")))
            assertEquals("fno", text(container.stscriptExecutor.execute("/inject id=fno filter={: /pass false :} no-inject")))
            assertEquals("GEN:check", text(container.stscriptExecutor.execute("/gen check")))
            val filteredMessages = llm.lastRequest!!.messages
            assertTrue(filteredMessages.any { it.content == "keep-me" })
            assertTrue(filteredMessages.any { it.content == "yes-inject" })
            assertFalse(filteredMessages.any { it.content == "no-inject" })
            val textList = text(container.stscriptExecutor.execute("/listinjects return=text"))
            assertTrue(textList.contains("fyes"))
            assertTrue(textList.contains("fno"))
            assertEquals("", text(container.stscriptExecutor.execute("/flushinject keep")))
            assertFalse(text(container.stscriptExecutor.execute("/listinjects")).contains("keep"))
            assertEquals("", text(container.stscriptExecutor.execute("/flushinject")))
            assertEquals("{}", text(container.stscriptExecutor.execute("/listinjects")))
        }
    }

    @Test fun `inject scan flag feeds world info activation`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id
            val book = ok(container.resourceFacade.importWorldbook("""{"name":"ScanBook","entries":{"1":{"key":["scanword"],"keysecondary":[],"content":"WI-ACTIVATED","position":0}}}""", "ScanBook"))
            val state = container.resourceFacade.activeWorldbookState.value
            ok(container.resourceFacade.setCharacterWorldbookBindings(character.summary.id, listOf(book.summary.id), state.revision))

            ok(container.stscriptExecutor.execute("/inject id=hit position=none scan=true scanword"))
            val previewHit = ok(container.chatFacade.previewPrompt(chatId))
            assertTrue(previewHit.systemMessages.any { it.content.contains("WI-ACTIVATED") }, previewHit.systemMessages.joinToString { it.content })

            ok(container.stscriptExecutor.execute("/flushinject"))
            ok(container.stscriptExecutor.execute("/inject id=miss position=none scan=false scanword"))
            val previewMiss = ok(container.chatFacade.previewPrompt(chatId))
            assertFalse(previewMiss.systemMessages.any { it.content.contains("WI-ACTIVATED") })
        }
    }

    @Test fun `inject reports clear errors without active chat and filter must be closure`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
            val noChat = container.stscriptExecutor.execute("/inject hello")
            assertTrue(noChat is DomainResult.Err)
            assertEquals("chat_unavailable", (noChat as DomainResult.Err).error.code)
            val character = ok(container.characterFacade.createCharacter("Bob"))
            ok(container.chatFacade.createSession(character.summary.id))
            val badFilter = container.stscriptExecutor.execute("/inject filter=notaclosure hello")
            assertTrue(badFilter is DomainResult.Err)
            assertEquals("stscript.inject_filter_invalid", (badFilter as DomainResult.Err).error.code)
        }
    }

    @Test fun `prompt entry get set and pm render use active preset revision-checked document`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            ok(container.chatFacade.createSession(character.summary.id))
            val raw = """{"name":"PromptTest","prompts":[{"identifier":"main","name":"Main","role":"system","content":"MAIN {{char}}"},{"identifier":"jb","name":"Jailbreak","role":"system","content":"JB RULES"},{"identifier":"chatHistory","name":"Chat History","role":"system","content":"","marker":true}],"prompt_order":[{"character_id":"100001","order":[{"identifier":"main","enabled":true},{"identifier":"jb","enabled":true},{"identifier":"chatHistory","enabled":true}]}]}"""
            val preset = ok(container.resourceFacade.importPreset(raw, PresetKind.OPENAI))
            ok(container.resourceFacade.setActivePreset(preset.summary.id))

            assertEquals("true", text(container.stscriptExecutor.execute("/getpromptentry identifier=main")))
            assertEquals("true", text(container.stscriptExecutor.execute("/getpromptentry identifier=jb")))
            assertEquals("true", text(container.stscriptExecutor.execute("/getpromptentry name=Jailbreak")))
            assertEquals("[true,true]", text(container.stscriptExecutor.execute("/getpromptentry identifier=[\"main\",\"jb\"] return=list")))
            assertEquals("{\"main\":true,\"jb\":true}", text(container.stscriptExecutor.execute("/getpromptentry identifier=[\"main\",\"jb\"] return=dict")))

            assertEquals("", text(container.stscriptExecutor.execute("/setpromptentry identifier=jb off")))
            assertEquals("false", text(container.stscriptExecutor.execute("/getpromptentry identifier=jb")))
            val persistedOff = ok(container.resourceFacade.getPreset(preset.summary.id)).rawDocument.root.jsonObject
            assertFalse(orderEntry(persistedOff, "jb").jsonPrimitive.booleanOrNull!!)
            assertEquals("", text(container.stscriptExecutor.execute("/setpromptentry name=Jailbreak toggle")))
            assertEquals("true", text(container.stscriptExecutor.execute("/getpromptentry identifier=jb")))
            assertEquals("", text(container.stscriptExecutor.execute("/setpromptentry identifier=jb on")))
            assertEquals("true", text(container.stscriptExecutor.execute("/getpromptentry identifier=jb")))
            assertEquals("", text(container.stscriptExecutor.execute("/setpromptentry identifier=missing on")))

            val rendered = text(container.stscriptExecutor.execute("/pm-render"))
            assertTrue(rendered.contains("MAIN Alice"), rendered)
            assertTrue(rendered.contains("JB RULES"), rendered)
        }
    }

    @Test fun `tokens trimtokens and ejs integrate Batch 2 engine`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver("gpt-4o"), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            ok(container.chatFacade.createSession(character.summary.id))
            val engine = TokenizerEngine()
            assertEquals(engine.countTokens("hello world", "gpt-4o", ProviderKind.OPENAI_COMPATIBLE).toString(), text(container.stscriptExecutor.execute("/tokens hello world")))
            val longText = "one two three four five six seven eight nine ten"
            assertEquals(engine.trimTextToTokens(longText, 3, fromStart = false), text(container.stscriptExecutor.execute("/trimtokens limit=3 direction=end $longText")))
            assertEquals(engine.trimTextToTokens(longText, 3, fromStart = true), text(container.stscriptExecutor.execute("/trimtokens limit=3 direction=start $longText")))
            assertEquals("", text(container.stscriptExecutor.execute("/trimtokens limit=0 direction=end $longText")))
            assertEquals("Hello 3", text(container.stscriptExecutor.execute("/ejs Hello <%= 1 + 2 %>")))
        }
    }

    @Test fun `generation commands drive facade and llm and report missing config`() = runBlocking {
        withTempContainer { dir ->
            val llm = CapturingLlm()
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver("gpt-4o"), llmClientOverride = llm)
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id
            val initialCount = ok(container.chatFacade.openSession(chatId)).messages.size

            assertEquals("GEN:hi there", text(container.stscriptExecutor.execute("/gen hi there")))
            assertEquals(initialCount, ok(container.chatFacade.openSession(chatId)).messages.size)
            assertTrue(llm.lastRequest!!.messages.any { it.role == "user" && it.content == "hi there" })

            assertEquals("GEN:hello raw", text(container.stscriptExecutor.execute("/genraw system=\"Be brief\" hello raw")))
            assertEquals("Be brief", llm.lastRequest!!.messages.first().content)
            assertEquals("system", llm.lastRequest!!.messages.first().role)
            assertTrue(llm.lastRequest!!.messages.any { it.role == "user" && it.content == "hello raw" })

            assertEquals("GEN:say something", text(container.stscriptExecutor.execute("/impersonate say something")))
            assertEquals("GEN:ask me", text(container.stscriptExecutor.execute("/ask name=Alice ask me")))
            val unknownAsk = container.stscriptExecutor.execute("/ask name=Missing hello")
            assertTrue(unknownAsk is DomainResult.Err)
            assertEquals("stscript.character_not_found", (unknownAsk as DomainResult.Err).error.code)

            assertEquals("GEN:narrator line", text(container.stscriptExecutor.execute("/sysgen narrator line")))
            val afterSysgen = ok(container.chatFacade.openSession(chatId))
            assertEquals("system", afterSysgen.messages.last().role)
            assertEquals("GEN:narrator line", afterSysgen.messages.last().text)

            val missingPrompt = container.stscriptExecutor.execute("/genraw")
            assertTrue(missingPrompt is DomainResult.Err)
            assertEquals("stscript.prompt_required", (missingPrompt as DomainResult.Err).error.code)
        }
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = UnconfiguredResolver(), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            ok(container.chatFacade.createSession(character.summary.id))
            val gen = container.stscriptExecutor.execute("/gen hello")
            assertTrue(gen is DomainResult.Err)
            val error = (gen as DomainResult.Err).error
            assertTrue(error is DomainError.AuthOrConfig)
            assertEquals("unconfigured", error.code)
            assertTrue(error.message.isNotBlank())
            val raw = container.stscriptExecutor.execute("/genraw hello")
            assertTrue(raw is DomainResult.Err)
            assertEquals("unconfigured", (raw as DomainResult.Err).error.code)
        }
    }

    @Test fun `run resolves quick reply labels set dot labels and blocks recursion`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            ok(container.chatFacade.createSession(character.summary.id))
            ok(container.resourceFacade.importQuickReplySet("""{"name":"TestSet","enabled":true,"qrList":[{"label":"greet","message":"/pass hello-from-qr"},{"label":"chain","message":"/run greet"},{"label":"loop","message":"/run loop"}]}"""))
            assertEquals("hello-from-qr", text(container.stscriptExecutor.execute("/run greet")))
            assertEquals("hello-from-qr", text(container.stscriptExecutor.execute("/run TestSet.greet")))
            assertEquals("hello-from-qr", text(container.stscriptExecutor.execute("/run chain")))
            val missing = container.stscriptExecutor.execute("/run missing")
            assertTrue(missing is DomainResult.Err)
            assertEquals("stscript.qr_not_found", (missing as DomainResult.Err).error.code)
            val loop = withTimeout(5000) { container.stscriptExecutor.execute("/run loop") }
            assertTrue(loop is DomainResult.Err)
            assertEquals("stscript_run_recursion_limit", (loop as DomainResult.Err).error.code)
        }
    }

    @Test fun `ui bridge commands use installed host and fallback never hangs`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver(), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val fake = FakeUiHost()
            StscriptUiBroker.shared.installHost(fake)

            assertEquals("typed", text(container.stscriptExecutor.execute("/input default=abc placeholder=name Enter your name")))
            assertEquals("Enter your name", fake.inputRequest?.prompt)
            assertEquals("abc", fake.inputRequest?.defaultValue)
            assertEquals("name", fake.inputRequest?.placeholder)

            assertEquals("1", text(container.stscriptExecutor.execute("/popup result=true okButton=Yes cancelButton=No Confirm?")))
            fake.popupAnswer = StscriptPopupResult.CANCELLED
            assertEquals("0", text(container.stscriptExecutor.execute("/popup result=true okButton=Yes cancelButton=No Confirm?")))
            assertEquals("Confirm?", text(container.stscriptExecutor.execute("/popup okButton=Yes cancelButton=No Confirm?")))

            assertEquals("B", text(container.stscriptExecutor.execute("/buttons labels=[\"A\",\"B\"] Pick")))
            assertEquals(listOf("A", "B"), fake.buttonsRequest?.labels?.map { it.text })
            fake.buttonsAnswer = listOf("A", "B")
            assertEquals("[\"A\",\"B\"]", text(container.stscriptExecutor.execute("/buttons multiple=true labels=[{\"text\":\"A\"},{\"text\":\"B\"}] Pick")))

            assertEquals("draft text", text(container.stscriptExecutor.execute("/setinput draft text")))
            assertEquals("draft text", fake.setInputText)
            assertEquals("loud", text(container.stscriptExecutor.execute("/echo loud")))
            assertEquals("loud", fake.echoMessage)
            assertEquals("bg.png", text(container.stscriptExecutor.execute("/bg bg.png")))
            assertEquals("bg.png", fake.backgroundValue)
            assertEquals("bg.png", text(container.stscriptExecutor.execute("/bg")))
            assertEquals("", text(container.stscriptExecutor.execute("/beep")))
            assertEquals(1, fake.beepCount)
            assertEquals("", text(container.stscriptExecutor.execute("/clipboard-set cf")))
            assertEquals("cf", text(container.stscriptExecutor.execute("/clipboard-get")))
            assertEquals("true", text(container.stscriptExecutor.execute("/is-mobile")))
            assertEquals("3", text(container.stscriptExecutor.execute("/chat-jump 3")))
            assertEquals(3, fake.jumpFloor)
            assertEquals("", text(container.stscriptExecutor.execute("/chat-reload")))
            assertEquals(chat.summary.id.value, fake.reloadChatId)

            // no host -> deterministic fallback, no hang
            StscriptUiBroker.shared.clearHost()
            assertEquals("fb", text(container.stscriptExecutor.execute("/input default=fb hi")))
            assertEquals("1", text(container.stscriptExecutor.execute("/popup result=true hi")))
            assertEquals("", text(container.stscriptExecutor.execute("/buttons labels=[\"A\"] hi")))
            assertEquals("", text(container.stscriptExecutor.execute("/clipboard-get")))
        }
    }

    @Test fun `chat control commands update session metadata and viewpoints`() = runBlocking {
        withTempContainer { dir ->
            val fake = FakeUiHost()
            StscriptUiBroker.shared.installHost(fake)
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver("gpt-4o"), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id
            val initialSessions = container.chatFacade.sessions.value.size

            assertEquals("", text(container.stscriptExecutor.execute("/renamechat New Name")))
            assertEquals("New Name", text(container.stscriptExecutor.execute("/getchatname")))
            assertEquals("", text(container.stscriptExecutor.execute("/forcesave")))
            assertTrue(text(container.stscriptExecutor.execute("/chat-manager")).contains(chatId.value))

            assertEquals("Alice", text(container.stscriptExecutor.execute("/go Alice")))
            assertEquals(chatId, container.chatFacade.activeSession.value?.summary?.id)

            val tempId = text(container.stscriptExecutor.execute("/tempchat Temp Room"))
            assertTrue(tempId.isNotBlank())
            assertEquals(initialSessions + 1, container.chatFacade.sessions.value.size)
            val active = container.chatFacade.activeSession.value!!
            assertEquals("Temp Room", active.summary.title)
            assertTrue(active.chatMetadata.root.toString().contains("stmini_temporary"))
            assertEquals("", text(container.stscriptExecutor.execute("/chat-render")))
        }
    }

    @Test fun `message chat and remaining facade commands return real results`() = runBlocking {
        withTempContainer { dir ->
            StscriptUiBroker.shared.clearHost()
            val fake = FakeUiHost()
            StscriptUiBroker.shared.installHost(fake)
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver("gpt-4o"), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id

            assertEquals("hello sys", text(container.stscriptExecutor.execute("/sys hello sys")))
            val commentId = text(container.stscriptExecutor.execute("/comment comment body"))
            assertTrue(commentId.isNotBlank())
            assertTrue(text(container.stscriptExecutor.execute("/messages 0-1")).contains("hello sys"))
            assertTrue(text(container.stscriptExecutor.execute("/messages hidden=on 0-1")).contains("comment body"))
            assertTrue(text(container.stscriptExecutor.execute("/messages names=on 0")).contains("System: hello sys"))
            assertEquals("1", text(container.stscriptExecutor.execute("/hide 0")))
            assertEquals("1", text(container.stscriptExecutor.execute("/unhide 0")))
            assertEquals("assistant", text(container.stscriptExecutor.execute("/message-role at=0 assistant")))
            assertEquals("assistant", text(container.stscriptExecutor.execute("/message-role at=0")))
            assertEquals("Bob", text(container.stscriptExecutor.execute("/message-name at=0 Bob")))
            assertEquals("Bob", text(container.stscriptExecutor.execute("/message-name at=0")))
            assertEquals("Narrator", text(container.stscriptExecutor.execute("/sysname Narrator")))
            assertEquals("Narrator", text(container.stscriptExecutor.execute("/sysname")))
            val sentAs = text(container.stscriptExecutor.execute("/sendas name=Alice hi there"))
            assertTrue(sentAs.isNotBlank())

            assertEquals("1", text(container.stscriptExecutor.execute("/addswipe extra swipe")))
            assertEquals("1", text(container.stscriptExecutor.execute("/swipe direction=right")))
            assertEquals("0", text(container.stscriptExecutor.execute("/delswipe 2")))
            assertEquals("1", text(container.stscriptExecutor.execute("/reroll-pick")))
            assertEquals("5", text(container.stscriptExecutor.execute("/reroll-pick 5")))
            assertEquals("", text(container.stscriptExecutor.execute("/single")))
            assertEquals("", text(container.stscriptExecutor.execute("/bubble")))
            assertEquals("", text(container.stscriptExecutor.execute("/flat")))
            assertEquals("false", text(container.stscriptExecutor.execute("/pick-icon")))
            assertEquals("", text(container.stscriptExecutor.execute("/panels")))
            assertEquals("gpt-4o", text(container.stscriptExecutor.execute("/model")))
            assertEquals("openai_compatible", text(container.stscriptExecutor.execute("/api")))
            assertEquals("https://example.com", text(container.stscriptExecutor.execute("/api-url")))
            assertTrue(text(container.stscriptExecutor.execute("/tokenizer")).isNotBlank())
            assertEquals("0", text(container.stscriptExecutor.execute("/chat-jump 0")))
            assertEquals("1", text(container.stscriptExecutor.execute("/delname Bob")))
            assertTrue(ok(container.chatFacade.openSession(chatId)).messages.isNotEmpty())
        }
    }

    @Test fun `chat view model hosts suspended prompts and non-modal ui effects`() = runBlocking {
        withTempContainer { dir ->
            val container = StminiAppContainer(dir, modelConfigResolverOverride = ReadyResolver("gpt-4o"), llmClientOverride = CapturingLlm())
            val character = ok(container.characterFacade.createCharacter("Alice"))
            val chat = ok(container.chatFacade.createSession(character.summary.id))
            val chatId = chat.summary.id
            ChatDraftStore.clear(chatId)
            val vm = ChatViewModel(container)
            vm.selectChat(chatId)
            try {
                var beeped = 0
                vm.beepCallback = { beeped++ }

                val answer = withTimeout(3000) {
                    val deferred = async { StscriptUiBroker.shared.input(StscriptInputRequest("Name?", defaultValue = "d")) }
                    while (vm.state.value.scriptPrompt == null) delay(5)
                    val pending = vm.state.value.scriptPrompt
                    assertTrue(pending is StscriptUiPrompt.Input)
                    assertEquals("Name?", (pending as StscriptUiPrompt.Input).request.prompt)
                    vm.answerScriptInput("Alice")
                    deferred.await()
                }
                assertEquals("Alice", answer)

                val popup = withTimeout(3000) {
                    val deferred = async { StscriptUiBroker.shared.popup(StscriptPopupRequest("Sure?")) }
                    while (vm.state.value.scriptPrompt == null) delay(5)
                    assertTrue(vm.state.value.scriptPrompt is StscriptUiPrompt.Popup)
                    vm.answerScriptPopup(StscriptPopupResult.CONFIRMED)
                    deferred.await()
                }
                assertEquals(StscriptPopupResult.CONFIRMED, popup)

                val selected = withTimeout(3000) {
                    val deferred = async { StscriptUiBroker.shared.buttons(StscriptButtonsRequest("Pick", listOf(com.stmini.core.engine.stscript.StscriptButtonLabel("X")), true)) }
                    while (vm.state.value.scriptPrompt == null) delay(5)
                    assertTrue(vm.state.value.scriptPrompt is StscriptUiPrompt.Buttons)
                    vm.answerScriptButtons(listOf("X"))
                    deferred.await()
                }
                assertEquals(listOf("X"), selected)

                assertEquals("draft", text(container.stscriptExecutor.execute("/setinput draft")))
                assertEquals("draft", ChatDraftStore.get(chatId))
                assertEquals("draft", vm.state.value.scriptDraftText)
                assertEquals("loud", text(container.stscriptExecutor.execute("/echo loud")))
                assertEquals("loud", vm.state.value.scriptNotice)
                assertEquals("bg1", text(container.stscriptExecutor.execute("/bg bg1")))
                assertEquals("bg1", text(container.stscriptExecutor.execute("/bg")))
                assertEquals("", text(container.stscriptExecutor.execute("/beep")))
                assertEquals(1, vm.state.value.scriptBeepCount)
                assertEquals(1, beeped)
                assertEquals("", text(container.stscriptExecutor.execute("/clipboard-set clip")))
                assertEquals("clip", text(container.stscriptExecutor.execute("/clipboard-get")))
                assertEquals("2", text(container.stscriptExecutor.execute("/chat-jump 2")))
                assertEquals(2, vm.state.value.scriptChatJumpFloor)
                assertEquals("", text(container.stscriptExecutor.execute("/chat-reload")))
                assertEquals(1, vm.state.value.scriptReloadTick)
                assertEquals("", text(container.stscriptExecutor.execute("/single")))
                assertEquals("single", vm.state.value.scriptChatDisplayMode)
                assertEquals("", text(container.stscriptExecutor.execute("/panels")))
                assertEquals(1, vm.state.value.scriptPanelsTick)
            } finally {
                vm.detachUiHost()
            }
        }
    }

    private suspend fun <T> withTempContainer(block: suspend (File) -> T): T {
        val dir = Files.createTempDirectory("batch4-stscript-").toFile()
        return try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun <T> ok(result: DomainResult<T>): T = when (result) {
        is DomainResult.Ok -> result.value
        is DomainResult.Err -> error("Unexpected error ${result.error.code}: ${result.error.message}")
    }

    private fun text(result: DomainResult<ScriptExecutionResult>): String = when (result) {
        is DomainResult.Ok -> result.value.output.orEmpty()
        is DomainResult.Err -> error("Unexpected error ${result.error.code}: ${result.error.message}")
    }

    private fun orderEntry(root: JsonObject, identifier: String): JsonPrimitive {
        val order = root["prompt_order"]!!.jsonArray[0].jsonObject["order"]!!.jsonArray
        return order.map { it.jsonObject }.first { it["identifier"]!!.jsonPrimitive.content == identifier }["enabled"]!!.jsonPrimitive
    }

    private class ReadyResolver(private val model: String = "gpt-4o") : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(
                PlanStatus.READY,
                listOf(
                    ResolvedExecutionTarget.of(
                        PoolEntryId("pool"), ProviderId("provider"), ProviderKind.OPENAI_COMPATIBLE,
                        "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, model, emptyMap(), emptySet(),
                        SecretMaterial.of("secret"), SamplingConfig.of(),
                    ),
                ),
                AiRoutingConfig(),
            ),
        )
    }

    private class UnconfiguredResolver : ModelConfigResolver {
        override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
            GenerationPlan.of(PlanStatus.UNCONFIGURED, emptyList(), AiRoutingConfig(), "No providers configured"),
        )
    }

    private class CapturingLlm : LlmClient {
        @Volatile
        var lastRequest: LlmRequest? = null
        override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
            lastRequest = request
            val lastUser = request.messages.lastOrNull { it.role == "user" }?.content ?: request.messages.lastOrNull()?.content.orEmpty()
            emit(LlmStreamEvent.TextDelta("GEN:$lastUser"))
            emit(LlmStreamEvent.Completed(ProviderId("provider"), PoolEntryId("pool"), "gpt-4o", "stop", null))
        }
        override suspend fun fetchModels(providerId: ProviderId): DomainResult<List<RemoteModelInfo>> = DomainResult.Ok(emptyList())
        override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?): DomainResult<ConnectivityDiagnosticReport> =
            DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
    }

    private class FakeUiHost : StscriptUiHost {
        var inputRequest: StscriptInputRequest? = null
        var inputAnswer: String = "typed"
        var popupAnswer: StscriptPopupResult = StscriptPopupResult.CONFIRMED
        var buttonsRequest: StscriptButtonsRequest? = null
        var buttonsAnswer: List<String> = listOf("B")
        var setInputText: String? = null
        var echoMessage: String? = null
        var echoTitle: String? = null
        var backgroundValue: String? = null
        var beepCount: Int = 0
        var clipboard: String = ""
        var jumpFloor: Int? = null
        var reloadChatId: String? = null
        var panelsCount: Int = 0
        var displayMode: String? = null

        override suspend fun input(request: StscriptInputRequest): String { inputRequest = request; return inputAnswer }
        override suspend fun popup(request: StscriptPopupRequest): StscriptPopupResult = popupAnswer
        override suspend fun buttons(request: StscriptButtonsRequest): List<String> { buttonsRequest = request; return buttonsAnswer }
        override suspend fun setInput(text: String, chatId: String?) { setInputText = text }
        override suspend fun echo(title: String?, message: String, severity: String, timeoutMs: Long?, chatId: String?) { echoTitle = title; echoMessage = message }
        override suspend fun background(value: String?, chatId: String?): String { if (value != null) backgroundValue = value; return backgroundValue.orEmpty() }
        override suspend fun beep(chatId: String?) { beepCount++ }
        override suspend fun clipboardGet(): String = clipboard
        override suspend fun clipboardSet(text: String) { clipboard = text }
        override suspend fun chatJump(chatId: String?, floor: Int) { jumpFloor = floor }
        override suspend fun chatReload(chatId: String?) { reloadChatId = chatId }
        override suspend fun showPanels(chatId: String?) { panelsCount++ }
        override suspend fun pickIcon(chatId: String?): String? = null
        override suspend fun setChatDisplayMode(mode: String, chatId: String?) { displayMode = mode }
    }
}
