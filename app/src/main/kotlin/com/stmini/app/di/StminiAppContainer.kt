package com.stmini.app.di

import com.stmini.core.llm.JvmAiConfigRepository
import com.stmini.core.llm.JvmRequestLogRepository
import com.stmini.core.llm.ModelConfigResolverImpl
import com.stmini.core.llm.OkHttpLlmClient
import com.stmini.core.engine.facade.AiGatewayFacadeImpl
import com.stmini.core.engine.facade.CharacterFacadeImpl
import com.stmini.core.engine.facade.ChatFacadeImpl
import com.stmini.core.engine.facade.GroupFacadeImpl
import com.stmini.core.engine.facade.ResourceFacadeImpl
import com.stmini.core.storage.repository.JvmAssetTransactionRunner
import com.stmini.core.model.AiConfigRepository
import com.stmini.core.model.AiGatewayFacade
import com.stmini.core.model.CharacterFacade
import com.stmini.core.model.Clock
import com.stmini.core.model.ChatFacade
import com.stmini.core.model.IdGenerator
import com.stmini.core.model.LlmClient
import com.stmini.core.model.ModelConfigResolver
import com.stmini.core.model.RequestLogRepository
import com.stmini.core.model.SecretStore
import com.stmini.core.model.CharacterRepository
import com.stmini.core.model.ChatRepository
import com.stmini.core.model.GroupFacade
import com.stmini.core.model.GroupRepository
import com.stmini.core.model.PersonaRepository
import com.stmini.core.model.PresetRepository
import com.stmini.core.model.QuickReplyRepository
import com.stmini.core.model.RegexRepository
import com.stmini.core.model.ResourceFacade
import com.stmini.core.model.SettingsRepository
import com.stmini.core.model.WorldbookRepository
import com.stmini.core.llm.PrivateRequestFilter

import com.stmini.core.storage.repository.JvmCharacterRepository
import com.stmini.core.storage.repository.JvmGroupRepository
import com.stmini.core.storage.repository.JvmChatRepository
import com.stmini.core.storage.repository.JvmPersonaRepository
import com.stmini.core.storage.repository.JvmPresetRepository
import com.stmini.core.storage.repository.JvmQuickReplyRepository
import com.stmini.core.storage.repository.JvmRegexRepository
import com.stmini.core.storage.repository.JvmSettingsRepository
import com.stmini.core.storage.repository.JvmWorldbookRepository
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.util.UUID

/** Explicit application composition root. Android-specific bindings can be added here later. */
class StminiAppContainer(filesDirectory: File) {
    private val clock = SystemClock
    private val ids = UuidIdGenerator
    val blobStore = RecoverableBlobStore(File(filesDirectory, "storage"), clock)
    val assetTransactionRunner = JvmAssetTransactionRunner()

    val characterRepository: CharacterRepository = JvmCharacterRepository(blobStore, clock, ids, transactionRunner = assetTransactionRunner)
    val worldbookRepository: WorldbookRepository = JvmWorldbookRepository(blobStore, clock, ids, assetTransactionRunner)
    val presetRepository: PresetRepository = JvmPresetRepository(blobStore, clock, ids, assetTransactionRunner)
    val regexRepository: RegexRepository = JvmRegexRepository(blobStore, clock, ids, assetTransactionRunner)
    val quickReplyRepository: QuickReplyRepository = JvmQuickReplyRepository(blobStore, clock, ids, assetTransactionRunner)
    val personaRepository: PersonaRepository = JvmPersonaRepository(blobStore, clock, ids, assetTransactionRunner)
    val groupRepository: GroupRepository = JvmGroupRepository(blobStore, clock, ids, assetTransactionRunner)
    val chatRepository: ChatRepository = JvmChatRepository(blobStore, clock, ids, assetTransactionRunner)
    val settingsRepository: SettingsRepository = JvmSettingsRepository(blobStore, assetTransactionRunner)

    val secretStore: SecretStore = InMemorySecretStore()
    val aiConfigRepository: AiConfigRepository = JvmAiConfigRepository(secretStore)
    val requestLogRepository: RequestLogRepository = JvmRequestLogRepository()
    val modelConfigResolver: ModelConfigResolver = ModelConfigResolverImpl(aiConfigRepository, secretStore, clock)
    val privateRequestFilter = PrivateRequestFilter()
    val llmClient: LlmClient = OkHttpLlmClient(aiConfigRepository, secretStore, privateRequestFilter = privateRequestFilter)

    val characterFacade: CharacterFacade = CharacterFacadeImpl(characterRepository, settingsRepository, assetTransactionRunner)
    val resourceFacade: ResourceFacade = ResourceFacadeImpl(
        worldbookRepository, presetRepository, regexRepository, quickReplyRepository, personaRepository,
        settingsRepository, assetTransactionRunner,
    )
    val groupFacade: GroupFacade = GroupFacadeImpl(groupRepository)
    val aiGatewayFacade: AiGatewayFacade = AiGatewayFacadeImpl(aiConfigRepository, requestLogRepository, modelConfigResolver, llmClient)
    val chatFacade: ChatFacade = ChatFacadeImpl(
        characterRepository, worldbookRepository, presetRepository, regexRepository, personaRepository,
        groupRepository, chatRepository, settingsRepository, modelConfigResolver, llmClient, clock, ids,
    )

    fun recoverOnStartup() = blobStore.recoverOnStartup()

    private object SystemClock : Clock {
        override fun nowEpochMs(): Long = System.currentTimeMillis()
    }

    private object UuidIdGenerator : IdGenerator {
        override fun nextId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
        override fun nextToken(bytes: Int): String {
            require(bytes > 0)
            return ByteArray(bytes).also(java.security.SecureRandom()::nextBytes)
                .joinToString("") { "%02x".format(it) }
        }
    }
}
