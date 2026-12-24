package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement

class CharacterFacadeImpl(
    private val repository: CharacterRepository,
    private val settingsRepository: SettingsRepository,
    private val transactionRunner: AssetTransactionRunner,
) : CharacterFacade {
    override val characters: StateFlow<List<CharacterSummary>> = repository.characters
    override fun observeCharacter(id: CharacterId): Flow<CharacterDetail?> = repository.observe(id)
    override suspend fun listPage(page: PageRequest, query: String?): DomainResult<PageResult<CharacterSummary>> = repository.listPage(page, query)
    override suspend fun getCharacter(id: CharacterId): DomainResult<CharacterDetail> = repository.get(id)
    override suspend fun createCharacter(name: String, initialFields: Map<String, JsonElement>): DomainResult<CharacterDetail> = repository.create(name, initialFields)
    override suspend fun importCard(bytes: ByteArray, fileName: String): DomainResult<CardImportResult> = repository.importBytes(bytes, fileName)
    override suspend fun exportCard(id: CharacterId, format: CardContainerFormat): DomainResult<ByteArray> = repository.exportBytes(id, format)
    override suspend fun importCard(source: ByteSource, fileName: String): DomainResult<CardImportResult> = repository.importBytes(source, fileName)
    override suspend fun exportCard(id: CharacterId, format: CardContainerFormat, sink: ByteSink): DomainResult<Unit> = repository.exportBytes(id, format, sink)
    override suspend fun patchCharacter(id: CharacterId, patch: FieldPatch): DomainResult<CharacterDetail> = repository.patch(id, patch)
    override suspend fun getAvatarBytes(id: CharacterId): DomainResult<ByteArray?> = repository.getAvatarBytes(id)
    override suspend fun setAvatarBytes(id: CharacterId, bytes: ByteArray?): DomainResult<CharacterDetail> = repository.setAvatarBytes(id, bytes)
    override suspend fun deleteCharacter(id: CharacterId): DomainResult<Unit> = transactionRunner.inTransaction {
        when (val deleted = repository.delete(id)) {
            is DomainResult.Err -> deleted
            is DomainResult.Ok -> when (val references = settingsRepository.removeCharacterReferences(id)) {
                is DomainResult.Err -> references
                is DomainResult.Ok -> DomainResult.Ok(Unit)
            }
        }
    }
}
