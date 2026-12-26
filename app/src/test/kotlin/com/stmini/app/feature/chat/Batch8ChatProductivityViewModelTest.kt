package com.stmini.app.feature.chat

import com.stmini.app.di.StminiAppContainer
import com.stmini.app.platform.AppPrefsCodec
import com.stmini.app.platform.CompletionChimePlayer
import com.stmini.core.engine.autocomplete.ChatAutocompleteKind
import com.stmini.core.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private class AutoGroupLlm : LlmClient {
    val callCount = AtomicInteger()
    override fun stream(plan: GenerationPlan, request: LlmRequest): Flow<LlmStreamEvent> = flow {
        val n = callCount.incrementAndGet()
        kotlinx.coroutines.delay(60L)
        emit(LlmStreamEvent.TextDelta("群聊回复$n"))
        emit(LlmStreamEvent.Completed(ProviderId("prov"), PoolEntryId("pool"), "model", "stop", null))
    }
    override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
    override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
}

private class AlwaysReadyResolver : ModelConfigResolver {
    override suspend fun resolvePlan(request: PlanResolveRequest): DomainResult<GenerationPlan> = DomainResult.Ok(
        GenerationPlan.of(
            PlanStatus.READY,
            listOf(ResolvedExecutionTarget.of(PoolEntryId("pool"), ProviderId("prov"), ProviderKind.OPENAI_COMPATIBLE, "https://example.com", OpenAiWireMode.CHAT_COMPLETIONS, "model", emptyMap(), emptySet(), SecretMaterial.of("key"), SamplingConfig.of())),
            AiRoutingConfig(),
        ),
    )
}

class Batch8ChatProductivityViewModelTest {

    @Test fun `ChatGenPreferences codec roundtrip defaults and clamps`() {
        val defaults = AppPrefsCodec.decodeChatGen(null)
        assertFalse(defaults.autoRetryEnabled)
        assertEquals(2, defaults.autoRetryMaxAttempts)
        assertEquals(1500L, defaults.autoRetryDelayMs)
        assertFalse(defaults.completionSoundEnabled)
        assertEquals(3000L, defaults.groupAutoModeDelayMs)
        assertEquals(20, defaults.groupAutoModeMaxTurns)

        val legacy = AppPrefsCodec.decodeChatGen("""{"streamEnabled":false,"maxContextTokens":4096}""")
        assertFalse(legacy.streamEnabled)
        assertEquals(4096, legacy.maxContextTokens)
        assertFalse(legacy.autoRetryEnabled)
        assertEquals(20, legacy.groupAutoModeMaxTurns)

        val custom = ChatGenPreferences(
            autoRetryEnabled = true,
            autoRetryMaxAttempts = 4,
            autoRetryDelayMs = 2500L,
            completionSoundEnabled = true,
            groupAutoModeDelayMs = 1200L,
            groupAutoModeMaxTurns = 33,
        )
        val decoded = AppPrefsCodec.decodeChatGen(AppPrefsCodec.encodeChatGen(custom))
        assertTrue(decoded.autoRetryEnabled)
        assertEquals(4, decoded.autoRetryMaxAttempts)
        assertEquals(2500L, decoded.autoRetryDelayMs)
        assertTrue(decoded.completionSoundEnabled)
        assertEquals(1200L, decoded.groupAutoModeDelayMs)
        assertEquals(33, decoded.groupAutoModeMaxTurns)

        val clamped = AppPrefsCodec.decodeChatGen("""{"autoRetryMaxAttempts":99,"autoRetryDelayMs":10,"groupAutoModeMaxTurns":0,"groupAutoModeDelayMs":999999}""")
        assertEquals(5, clamped.autoRetryMaxAttempts)
        assertEquals(200L, clamped.autoRetryDelayMs)
        assertEquals(1, clamped.groupAutoModeMaxTurns)
        assertEquals(30000L, clamped.groupAutoModeDelayMs)
    }

