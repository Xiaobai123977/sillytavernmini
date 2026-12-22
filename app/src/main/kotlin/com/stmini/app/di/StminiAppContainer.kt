package com.stmini.app.di

import com.stmini.core.llm.JvmAiConfigRepository
import com.stmini.core.llm.JvmRequestLogRepository
import com.stmini.core.llm.ModelConfigResolverImpl
import com.stmini.core.llm.OkHttpLlmClient
import com.stmini.core.llm.PrivateRequestFilter
import com.stmini.core.model.AiConfigRepository
import com.stmini.core.model.Clock
import com.stmini.core.model.IdGenerator
import com.stmini.core.model.LlmClient
import com.stmini.core.model.ModelConfigResolver
import com.stmini.core.model.RequestLogRepository
import com.stmini.core.model.SecretStore
import com.stmini.core.model.CharacterRepository
import com.stmini.core.model.ChatRepository
import com.stmini.core.model.GroupRepository
import com.stmini.core.model.PersonaRepository
import com.stmini.core.model.PresetRepository
import com.stmini.core.model.QuickReplyRepository
import com.stmini.core.model.RegexRepository
import com.stmini.core.model.SettingsRepository
import com.stmini.core.model.WorldbookRepository
import com.stmini.core.storage.repository.JvmCharacterRepository
import com.stmini.core.storage.repository.JvmChatRepository
import com.stmini.core.storage.repository.JvmGroupRepository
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

    val characterRepository: CharacterRepository = JvmCharacterRepository(blobStore, clock, ids)
    val worldbookRepository: WorldbookRepository = JvmWorldbookRepository(blobStore, clock, ids)
    val presetRepository: PresetRepository = JvmPresetRepository(blobStore, clock, ids)
    val regexRepository: RegexRepository = JvmRegexRepository(blobStore, clock, ids)
    val quickReplyRepository: QuickReplyRepository = JvmQuickReplyRepository(blobStore, clock, ids)
    val personaRepository: PersonaRepository = JvmPersonaRepository(blobStore, clock, ids)
    val groupRepository: GroupRepository = JvmGroupRepository(blobStore, clock, ids)
    val chatRepository: ChatRepository = JvmChatRepository(blobStore, clock, ids)
    val settingsRepository: SettingsRepository = JvmSettingsRepository(blobStore)

    val secretStore: SecretStore = InMemorySecretStore()
    val aiConfigRepository: AiConfigRepository = JvmAiConfigRepository(secretStore)
    val requestLogRepository: RequestLogRepository = JvmRequestLogRepository()
    val modelConfigResolver: ModelConfigResolver = ModelConfigResolverImpl(aiConfigRepository, secretStore, clock)
    val privateRequestFilter = PrivateRequestFilter()
    val llmClient: LlmClient = OkHttpLlmClient(aiConfigRepository, secretStore, privateRequestFilter = privateRequestFilter)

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
