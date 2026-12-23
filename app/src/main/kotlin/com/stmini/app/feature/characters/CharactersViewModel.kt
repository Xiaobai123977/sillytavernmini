package com.stmini.app.feature.characters

import android.net.Uri
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.*
import com.stmini.core.runtime.CapabilityManifestDetector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class CharactersUiState(val characters: List<CharacterSummary> = emptyList(), val importReport: String? = null, val error: String? = null)
sealed interface CharactersEffect { data class OpenChat(val chatId: ChatId): CharactersEffect; data class Message(val text: String): CharactersEffect }
class CharactersViewModel(private val container: StminiAppContainer) {
    private val mutableState = MutableStateFlow(CharactersUiState(characters = container.characterFacade.characters.value))
    val state = mutableState.asStateFlow()
    private val mutableEffects = MutableSharedFlow<CharactersEffect>(extraBufferCapacity = 8)
    val effects = mutableEffects.asSharedFlow()
    fun refreshCharacters() { mutableState.value = mutableState.value.copy(characters = container.characterFacade.characters.value) }
    suspend fun importCard(uri: Uri): DomainResult<CardImportResult> {
        val result = container.safAssetTransferCoordinator.importCard(uri)
        if (result is DomainResult.Ok) showImportedCard(result.value)
        else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message)
        refreshCharacters()
        return result
    }
    fun showImportedCard(result: CardImportResult) {
        val character = result.character
        val manifest = CapabilityManifestDetector().detect(character.rawDocument)
        mutableState.value = mutableState.value.copy(importReport = "${character.summary.specVersion} · ${character.summary.containerFormat} · ${manifest.level} · ${manifest.capabilities} · unsupported=${manifest.unsupportedCapabilities} · warnings=${result.warnings}", error = null)
    }
    suspend fun exportCard(id: CharacterId, format: CardContainerFormat, uri: Uri) = container.safAssetTransferCoordinator.exportCard(id, format, uri)
    suspend fun openCharacter(id: CharacterId): DomainResult<ChatSessionSnapshot> = container.chatFacade.createSession(id).also { result -> if (result is DomainResult.Ok) mutableEffects.emit(CharactersEffect.OpenChat(result.value.summary.id)) else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message) }
    suspend fun deleteCharacter(id: CharacterId): DomainResult<Unit> = container.characterFacade.deleteCharacter(id).also { refreshCharacters() }
    suspend fun createGroup(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy = GroupActivationStrategy.NATURAL): DomainResult<ChatSessionSnapshot> {
        if (name.isBlank()) return invalid("群聊名称不能为空")
        if (memberIds.isEmpty()) return invalid("至少选择一个角色")
        return when (val group = container.groupFacade.createGroup(name.trim(), memberIds.distinct(), strategy)) {
            is DomainResult.Err -> group.also { mutableState.value = mutableState.value.copy(error = it.error.message) }
            is DomainResult.Ok -> when (val session = container.chatFacade.createGroupSession(group.value.summary.id)) {
                is DomainResult.Err -> session.also { mutableState.value = mutableState.value.copy(error = it.error.message) }
                is DomainResult.Ok -> session.also { mutableEffects.emit(CharactersEffect.OpenChat(it.value.summary.id)) }
            }
        }
    }
    private fun invalid(message: String): DomainResult.Err = DomainResult.Err(DomainError.Validation("invalid_group", message)).also { mutableState.value = mutableState.value.copy(error = message) }
}
