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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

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
            runBlocking {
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
            }
            assertNotNull(container.recoverOnStartup())
        } finally {
            directory.deleteRecursively()
        }
    }
}