    @Test fun `ViewModel autocomplete wires real stscript commands macros and quick replies`() = runBlocking {
        val dir = Files.createTempDirectory("batch8-autocomplete").toFile()
        try {
            val container = StminiAppContainer(dir)
            val vm = ChatViewModel(container)
            val slash = vm.autocompleteSuggestions("/regen", 6)
            assertTrue(slash.any { it.kind == ChatAutocompleteKind.SLASH && it.label == "/regenerate" }, "got $slash")

            val macro = vm.autocompleteSuggestions("{{cha", 5)
            assertTrue(macro.any { it.label == "{{char}}" }, "got $macro")

            val xb = vm.autocompleteSuggestions("{{xbget", 7)
            assertTrue(xb.any { it.insertText.startsWith("{{xbgetvar") }, "expected xbgetvar in $xb")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `completion chime callback fires on active Completed when enabled and stays silent for other chats`() = runBlocking {
        val dir = Files.createTempDirectory("batch8-chime").toFile()
        try {
            val container = StminiAppContainer(dir)
            container.updateChatGenPreferences { it.copy(completionSoundEnabled = true) }
            val character = (container.characterFacade.createCharacter("ChimeChar") as DomainResult.Ok).value
            val chatId = (container.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value.summary.id
            val otherId = (container.chatFacade.createSession(character.summary.id, "other") as DomainResult.Ok).value.summary.id
            val vm = ChatViewModel(container)
            var chimeCount = 0
            vm.completionChimeCallback = { chimeCount++ }
            vm.selectChat(chatId)

            vm.onStream(GenerationStreamState.Completed("r1", otherId, MessageId("m1")))
            assertEquals(0, chimeCount)
            vm.onStream(GenerationStreamState.Completed("r2", chatId, MessageId("m2")))
            assertEquals(1, chimeCount)

            container.updateChatGenPreferences { it.copy(completionSoundEnabled = false) }
            vm.onStream(GenerationStreamState.Completed("r3", chatId, MessageId("m3")))
            assertEquals(1, chimeCount)

            // Headless ToneGenerator player must never throw and release idempotently.
            val player = CompletionChimePlayer()
            player.playCompletionChime()
            player.release()
            player.playCompletionChime()
            player.release()
            container.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `group auto mode starts advances to maxTurns stops on switch and on explicit stop`() = runBlocking {
        val dir = Files.createTempDirectory("batch8-automode").toFile()
        try {
            val llm = AutoGroupLlm()
            val container = StminiAppContainer(dir, modelConfigResolverOverride = AlwaysReadyResolver(), llmClientOverride = llm)
            val ch1 = (container.characterFacade.createCharacter("群员A") as DomainResult.Ok).value.summary.id
            val ch2 = (container.characterFacade.createCharacter("群员B") as DomainResult.Ok).value.summary.id
            val group = (container.groupFacade.createGroup("测试群", listOf(ch1, ch2), GroupActivationStrategy.MANUAL) as DomainResult.Ok).value
            val groupChat = (container.chatFacade.createGroupSession(group.summary.id, "群会话") as DomainResult.Ok).value

            container.updateChatGenPreferences {
                it.copy(groupAutoModeMaxTurns = 2, groupAutoModeDelayMs = 500L)
            }
            val vm = ChatViewModel(container)
            vm.selectChat(groupChat.summary.id)
            container.chatFacade.openSession(groupChat.summary.id)

            vm.startGroupAutoMode(groupChat.summary.id)
            assertTrue(vm.state.value.groupAutoModeActive)
            assertEquals(2, vm.state.value.groupAutoModeMaxTurns)

            // Stop explicitly after first turn has run
            withTimeout(5000) {
                while (llm.callCount.get() < 1 || container.chatFacade.isGenerationActive(groupChat.summary.id)) {
                    kotlinx.coroutines.delay(40L)
                }
            }
            vm.stopGroupAutoMode()
            assertFalse(vm.state.value.groupAutoModeActive)
            assertEquals(0, vm.state.value.groupAutoModeTurnCount)
            val countAfterStop = llm.callCount.get()
            kotlinx.coroutines.delay(600L)
            assertTrue(llm.callCount.get() <= countAfterStop + 1)

            // Restart and let it run to maxTurns = 2 then stop itself
            llm.callCount.set(0)
            vm.startGroupAutoMode(groupChat.summary.id)
            withTimeout(8000) {
                while (vm.state.value.groupAutoModeActive) {
                    kotlinx.coroutines.delay(50L)
                }
            }
            assertEquals(2, vm.state.value.groupAutoModeTurnCount)
            assertFalse(vm.state.value.groupAutoModeActive)

            // Switching chatId immediately stops auto-mode
            vm.startGroupAutoMode(groupChat.summary.id)
            assertTrue(vm.state.value.groupAutoModeActive)
            vm.selectChat(groupChat.summary.id)
            assertTrue(vm.state.value.groupAutoModeActive)
            val otherGroupChat = (container.chatFacade.createGroupSession(group.summary.id, "另一个群会话") as DomainResult.Ok).value
            vm.switchChat(otherGroupChat.summary.id)
            assertFalse(vm.state.value.groupAutoModeActive)
            vm.close()
            container.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
