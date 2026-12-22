package com.stmini.app.di

import com.stmini.core.engine.facade.AiGatewayFacadeImpl
import com.stmini.core.engine.facade.CharacterFacadeImpl
import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.facade.GroupFacadeImpl
import com.stmini.core.engine.facade.ResourceFacadeImpl
import com.stmini.core.llm.JvmAiConfigRepository
import com.stmini.core.llm.JvmRequestLogRepository
import com.stmini.core.llm.ModelConfigResolverImpl
import com.stmini.core.llm.OkHttpLlmClient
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonPrimitive

class StminiAppContainerTest {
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
            val write = call("tavern.variables.replace", "{\"scope\":\"global\",\"variables\":{\"x\":1}}")
            assertEquals(BridgeResponseStatus.OK, write.status)
            val read = call("tavern.variables.get", "{\"scope\":\"global\"}", 1)
            assertEquals(BridgeResponseStatus.OK, read.status)
            assertTrue(read.payload?.root.toString().contains("x"))
            val excluded = call("xiaobai.ebook.get")
            assertEquals("capability_unsupported", excluded.errorCode)
            assertEquals(BridgeResponseStatus.INTERNAL_ERROR, excluded.status)
            val allowed = call("xiaobai.context.get")
            assertEquals(BridgeResponseStatus.OK, allowed.status)

            val atom = RecallAtom.of("memory-1", MemoryScopeKind.GLOBAL, "global", RecallKind.FACT, "Tea is preferred", createdAtEpochMs = 1, updatedAtEpochMs = 1)
            assertTrue(container.memoryFacade.saveRecallAtom(atom, null) is DomainResult.Ok)
            val memories = container.memoryFacade.listRecallAtoms(MemoryScopeKind.GLOBAL, "global", PageRequest(limit = 20))
            assertEquals(1, (memories as DomainResult.Ok).value.items.size)
            assertTrue(container.chatMemoryAtomicCoordinator.deleteChatAndClearMemory(ChatId("missing")) is DomainResult.Ok)
        } finally { directory.deleteRecursively() }
    } }
}
