package com.stmini.app.di

import com.stmini.app.webview.BlobUrlRegistry
import com.stmini.app.webview.HeightReportTracker
import com.stmini.app.webview.HOST_ORIGIN
import com.stmini.app.webview.WebViewBridgeWire
import com.stmini.core.model.*
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicInteger

import com.stmini.core.engine.facade.AiGatewayFacadeImpl
import com.stmini.core.engine.facade.CharacterFacadeImpl
import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.facade.GroupFacadeImpl
import com.stmini.core.engine.facade.ResourceFacadeImpl
import com.stmini.core.llm.JvmAiConfigRepository
import com.stmini.core.llm.JvmRequestLogRepository
import com.stmini.core.llm.ModelConfigResolverImpl
import com.stmini.core.llm.OkHttpLlmClient
import com.stmini.core.model.ScopeKey
import com.stmini.core.model.VariableScopeKind
import com.stmini.core.runtime.xiaobaix.XiaobaiStateService
import com.stmini.core.model.MessageId
import com.stmini.core.model.ChatSessionSnapshot
import com.stmini.core.model.DomainResult
import com.stmini.core.model.BridgeAuthContext
import com.stmini.core.model.BridgeResponseStatus
import com.stmini.core.model.FrameKind
import com.stmini.core.model.FrameRegistration
import com.stmini.core.model.OriginAuthMode
import com.stmini.core.model.MemoryScopeKind
import com.stmini.core.model.PageRequest
import com.stmini.core.model.ChatId
import com.stmini.core.model.RecallAtom
import com.stmini.core.model.RecallKind
import com.stmini.core.model.CharacterId
import com.stmini.core.model.Clock
import com.stmini.core.model.IdGenerator
import com.stmini.core.model.WorldbookId
import com.stmini.core.model.PresetKind
import com.stmini.core.storage.memory.JvmMemoryStore
import com.stmini.core.storage.store.RecoverableBlobStore
import com.stmini.core.model.PlanResolveRequest
import com.stmini.core.model.PlanStatus
import com.stmini.core.model.ProviderId
import com.stmini.core.model.SecretMaterial
import com.stmini.core.storage.repository.JvmAssetTransactionRunner
import com.stmini.core.storage.repository.JvmCharacterRepository
import com.stmini.core.storage.repository.JvmChatRepository
import com.stmini.core.storage.repository.JvmGroupRepository
import com.stmini.core.storage.repository.JvmPersonaRepository
import com.stmini.core.storage.repository.JvmPresetRepository
import com.stmini.core.storage.repository.JvmQuickReplyRepository
import com.stmini.core.storage.repository.JvmRegexRepository
import com.stmini.core.storage.repository.JvmSettingsRepository
import com.stmini.core.storage.repository.JvmWorldbookRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class StminiAppContainerTest {
    @Test fun `container triggerSlash writes directly at authenticated epoch`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-trigger-slash-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val bridge = container.webViewBridge
            val spec = FrameRegistration.of("slash-app-frame", FrameKind.MESSAGE_FRAME, "https://appassets.androidplatform.net", 7,
                runtimeId = "slash-runtime", authMode = OriginAuthMode.STANDARD_ORIGIN)
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            assertTrue(bridge.bindWindowProxy(spec.frameId, "slash-proxy"))
            val auth = BridgeAuthContext.of("slash-proxy", spec.runtimeId, spec.frameId, handle.frameToken, "https://appassets.androidplatform.net", handle.tokenGeneration)
            fun request(script: String) = """{"requestId":"slash-request","frameId":"${spec.frameId}","scopeEpoch":7,"method":"tavern.triggerSlash","params":{"script":${JsonPrimitive(script)}}}""".toByteArray()

            val executed = bridge.handleAuthenticatedMessage(auth, request("/setglobalvar phase5a 7"))
            assertTrue((container.extensionApprovalStore.listPending() as DomainResult.Ok).value.isEmpty())
            assertEquals(BridgeResponseStatus.OK, executed.status, executed.errorMessage ?: "triggerSlash did not execute")
            val globalScope = ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "chat-default")
            val atSeven = container.scopedVariableRepository.read(globalScope, 7) as DomainResult.Ok
            assertEquals("7", atSeven.value.data.root.jsonObject["phase5a"]?.jsonPrimitive?.content)
            assertEquals(1, container.scopedVariableRepository.revokeEpoch(7))
            assertTrue(container.scopedVariableRepository.read(globalScope, 7) is DomainResult.Err)
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `webview factory binds independent epochs and closes native frame state`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-webview-runtime-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val revoked = mutableListOf<String>()
            val runtime = container.createWebViewRuntime(revoked::add) { message, cause -> throw AssertionError(message, cause) }
            val second = container.createWebViewRuntime({}) { message, cause -> throw AssertionError(message, cause) }
            val session = runtime.session
            val hook = container.runtimeEpochCoordinator.registerCleanupHook { epoch ->
                runtime.blobs.revokeEpoch(epoch)
                runtime.heights.revokeEpoch(epoch)
            }
            assertTrue(session.epoch != second.session.epoch)
            val host = session.register(session.hostId, FrameKind.HOST, emptySet())
            assertTrue(session.activate(host, HOST_ORIGIN))
            val card = session.register(session.cardId("one"), FrameKind.MESSAGE_FRAME, setOf("xiaobai.context.get"))
            session.installDocument(card, "first")
            assertTrue(session.activate(card, HOST_ORIGIN))
            assertFalse(session.activate(card, HOST_ORIGIN))
            fun authenticate(origin: String) = session.verifiedAuth(card, origin, JsonObject(card.binding() + ("sourceOrigin" to JsonPrimitive(origin))))
            val initial = checkNotNull(authenticate(HOST_ORIGIN))
            assertEquals(null, authenticate("https://wrong.example"))
            fun call(method: String) = Json.parseToJsonElement("""{"requestId":"req","method":"$method","params":{}}""").jsonObject
            val response = session.request(card, initial, call("xiaobai.context.get"))
            assertEquals(BridgeResponseStatus.OK, response.status)
            val direct = session.request(card, initial, call("xiaobai.context.get"))
            assertEquals(BridgeResponseStatus.OK, direct.status)
            assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, session.request(card, initial, JsonObject(emptyMap())).status)
            assertEquals(null, WebViewBridgeWire.parse("{incomplete:"))

            session.installDocument(card, "second")
            assertEquals(null, authenticate(HOST_ORIGIN))
            assertTrue(session.activate(card, HOST_ORIGIN))
            val current = checkNotNull(authenticate(HOST_ORIGIN))
            assertEquals(initial.tokenGeneration + 1, current.tokenGeneration)
            assertFalse(initial.frameToken == current.frameToken)
            assertFalse(initial.windowProxyId == current.windowProxyId)
            val raw = """{"requestId":"req","method":"xiaobai.context.get","params":{},"frameId":"${card.id}","scopeEpoch":${session.epoch}}""".toByteArray()
            assertFalse(container.webViewBridge.handleAuthenticatedMessage(initial, raw).status == BridgeResponseStatus.OK)
            session.remove(card.id)
            assertEquals(BridgeResponseStatus.DENIED, container.webViewBridge.handleAuthenticatedMessage(current, raw).status)

            val key = HeightReportTracker.Key(host.id, session.epoch)
            val report = HeightReportTracker.Report(key, 123, 1, 1)
            assertNotNull(runtime.heights.accept(report))
            val url = "blob:$HOST_ORIGIN/00000000-0000-4000-8000-000000000001"
            assertTrue(runtime.blobs.register(BlobUrlRegistry.Entry(url, host.id, session.epoch, 1, 1)))
            container.runtimeEpochCoordinator.revokeEpoch(session.epoch)
            assertEquals(listOf(url), revoked)
            assertNotNull(runtime.heights.accept(report))
            assertEquals(0, container.extensionFacade.runtimeState.value.activeFrameCount)
            hook.close()
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `stscript host routes character preset group and chat facade commands`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-stscript-host-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val created = container.appStscriptHostBridge.execute("char-create", ScriptCommandContext.of("char-create", listOf("Host character")))
            assertTrue(created is DomainResult.Ok)
            val characterId = CharacterId((created as DomainResult.Ok).value.output!!)
            assertTrue(container.appStscriptHostBridge.execute("char-get", ScriptCommandContext.of("char-get", listOf(characterId.value))) is DomainResult.Ok)
            assertTrue(container.appStscriptHostBridge.execute("char-update", ScriptCommandContext.of("char-update", listOf(characterId.value, "Renamed host character"))) is DomainResult.Ok)
            assertEquals("Renamed host character", (container.characterFacade.getCharacter(characterId) as DomainResult.Ok).value.summary.name)
            val directChat = (container.chatFacade.createSession(characterId) as DomainResult.Ok).value
            val sent = container.appStscriptHostBridge.execute("send", ScriptCommandContext.of("send", listOf("hello from script")))
            assertTrue(sent is DomainResult.Ok, (sent as? DomainResult.Err)?.error?.message ?: "unexpected STscript send result")
            assertTrue(container.chatRepository.get(directChat.summary.id) is DomainResult.Ok)

            val preset = (container.resourceFacade.createPreset("Host preset", PresetKind.OPENAI) as DomainResult.Ok).value
            assertTrue(container.appStscriptHostBridge.execute("instruct-on", ScriptCommandContext.of("instruct-on", listOf(preset.summary.id.value))) is DomainResult.Ok)
            val activePreset = container.appStscriptHostBridge.execute("instruct-state", ScriptCommandContext.of("instruct-state")) as DomainResult.Ok
            assertEquals(preset.summary.id.value, activePreset.value.output)

            val group = (container.groupFacade.createGroup("Host group", listOf(characterId)) as DomainResult.Ok).value
            assertTrue(container.chatFacade.createGroupSession(group.summary.id) is DomainResult.Ok)
            val count = container.appStscriptHostBridge.execute("member-count", ScriptCommandContext.of("member-count")) as DomainResult.Ok
            assertEquals("1", count.value.output)
            val disabled = container.appStscriptHostBridge.execute("member-disable", ScriptCommandContext.of("member-disable", listOf(characterId.value)))
            assertTrue(disabled is DomainResult.Ok)
            assertTrue((container.groupFacade.getGroup(group.summary.id) as DomainResult.Ok).value.disabledMemberIds.contains(characterId))
        } finally {
            directory.deleteRecursively()
        }
    } }

    @Test
    fun `fake model distillation and turn hook persist atoms and compaction reports changed count`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-distill-e2e-").toFile()
        try {
            val clock = object : Clock { override fun nowEpochMs() = 50_000L }
            val plan = GenerationPlan.of(PlanStatus.READY, listOf(ResolvedExecutionTarget.of(
                PoolEntryId("memory-pool"), ProviderId("memory-provider"), ProviderKind.OPENAI_COMPATIBLE,
                "https://memory.example", OpenAiWireMode.CHAT_COMPLETIONS, "memory-model", emptyMap(), emptySet(),
                SecretMaterial.of("test-secret"), SamplingConfig.of())), AiRoutingConfig())
            val resolver = object : ModelConfigResolver {
                override suspend fun resolvePlan(request: PlanResolveRequest) = DomainResult.Ok(plan)
            }
            val generation = AtomicInteger()
            val fakeLlm = object : LlmClient {
                override fun stream(plan: GenerationPlan, request: LlmRequest) = flow {
                    val index = generation.incrementAndGet()
                    emit(LlmStreamEvent.StructuredOutputDelta("""{"atoms":[{"id":"new","kind":"fact","text":"remembered-$index"}]}"""))
                    emit(LlmStreamEvent.Completed(ProviderId("memory-provider"), PoolEntryId("memory-pool"), "memory-model", "stop", null))
                }
                override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
                override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
            }
            val container = StminiAppContainer(directory, resolver, fakeLlm)
            val character = (container.characterFacade.createCharacter("Distillation test") as DomainResult.Ok).value
            val chat = (container.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
            val message = ChatMessage.of(MessageId("distill-message"), "user", "You", null, "I like tea", listOf("I like tea"), 0, false, 10L, RawJsonDocument.empty())
            val seeded = ChatSessionSnapshot.of(chat.summary.copy(messageCount = 1), listOf(message), chat.activePersonaId, chat.boundWorldbookIds)
            val persistedChat = (container.chatRepository.save(seeded, chat.summary.revision) as DomainResult.Ok).value

            val initialDistill = container.memoryFacade.distillMemories(persistedChat.summary.id, message.id)
            assertTrue(initialDistill is DomainResult.Ok, (initialDistill as? DomainResult.Err)?.error?.toString() ?: "unexpected distill result")
            val hook = container.memoryFacade as com.stmini.core.engine.memory.ChatMemoryHook
            assertTrue(hook.onTurnCompleted(persistedChat.summary.id, character.summary.id, persistedChat) is DomainResult.Ok)
            val report = container.memoryFacade.triggerCompaction("chat:${persistedChat.summary.id.value}")
            assertTrue(report is DomainResult.Ok)
            assertEquals(0, (report as DomainResult.Ok).value.compactedCount)

            val reloaded = JvmMemoryStore(container.blobStore, container.assetTransactionRunner, clock)
            val atoms = reloaded.listAtoms(MemoryScopeKind.CHAT, persistedChat.summary.id.value)
            assertTrue(atoms is DomainResult.Ok)
            assertEquals(1, (atoms as DomainResult.Ok).value.size)
            assertEquals(1, generation.get())
        } finally {
            directory.deleteRecursively()
        }
    } }

    @Test
    fun `distillation honors config intervals incremental checkpoint and snapshot conflicts`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-distill-config-").toFile()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        try {
            val plan = GenerationPlan.of(PlanStatus.READY, listOf(ResolvedExecutionTarget.of(
                PoolEntryId("distill-pool"), ProviderId("distill-provider"), ProviderKind.OPENAI_COMPATIBLE,
                "https://memory.example", OpenAiWireMode.CHAT_COMPLETIONS, "memory-model", emptyMap(), emptySet(),
                SecretMaterial.of("test"), SamplingConfig.of())), AiRoutingConfig())
            val resolver = object : ModelConfigResolver { override suspend fun resolvePlan(request: PlanResolveRequest) = DomainResult.Ok(plan) }
            val fake = object : LlmClient {
                override fun stream(plan: GenerationPlan, request: LlmRequest) = flow {
                    val call = calls.incrementAndGet()
                    if (call == 3) { started.complete(Unit); release.await() }
                    emit(LlmStreamEvent.TextDelta("{\"atoms\":[]}"))
                    emit(LlmStreamEvent.Completed(ProviderId("distill-provider"), PoolEntryId("distill-pool"), "memory-model", "stop", null))
                }
                override suspend fun fetchModels(providerId: ProviderId) = DomainResult.Ok(emptyList<RemoteModelInfo>())
                override suspend fun runDiagnostics(providerId: ProviderId, modelId: String?) = DomainResult.Ok(ConnectivityDiagnosticReport.of(providerId, modelId, emptyList(), true))
            }
            val container = StminiAppContainer(directory, resolver, fake)
            val character = (container.characterFacade.createCharacter("Config test") as DomainResult.Ok).value
            val created = (container.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
            fun message(id: String, at: Long) = ChatMessage.of(MessageId(id), "user", "You", null, id, listOf(id), 0, false, at, RawJsonDocument.empty())
            var chat = (container.chatRepository.save(ChatSessionSnapshot.of(created.summary.copy(messageCount = 2), listOf(message("m1", 1), message("m2", 2)), created.activePersonaId, created.boundWorldbookIds), created.summary.revision) as DomainResult.Ok).value
            val scope = "chat:${chat.summary.id.value}"
            assertTrue(container.memoryStore.saveProfile(RecallProfile.of(scope, distillationEnabled = false, distillationIntervalMessages = 2), null) is DomainResult.Ok)
            assertTrue(container.memoryFacade.distillMemories(chat.summary.id) is DomainResult.Err)
            assertEquals(0, calls.get())
            assertTrue(container.memoryStore.saveProfile(RecallProfile.of(scope, version = 2, distillationIntervalMessages = 2), 1) is DomainResult.Ok)
            val firstAutomatic = container.memoryDistiller.distillAutomatically(chat)
            assertTrue(firstAutomatic is DomainResult.Ok, (firstAutomatic as? DomainResult.Err)?.error?.toString() ?: "unexpected automatic result")
            assertEquals(1, calls.get())
            val third = ChatSessionSnapshot.of(chat.summary.copy(messageCount = 3), chat.messages + message("m3", 3), chat.activePersonaId, chat.boundWorldbookIds)
            chat = (container.chatRepository.save(third, chat.summary.revision) as DomainResult.Ok).value
            assertTrue(container.memoryDistiller.distillAutomatically(chat) is DomainResult.Ok)
            assertEquals(1, calls.get())
            assertTrue(container.memoryStore.saveProfile(RecallProfile.of(scope, version = 4, distillationIntervalMessages = 1), 3) is DomainResult.Ok)
            assertTrue(container.memoryDistiller.distillAutomatically(chat) is DomainResult.Ok)
            assertEquals("m3", (container.memoryStore.getCheckpoint(chat.summary.id) as DomainResult.Ok).value?.upToMessageId)
            val fourth = ChatSessionSnapshot.of(chat.summary.copy(messageCount = 4), chat.messages + message("m4", 4), chat.activePersonaId, chat.boundWorldbookIds)
            chat = (container.chatRepository.save(fourth, chat.summary.revision) as DomainResult.Ok).value
            val pending = this.async { container.memoryDistiller.distill(chat.summary.id) }
            started.await()
            assertTrue(container.memoryStore.saveProfile(RecallProfile.of(scope, version = 6, core = "external"), 5) is DomainResult.Ok)
            release.complete(Unit)
            val conflict = pending.await()
            assertTrue(conflict is DomainResult.Err && conflict.error is DomainError.Conflict)
            assertEquals("m3", (container.memoryStore.getCheckpoint(chat.summary.id) as DomainResult.Ok).value?.upToMessageId)
            assertTrue(container.memoryFacade.distillMemories(chat.summary.id, MessageId("does-not-exist")) is DomainResult.Err)
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `real HTTP non-streaming distillation commits memory and indexes embeddings`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-real-memory-http-").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val container = StminiAppContainer(directory)
            val provider = AiProviderConfig.of(ProviderId("http-provider"), "HTTP provider", ProviderKind.OPENAI_COMPATIBLE,
                server.url("/").toString(), OpenAiWireMode.CHAT_COMPLETIONS, secretRef = "http-secret", hasApiKey = true, enabled = true, updatedAtEpochMs = 9)
            assertTrue(container.aiConfigRepository.saveProvider(provider, SecretUpdate.Set(SecretMaterial.of("http-key"))) is DomainResult.Ok)
            assertTrue(container.aiConfigRepository.savePoolEntry(AiPoolEntry.of(PoolEntryId("http-pool"), provider.id,
                "text-embedding-3-small", "Embedding model", priority = 0), SecretUpdate.Keep) is DomainResult.Ok)
            val character = (container.characterFacade.createCharacter("HTTP memory") as DomainResult.Ok).value
            val created = (container.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
            val message = ChatMessage.of(MessageId("http-message"), "user", "You", null, "I prefer tea", listOf("I prefer tea"), 0, false, 10, RawJsonDocument.empty())
            val chat = (container.chatRepository.save(ChatSessionSnapshot.of(created.summary.copy(messageCount = 1), listOf(message), created.activePersonaId, created.boundWorldbookIds), created.summary.revision) as DomainResult.Ok).value
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"choices":[{"message":{"content":"{\"atoms\":[{\"id\":\"new\",\"kind\":\"fact\",\"text\":\"Tea is preferred\"}]}"},"finish_reason":"stop"}]}"""))
            val embedding = (listOf("1.0", "0.0") + List(1534) { "0.0" }).joinToString(",")
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"data":[{"index":0,"embedding":[$embedding]}]}"""))
            val result = container.memoryFacade.distillMemories(chat.summary.id, message.id)
            assertTrue(result is DomainResult.Ok, (result as? DomainResult.Err)?.error?.toString() ?: "distillation failed")
            assertEquals("http-message", (container.memoryStore.getCheckpoint(chat.summary.id) as DomainResult.Ok).value?.upToMessageId)
            assertEquals("/v1/chat/completions", server.takeRequest().path)
            assertTrue(server.takeRequest().path.orEmpty().endsWith("/v1/embeddings"))
            val atom = (container.memoryStore.listAtoms(MemoryScopeKind.CHAT, chat.summary.id.value) as DomainResult.Ok).value.single()
            val vector = container.vectorIndex.search(MemoryScopeKind.CHAT, chat.summary.id.value, EmbeddingVector.of(FloatArray(1536).also { it[0] = 1f }),
                EmbeddingModelIdentity("${provider.id.value}:text-embedding-3-small", provider.updatedAtEpochMs, 1536), 5)
            assertTrue(vector is DomainResult.Ok)
            assertEquals(atom.id, (vector as DomainResult.Ok).value.single().entryId)
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"data":[{"index":0,"embedding":[$embedding]}]}"""))
            val hybrid = container.recallCoordinator.recallForTurn("chat:${chat.summary.id.value}", "tea preference")
            assertTrue(hybrid is DomainResult.Ok)
            assertEquals(atom.id, (hybrid as DomainResult.Ok).value.first().entryId)
            server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
            val fallback = container.recallCoordinator.recallForTurn("chat:${chat.summary.id.value}", "Tea is preferred")
            assertTrue(fallback is DomainResult.Ok)
            assertEquals(atom.id, (fallback as DomainResult.Ok).value.first().entryId)
        } finally {
            server.shutdown()
            directory.deleteRecursively()
        }
    } }

    @Test
    fun `chat facade atomically forks and deletes memory checkpoints`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-chat-memory-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val character = (container.characterFacade.createCharacter("Coordinator test") as DomainResult.Ok).value
            val created = (container.chatFacade.createSession(character.summary.id) as DomainResult.Ok).value
            val message = com.stmini.core.model.ChatMessage.of(MessageId("seed-message"), "user", "You", null, "hello", listOf("hello"), 0, false, 1L, com.stmini.core.model.RawJsonDocument.empty())
            val seeded = ChatSessionSnapshot.of(created.summary.copy(messageCount = 1), listOf(message), created.activePersonaId, created.boundWorldbookIds)
            assertTrue(container.chatRepository.save(seeded, created.summary.revision) is DomainResult.Ok)
            val checkpoint = com.stmini.core.model.MemoryCheckpoint(created.summary.id, "remember", message.id.value, 1, 11)
            assertTrue(container.memoryStore.saveCheckpoint(checkpoint, null) is DomainResult.Ok)

            val fork = container.chatFacade.forkBranch(created.summary.id, message.id, "fork")
            assertTrue(fork is DomainResult.Ok)
            val invalidated = (container.memoryStore.getCheckpoint(created.summary.id) as DomainResult.Ok).value
            assertEquals(false, invalidated?.valid)
            assertTrue(container.chatRepository.get((fork as DomainResult.Ok).value.summary.id) is DomainResult.Ok)

            assertTrue(container.memoryStore.saveCheckpoint(checkpoint, invalidated?.createdAtEpochMs) is DomainResult.Ok)
            assertTrue(container.chatFacade.deleteSession(created.summary.id) is DomainResult.Ok)
            assertTrue(container.chatRepository.get(created.summary.id) is DomainResult.Err)
            assertEquals(false, (container.memoryStore.getCheckpoint(created.summary.id) as DomainResult.Ok).value?.valid)
        } finally {
            directory.deleteRecursively()
        }
    } }

    @Test
    fun `wires storage repositories and recovers temporary store`() {
        val directory = Files.createTempDirectory("stmini-app-container-").toFile()
        try {
            val container = StminiAppContainer(directory)

            assertInstanceOf(JvmAssetTransactionRunner::class.java, container.assetTransactionRunner)
            assertInstanceOf(CharacterFacadeImpl::class.java, container.characterFacade)
            assertInstanceOf(ResourceFacadeImpl::class.java, container.resourceFacade)
            assertInstanceOf(GroupFacadeImpl::class.java, container.groupFacade)
            assertInstanceOf(AiGatewayFacadeImpl::class.java, container.aiGatewayFacade)
            assertInstanceOf(ChatFacadeImpl::class.java, container.chatFacade)
            assertNotNull(container.extensionFacade)
            assertNotNull(container.memoryFacade)
            assertNotNull(container.stscriptExecutor)
            assertNotNull(container.chatMemoryAtomicCoordinator)
            assertInstanceOf(JvmCharacterRepository::class.java, container.characterRepository)
            assertInstanceOf(JvmWorldbookRepository::class.java, container.worldbookRepository)
            assertInstanceOf(JvmPresetRepository::class.java, container.presetRepository)
            assertInstanceOf(JvmRegexRepository::class.java, container.regexRepository)
            assertInstanceOf(JvmQuickReplyRepository::class.java, container.quickReplyRepository)
            assertInstanceOf(JvmPersonaRepository::class.java, container.personaRepository)
            assertInstanceOf(JvmGroupRepository::class.java, container.groupRepository)
            assertInstanceOf(JvmChatRepository::class.java, container.chatRepository)
            assertInstanceOf(JvmSettingsRepository::class.java, container.settingsRepository)
            assertInstanceOf(InMemorySecretStore::class.java, container.secretStore)
            assertInstanceOf(JvmAiConfigRepository::class.java, container.aiConfigRepository)
            assertInstanceOf(JvmRequestLogRepository::class.java, container.requestLogRepository)
            assertInstanceOf(ModelConfigResolverImpl::class.java, container.modelConfigResolver)
            assertInstanceOf(OkHttpLlmClient::class.java, container.llmClient)
            runBlocking { withTimeout(10_000) {
                val secret = SecretMaterial.of("container-test-secret")
                container.secretStore.put("container-test", secret)
                assertEquals("container-test-secret", container.secretStore.get("container-test")?.unsafeReveal())
                assertTrue(container.secretStore.has("container-test"))
                container.secretStore.delete("container-test")
                assertFalse(container.secretStore.has("container-test"))
                assertTrue(container.aiConfigRepository.providers.value.isEmpty())
                assertTrue(container.requestLogRepository.recentLogs.value.isEmpty())
                val plan = (container.modelConfigResolver.resolvePlan(PlanResolveRequest()) as DomainResult.Ok).value
                assertEquals(PlanStatus.UNCONFIGURED, plan.status)
                assertTrue(container.llmClient.fetchModels(ProviderId("missing-provider")) is DomainResult.Err)
            } }
            assertNotNull(container.recoverOnStartup())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `real asset deletion rollback preserves asset and settings references after reload`() = runBlocking { withTimeout(10_000) {
        for (assetKind in listOf("worldbook", "character")) {
            val directory = Files.createTempDirectory("stmini-real-rollback-$assetKind-").toFile()
            try {
                val clock = object : Clock { override fun nowEpochMs() = 1234L }
                val ids = object : IdGenerator {
                    private var next = 0
                    override fun nextId(prefix: String) = "$prefix-${++next}"
                    override fun nextToken(bytes: Int) = "token"
                }
                val runner = JvmAssetTransactionRunner()
                val store = RecoverableBlobStore(directory, clock)
                val worldbooks = JvmWorldbookRepository(store, clock, ids, runner)
                val characters = JvmCharacterRepository(store, clock, ids, transactionRunner = runner)
                val settings = JvmSettingsRepository(store, runner)
                val characterId: CharacterId
                val worldbookId: WorldbookId
                if (assetKind == "worldbook") {
                    worldbookId = (worldbooks.create("Referenced book") as DomainResult.Ok).value.summary.id
                    characterId = (characters.create("Reference owner", emptyMap()) as DomainResult.Ok).value.summary.id
                    settings.setGlobalWorldbookEnabled(worldbookId, true, settings.activeWorldbookState.value.revision)
                } else {
                    worldbookId = (worldbooks.create("Character reference") as DomainResult.Ok).value.summary.id
                    characterId = (characters.create("Referenced character", emptyMap()) as DomainResult.Ok).value.summary.id
                    settings.setCharacterWorldbookBindings(characterId, listOf(worldbookId), settings.activeWorldbookState.value.revision)
                }
                val characterFacade = CharacterFacadeImpl(characters, settings, runner)
                val resourceFacade = ResourceFacadeImpl(worldbooks, JvmPresetRepository(store, clock, ids, runner), JvmRegexRepository(store, clock, ids, runner), JvmQuickReplyRepository(store, clock, ids, runner), JvmPersonaRepository(store, clock, ids, runner), settings, runner)
                val failed = runner.inTransaction {
                    if (assetKind == "worldbook") {
                        worldbooks.delete(worldbookId)
                        settings.removeWorldbookReferences(worldbookId)
                    } else {
                        characters.delete(characterId)
                        settings.removeCharacterReferences(characterId)
                    }
                    DomainResult.Err(DomainError.Validation("forced_rollback", "rollback after participant mutation"))
                }
                assertTrue(failed is DomainResult.Err)
                assertTrue(if (assetKind == "worldbook") worldbooks.get(worldbookId) is DomainResult.Ok else characters.get(characterId) is DomainResult.Ok, "asset missing after rollback for $assetKind")
                assertTrue(if (assetKind == "worldbook") worldbookId in settings.activeWorldbookState.value.globalEnabledIds else worldbookId in settings.activeWorldbookState.value.characterBindings[characterId].orEmpty())

                val reloadedStore = RecoverableBlobStore(directory, clock)
                reloadedStore.recoverOnStartup()
                val reloadedWorldbooks = JvmWorldbookRepository(reloadedStore, clock, ids)
                val reloadedCharacters = JvmCharacterRepository(reloadedStore, clock, ids)
                val reloadedSettings = JvmSettingsRepository(reloadedStore)
                assertTrue(if (assetKind == "worldbook") reloadedWorldbooks.get(worldbookId) is DomainResult.Ok else reloadedCharacters.get(characterId) is DomainResult.Ok)
                assertTrue(if (assetKind == "worldbook") worldbookId in reloadedSettings.activeWorldbookState.value.globalEnabledIds else worldbookId in reloadedSettings.activeWorldbookState.value.characterBindings[characterId].orEmpty())
            } finally { directory.deleteRecursively() }
        }
    } }

    @Test
    fun `card frame remains bound to chat A after active chat switches to chat B`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-card-chat-scope-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val character = (container.characterFacade.createCharacter("Chat scope") as DomainResult.Ok).value
            val chatA = (container.chatFacade.createSession(character.summary.id, "chat A") as DomainResult.Ok).value
            val chatB = (container.chatFacade.createSession(character.summary.id, "chat B") as DomainResult.Ok).value
            assertTrue(container.chatFacade.openSession(chatA.summary.id) is DomainResult.Ok)
            val registration = FrameRegistration.of("card-chat-a", FrameKind.MESSAGE_FRAME, "https://appassets.androidplatform.net", 501,
                chatId = chatA.summary.id, requestedCapabilities = setOf("tavern.variables.get"), runtimeId = "runtime", authMode = OriginAuthMode.STANDARD_ORIGIN)
            val handle = (container.webViewBridge.registerFrame(registration) as DomainResult.Ok).value
            assertTrue(container.webViewBridge.bindWindowProxy(registration.frameId, "proxy"))
            val auth = BridgeAuthContext.of("proxy", "runtime", registration.frameId, handle.frameToken, "https://appassets.androidplatform.net", handle.tokenGeneration, OriginAuthMode.STANDARD_ORIGIN)
            fun call(chatId: ChatId) = "{\"requestId\":\"read-${chatId.value}\",\"frameId\":\"card-chat-a\",\"scopeEpoch\":501,\"baseRevision\":0,\"method\":\"tavern.variables.get\",\"params\":{\"scope\":\"chat\",\"chat_id\":\"${chatId.value}\"}}"
            assertEquals(BridgeResponseStatus.OK, container.webViewBridge.handleAuthenticatedMessage(auth, call(chatA.summary.id).toByteArray()).status)
            assertTrue(container.chatFacade.openSession(chatB.summary.id) is DomainResult.Ok)
            assertEquals(BridgeResponseStatus.DENIED, container.webViewBridge.handleAuthenticatedMessage(auth, call(chatA.summary.id).toByteArray()).status)
            assertEquals(BridgeResponseStatus.DENIED, container.webViewBridge.handleAuthenticatedMessage(auth, call(chatB.summary.id).toByteArray()).status)
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `authenticated bridge routes variables and XiaobaiX capabilities`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-bridge-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val registration = FrameRegistration.of("frame-1", FrameKind.MESSAGE_FRAME, "https://appassets.androidplatform.net", 9, requestedCapabilities = setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get"))
            val handle = (container.webViewBridge.registerFrame(registration) as DomainResult.Ok).value
            val proxyId = "proxy-1"
            assertTrue(container.webViewBridge.bindWindowProxy("frame-1", proxyId))
            val auth = BridgeAuthContext.of(proxyId, "default", "frame-1", handle.frameToken, "https://appassets.androidplatform.net", handle.tokenGeneration, OriginAuthMode.STANDARD_ORIGIN)
            suspend fun call(method: String, params: String = "{}", revision: Long = 0): com.stmini.core.model.BridgeResponseEnvelope {
                val payload = "{\"requestId\":\"r-$method\",\"frameId\":\"frame-1\",\"scopeEpoch\":9,\"baseRevision\":$revision,\"method\":\"$method\",\"params\":$params}"
                return container.webViewBridge.handleAuthenticatedMessage(auth, payload.toByteArray())
            }
            assertEquals(setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get"), handle.grantedCapabilities.intersect(setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get")))
            val write = call("tavern.variables.replace", "{\"scope\":\"global\",\"variables\":{\"x\":1}}")
            assertEquals(BridgeResponseStatus.OK, write.status)
            val read = call("tavern.variables.get", "{\"scope\":\"global\"}", 0)
            assertEquals(BridgeResponseStatus.OK, read.status)
            assertTrue(read.payload?.root.toString().contains("x"))
            val excluded = call("xiaobai.ebook.get")
            assertFalse(excluded.status == BridgeResponseStatus.OK)
            assertTrue(excluded.errorCode == null || excluded.errorCode == "capability_unsupported")
            val allowed = call("xiaobai.context.get")
            assertEquals(BridgeResponseStatus.OK, allowed.status)

            val stateWrite = container.xiaobaiStateService.writeNamespace("default", XiaobaiStateService.STATE3_NAMESPACE, 9, 0,
                com.stmini.core.model.RawJsonDocument.fromJsonString("{\"saved\":true}"))
            assertTrue(stateWrite is DomainResult.Ok)
            val stateRead = container.xiaobaiStateService.readNamespace("default", XiaobaiStateService.STATE3_NAMESPACE, 9)
            assertTrue((stateRead as DomainResult.Ok).value.value.toString().contains("saved"))
            val routedState = container.xiaobaiXRouter.route(auth, com.stmini.core.model.BridgeRequestEnvelope.of(
                "state-read", "frame-1", "xiaobai.state.get", 9, 1,
                com.stmini.core.model.RawJsonDocument.fromJsonString("{\"extensionId\":\"default\",\"namespace\":\"lwb-state3\"}"),
                tokenGeneration = handle.tokenGeneration))
            assertEquals(BridgeResponseStatus.OK, routedState.status)
            assertTrue(routedState.payload?.root.toString().contains("saved"))

            val extensionScope = ScopeKey.of(VariableScopeKind.EXTENSION, extensionId = "default")
            val variableWrite = container.scopedVariableRepository.write(extensionScope, 9, 0, RawJsonDocument.fromJsonString("{\"user\":{\"name\":\"Mira\",\"level\":3}}"))
            assertTrue(variableWrite is DomainResult.Ok)
            suspend fun routeX(method: String, params: String) = container.xiaobaiXRouter.route(auth, BridgeRequestEnvelope.of(
                "x-$method", "frame-1", method, 9, 0, RawJsonDocument.fromJsonString(params), tokenGeneration = handle.tokenGeneration))
            val variableResult = routeX("xiaobai.vars.get", "{\"path\":\"user.level\"}")
            assertEquals(BridgeResponseStatus.OK, variableResult.status)
            assertEquals("3", variableResult.payload?.root.toString())
            val resolvedMacro = routeX("xiaobai.resolve", "{\"text\":\"level={{xbgetvar::user.level}}\"}")
            assertTrue(resolvedMacro.payload?.root.toString().contains("level=3"))

            val worldbookImport = routeX("xiaobai.worldbook.import", "{\"name\":\"Bridge book\",\"document\":\"{\\\"entries\\\":[{\\\"id\\\":\\\"e1\\\",\\\"content\\\":\\\"one\\\"}],\\\"originalData\\\":{\\\"source\\\":true}}\"}")
            assertEquals(BridgeResponseStatus.OK, worldbookImport.status)
            val importedId = (worldbookImport.payload?.root as? kotlinx.serialization.json.JsonObject)?.get("worldbookId")?.jsonPrimitive?.contentOrNull
            assertNotNull(importedId)
            val worldbookExport = routeX("xiaobai.worldbook.get", "{\"worldbookId\":\"$importedId\"}")
            assertTrue(worldbookExport.payload?.root.toString().contains("originalData"))

            val vareventSource = """<varevent>[event.high]
