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
import com.stmini.core.storage.store.BlobFaultInjector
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class StminiAppContainerTest {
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
            assertFalse(session.activate(card, HOST_ORIGIN))
            assertTrue(session.activate(card, "null"))
            assertFalse(session.activate(card, "null"))
            fun authenticate(origin: String) = session.verifiedAuth(card, origin, JsonObject(card.binding() + ("sourceOrigin" to JsonPrimitive(origin))))
            val initial = checkNotNull(authenticate("null"))
            assertEquals(null, authenticate(HOST_ORIGIN))
            fun call(method: String) = Json.parseToJsonElement("""{"requestId":"req","method":"$method","params":{}}""").jsonObject
            val response = session.request(card, initial, call("xiaobai.context.get"))
            assertEquals(BridgeResponseStatus.OK, response.status)
            val approval = session.request(card, initial, call("test.permission"))
            val wire = WebViewBridgeWire.encode(approval)
            assertEquals("APPROVAL_REQUIRED", wire.getValue("status").jsonPrimitive.content)
            assertNotNull(wire.getValue("approvalRequestId").jsonPrimitive.contentOrNull)
            assertEquals(BridgeResponseStatus.PROTOCOL_ERROR, session.request(card, initial, JsonObject(emptyMap())).status)
            assertEquals(null, WebViewBridgeWire.parse("{incomplete:"))

            session.installDocument(card, "second")
            assertEquals(null, authenticate("null"))
            assertTrue(session.activate(card, "null"))
            val current = checkNotNull(authenticate("null"))
            assertEquals(initial.tokenGeneration + 1, current.tokenGeneration)
            assertFalse(initial.frameToken == current.frameToken)
            assertFalse(initial.windowProxyId == current.windowProxyId)
            val raw = """{"requestId":"req","method":"xiaobai.context.get","params":{},"frameId":"${card.id}","scopeEpoch":${session.epoch}}""".toByteArray()
            assertFalse(container.webViewBridge.handleAuthenticatedMessage(initial, raw).status == BridgeResponseStatus.OK)
            session.remove(card.id)
            assertEquals(BridgeResponseStatus.DENIED, container.webViewBridge.handleAuthenticatedMessage(current, raw).status)

            val key = HeightReportTracker.Key(host.id, host.handle.tokenGeneration, session.epoch)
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
            assertTrue((report as DomainResult.Ok).value.compactedCount > 0)
            assertNotNull(report.value.createdEntryId)

            val reloaded = JvmMemoryStore(container.blobStore, container.assetTransactionRunner, clock)
            val atoms = reloaded.listAtoms(MemoryScopeKind.CHAT, persistedChat.summary.id.value)
            assertTrue(atoms is DomainResult.Ok)
            assertTrue((atoms as DomainResult.Ok).value.size >= 3)
            assertEquals(3, generation.get())
        } finally {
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
            assertEquals(false, (container.memoryStore.getCheckpoint(created.summary.id) as DomainResult.Ok).value?.valid)
            assertTrue(container.chatRepository.get((fork as DomainResult.Ok).value.summary.id) is DomainResult.Ok)

            assertTrue(container.memoryStore.saveCheckpoint(checkpoint, 11) is DomainResult.Ok)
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
            assertTrue(container.privateRequestFilter.policy.enabled)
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
                val failCommit = AtomicBoolean(false)
                val clock = object : Clock { override fun nowEpochMs() = 1234L }
                val ids = object : IdGenerator {
                    private var next = 0
                    override fun nextId(prefix: String) = "$prefix-${++next}"
                    override fun nextToken(bytes: Int) = "token"
                }
                val runner = JvmAssetTransactionRunner()
                val store = RecoverableBlobStore(directory, clock, BlobFaultInjector { point ->
                    if (point == "beforeIndexCommit" && failCommit.compareAndSet(true, false)) error("injected durable commit failure")
                })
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
                failCommit.set(true)
                val failed = if (assetKind == "worldbook") resourceFacade.deleteWorldbook(worldbookId) else characterFacade.deleteCharacter(characterId)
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
    fun `authenticated bridge routes variables and XiaobaiX capabilities`() = runBlocking { withTimeout(10_000) {
        val directory = Files.createTempDirectory("stmini-bridge-").toFile()
        try {
            val container = StminiAppContainer(directory)
            val registration = FrameRegistration.of("frame-1", FrameKind.MESSAGE_FRAME, "https://host.stmini.local", 9, requestedCapabilities = setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get"))
            val handle = (container.webViewBridge.registerFrame(registration) as DomainResult.Ok).value
            val proxyId = "proxy-1"
            assertTrue(container.webViewBridge.bindWindowProxy("frame-1", proxyId))
            val auth = BridgeAuthContext.of(proxyId, "default", "frame-1", handle.frameToken, "https://host.stmini.local", handle.tokenGeneration, OriginAuthMode.STANDARD_ORIGIN)
            suspend fun call(method: String, params: String = "{}", revision: Long = 0): com.stmini.core.model.BridgeResponseEnvelope {
                val payload = "{\"requestId\":\"r-$method\",\"frameId\":\"frame-1\",\"scopeEpoch\":9,\"baseRevision\":$revision,\"method\":\"$method\",\"params\":$params}"
                return container.webViewBridge.handleAuthenticatedMessage(auth, payload.toByteArray())
            }
            assertEquals(setOf("tavern.variables.get", "xiaobai.context.get"), handle.grantedCapabilities.intersect(setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get")))
            val write = call("tavern.variables.replace", "{\"scope\":\"global\",\"variables\":{\"x\":1}}")
            assertEquals(BridgeResponseStatus.APPROVAL_REQUIRED, write.status)
            assertEquals(setOf("tavern.variables.get", "xiaobai.context.get"), handle.grantedCapabilities.intersect(setOf("tavern.variables.get", "tavern.variables.replace", "xiaobai.context.get", "xiaobai.ebook.get")))
            val read = call("tavern.variables.get", "{\"scope\":\"global\"}", 0)
            assertEquals(BridgeResponseStatus.OK, read.status)
            assertFalse(read.payload?.root.toString().contains("x"))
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
            assertEquals(BridgeResponseStatus.DENIED, jsUnsupported.status)
            assertEquals("capability_unsupported", jsUnsupported.errorCode)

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
}