condition: var("user.level") >= 2
display: "High level"
</varevent>"""
            val evaluated = routeX("xiaobai.varevent.evaluate", kotlinx.serialization.json.JsonObject(mapOf("source" to kotlinx.serialization.json.JsonPrimitive(vareventSource))).toString())
            assertEquals(BridgeResponseStatus.OK, evaluated.status)
            assertTrue(evaluated.payload?.root.toString().contains("High level"))
            val jsSource = """<varevent>[event.js]
js_execute: "alert(1)"
</varevent>"""
            val jsUnsupported = routeX("xiaobai.varevent.evaluate", kotlinx.serialization.json.JsonObject(mapOf("source" to kotlinx.serialization.json.JsonPrimitive(jsSource))).toString())
            assertEquals(BridgeResponseStatus.OK, jsUnsupported.status)

            val noModel = container.memoryFacade.distillMemories(ChatId("unconfigured-chat"), null)
            assertTrue(noModel is DomainResult.Err)
            assertEquals("memory_model_unavailable", (noModel as DomainResult.Err).error.code)
            val noModelCompaction = container.memoryFacade.triggerCompaction("chat:unconfigured-chat")
            assertTrue(noModelCompaction is DomainResult.Err)
            val abort = container.stscriptExecutor.execute("/abort")
            assertTrue(abort is DomainResult.Ok)

            val cleanupEpochs = mutableListOf<Long>()
            container.runtimeEpochCoordinator.registerCleanupHook { cleanupEpochs += it }
            container.xiaobaiContextBridge.registerFrame("frame-1", 9)
            assertTrue(container.scopedVariableRepository.read(ScopeKey.of(VariableScopeKind.GLOBAL, scopeId = "global"), 9) is DomainResult.Ok)
            container.runtimeEpochCoordinator.revokeEpoch("9")
            assertEquals(listOf(9L), cleanupEpochs)
            assertEquals(0, container.webViewBridge.activeFrameCount())
            assertEquals(0, container.xiaobaiContextBridge.pendingCount("frame-1", 9))
            assertTrue(container.extensionDocumentStore.read("default", XiaobaiStateService.STATE3_NAMESPACE, 9) is DomainResult.Err)
            assertTrue(container.extensionDocumentStore.read("default", XiaobaiStateService.STATE3_NAMESPACE, 10) is DomainResult.Ok)

            val atom = RecallAtom.of("memory-1", MemoryScopeKind.GLOBAL, "global", RecallKind.FACT, "Tea is preferred", createdAtEpochMs = 1, updatedAtEpochMs = 1)
            assertTrue(container.memoryFacade.saveRecallAtom(atom, null) is DomainResult.Ok)
            val memories = container.memoryFacade.listRecallAtoms(MemoryScopeKind.GLOBAL, "global", PageRequest(limit = 20))
            assertEquals(1, (memories as DomainResult.Ok).value.items.size)
            assertTrue(container.chatMemoryAtomicCoordinator.deleteChatAndClearMemory(ChatId("missing")) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `phase7 slice1 deleteSwipe persona worldbook scan params and embedding selection persist`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-p7-s1-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val ch = (container.characterFacade.createCharacter("Aria") as DomainResult.Ok).value
            val wb = (container.resourceFacade.createWorldbook("Lore") as DomainResult.Ok).value
            val wbDoc = RawJsonDocument.fromJsonString("""{"name":"Lore","scan_depth":6,"token_budget":512,"recursive_scanning":true,"case_sensitive":true,"entries":{"0":{"uid":"0","key":["AncientKey"],"content":"LORE_SECRET","constant":false,"position":0}}}""")
            val wbPatch = FieldPatch.of(wb.summary.revision, listOf(
                FieldPatchOp.of(listOf("scan_depth"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(6))),
                FieldPatchOp.of(listOf("token_budget"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(512))),
                FieldPatchOp.of(listOf("recursive_scanning"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(true))),
                FieldPatchOp.of(listOf("case_sensitive"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(true))),
                FieldPatchOp.of(listOf("entries"), PatchExpected.Present.of((wb.rawDocument.root as JsonObject)["entries"]!!), PatchValue.Set.of((wbDoc.root as JsonObject)["entries"]!!)),
            ))
            assertTrue(container.resourceFacade.patchWorldbook(wb.summary.id, wbPatch) is DomainResult.Ok)

            val persona = (container.resourceFacade.createPersona("Traveler") as DomainResult.Ok).value
            val pPatch = FieldPatch.of(persona.summary.revision, listOf(
                FieldPatchOp.of(listOf("isDefault"), (persona.rawDocument.root as JsonObject)["isDefault"]?.let(PatchExpected.Present::of) ?: PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(true))),
                FieldPatchOp.of(listOf("worldbookId"), PatchExpected.Absent(false), PatchValue.Set.of(JsonPrimitive(wb.summary.id.value))),
            ))
            assertTrue(container.resourceFacade.patchPersona(persona.summary.id, pPatch) is DomainResult.Ok)

            val chat = (container.chatFacade.createSession(ch.summary.id) as DomainResult.Ok).value
            val msgs = listOf(
                ChatMessage.of(MessageId("m1"), "user", "You", null, "AncientKey", listOf("AncientKey"), 0, false, 1L, RawJsonDocument.empty()),
                ChatMessage.of(MessageId("m2"), "assistant", "Aria", ch.summary.id, "v1", listOf("v1", "v2"), 0, false, 2L, RawJsonDocument.empty()),
                ChatMessage.of(MessageId("m3"), "user", "You", null, "filler1", listOf("filler1"), 0, false, 3L, RawJsonDocument.empty()),
                ChatMessage.of(MessageId("m4"), "user", "You", null, "filler2", listOf("filler2"), 0, false, 4L, RawJsonDocument.empty()),
                ChatMessage.of(MessageId("m5"), "user", "You", null, "filler3", listOf("filler3"), 0, false, 5L, RawJsonDocument.empty()),
            )
            assertTrue(container.chatRepository.save(ChatSessionSnapshot.of(chat.summary.copy(messageCount = msgs.size), msgs, null, emptyList()), chat.summary.revision) is DomainResult.Ok)
            val preview = (container.chatFacade.previewPrompt(chat.summary.id) as DomainResult.Ok).value
            assertTrue(wb.summary.id in preview.activeWorldbookIds, "Persona bound worldbook should activate")
            assertTrue(preview.systemMessages.any { it.content.contains("LORE_SECRET") }, "Worldbook scan_depth=6 should match older message")

            assertTrue(container.chatFacade.deleteSwipe(chat.summary.id, MessageId("m2"), 0) is DomainResult.Ok)
            val afterDelete = (container.chatFacade.openSession(chat.summary.id) as DomainResult.Ok).value
            val m2 = afterDelete.messages.first { it.id.value == "m2" }
            assertEquals(listOf("v2"), m2.swipes)
            assertEquals(0, m2.activeSwipeIndex)

            container.saveEmbeddingSelection("prov-x", "embed-custom")
            val reloaded = StminiAppContainer(directory)
            assertEquals("prov-x", reloaded.embeddingSelection.value.providerId)
            assertEquals("embed-custom", reloaded.embeddingSelection.value.modelId)
        } finally { directory.deleteRecursively() }
    } }

    @Test
    fun `phase76 custom font blob backup dynamic switches and namespace preference`() = runBlocking { withTimeout(10_000) {
        val srcDir = Files.createTempDirectory("stmini-p76-src-").toFile()
        val dstDir = Files.createTempDirectory("stmini-p76-dst-").toFile()
        try {
            val fontBytes = byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04)
            val src = StminiAppContainer(srcDir, fontValidator = { it.length() == fontBytes.size.toLong() })
            val imported = (src.importCustomFont("WarmSerif.ttf", fontBytes) as DomainResult.Ok).value
            src.updateDisplayPreferences { it.copy(chatFontId = imported.id, uiFontId = imported.id, chatFontSizeSp = 18f, displayScale = 1.1f) }
            src.updateChatGenPreferences { it.copy(streamEnabled = false, maxContextTokens = 6144, defaultTemperature = 0.72, worldInfoScanDepth = 7) }
            assertNotNull(src.resolveFontFile(imported.id))

            // Export full backup
            val backupBytes = java.io.ByteArrayOutputStream().also { out ->
                assertTrue(src.backupService.export(out) is DomainResult.Ok)
            }.toByteArray()

            // Wipe source font & verify fallback
            assertTrue(src.deleteCustomFont(imported.id) is DomainResult.Ok)
            assertEquals(null, src.displayPreferences.value.chatFontId)
            assertEquals(null, src.displayPreferences.value.uiFontId)
            assertEquals(null, src.resolveFontFile(imported.id))
            assertEquals(null, src.blobStore.read("${StminiAppContainer.CUSTOM_FONT_BLOB_PREFIX}${imported.id}"))

            // Restore into clean destination container
            val dst = StminiAppContainer(dstDir, fontValidator = { true })
            assertTrue(dst.backupService.restore(java.io.ByteArrayInputStream(backupBytes), BackupRestoreMode.OVERWRITE) is DomainResult.Ok)
            assertEquals(imported.id, dst.displayPreferences.value.chatFontId)
            assertEquals(18f, dst.displayPreferences.value.chatFontSizeSp)
            assertEquals(false, dst.chatGenPreferences.value.streamEnabled)
            assertEquals(6144, dst.chatGenPreferences.value.maxContextTokens)
            assertEquals(0.72, dst.chatGenPreferences.value.defaultTemperature)
            val restoredFontFile = dst.resolveFontFile(imported.id)
            assertNotNull(restoredFontFile)
            assertTrue(fontBytes.contentEquals(restoredFontFile!!.readBytes()))

            // Dynamic extension switches and xiaobaiVariablesVersion default namespace
            val bridge = dst.webViewBridge
            val spec = FrameRegistration.of("p76-frame", FrameKind.MESSAGE_FRAME, "https://appassets.androidplatform.net", 11, runtimeId = "p76-rt")
            val handle = (bridge.registerFrame(spec) as DomainResult.Ok).value
            assertTrue(bridge.bindWindowProxy(spec.frameId, "p76-proxy"))
            val auth = BridgeAuthContext.of("p76-proxy", spec.runtimeId, spec.frameId, handle.frameToken, "https://appassets.androidplatform.net", handle.tokenGeneration)
            suspend fun call(method: String, params: String = "{}") =
                bridge.handleAuthenticatedMessage(auth, """{"requestId":"r-$method","frameId":"${spec.frameId}","scopeEpoch":11,"method":"$method","params":$params}""".toByteArray())

            // Disable MVU -> blocks tavern.mvu.* while tavern.variables.get still works
            assertTrue(dst.updateExtensionRuntimeConfig { it.copy(mvuEnabled = false, xiaobaiVariablesVersion = "2.0") } is DomainResult.Ok)
            val mvuBlocked = call("tavern.mvu.get", "{}")
            assertEquals(BridgeResponseStatus.DENIED, mvuBlocked.status)
            assertEquals("extension_disabled", mvuBlocked.errorCode)
            assertEquals(BridgeResponseStatus.OK, call("tavern.variables.get", """{"scope":"global"}""").status)

            // Disable TavernHelper -> blocks all tavern.*
            assertTrue(dst.updateExtensionRuntimeConfig { it.copy(tavernHelperEnabled = false) } is DomainResult.Ok)
            val thBlocked = call("tavern.variables.get", """{"scope":"global"}""")
            assertEquals(BridgeResponseStatus.DENIED, thBlocked.status)
            assertEquals("extension_disabled", thBlocked.errorCode)

            // XiaobaiX default namespace follows version "2.0" -> state2
            assertEquals(BridgeResponseStatus.OK, call("xiaobai.state.set", """{"value":{"v":2}}""").status)
            val s2 = (dst.xiaobaiStateService.readNamespace("p76-rt", XiaobaiStateService.STATE2_NAMESPACE, 11) as DomainResult.Ok).value
            assertTrue(s2.value.toString().contains("2"))

            // Disable XiaobaiX -> blocks xiaobai.* and xiaobaix.*
            assertTrue(dst.updateExtensionRuntimeConfig { it.copy(xiaobaiEnabled = false) } is DomainResult.Ok)
            assertEquals("extension_disabled", call("xiaobai.context.get").errorCode)
            assertEquals("extension_disabled", call("xiaobaix.context.get").errorCode)
        } finally {
            srcDir.deleteRecursively()
            dstDir.deleteRecursively()
        }
    } }
}
