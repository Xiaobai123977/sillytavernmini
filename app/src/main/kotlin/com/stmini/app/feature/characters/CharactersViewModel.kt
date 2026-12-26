package com.stmini.app.feature.characters

import android.net.Uri
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.engine.facade.TagFilterAsset
import com.stmini.core.model.*
import com.stmini.core.runtime.CapabilityManifestDetector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class CharactersUiState(
    val characters: List<CharacterSummary> = emptyList(),
    val importReport: String? = null,
    val error: String? = null,
    val filterQuery: AssetFilterQuery = AssetFilterQuery(),
    val selectedIds: Set<String> = emptySet(),
    val bulkEditMode: Boolean = false,
)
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
        val formats = manifest.detectedFormats.entries.joinToString { "${it.key}（${it.value}）" }.ifBlank { "未发现额外格式" }
        val capabilities = manifest.capabilities.map(::capabilityLabel).joinToString("、").ifBlank { "暂无可识别能力" }
        val unsupported = manifest.unsupportedCapabilities.map(::capabilityLabel).joinToString("、").ifBlank { "暂无" }
        val warnings = result.warnings.joinToString("\n") { warning -> "${warning.path?.let { "$it：" }.orEmpty()}${warning.message}" }.ifBlank { "暂无提示" }
        val report = "卡片规格\n${character.summary.specVersion}\n\n容器格式\n${character.summary.containerFormat}\n${if (formats == "未发现额外格式") "" else formats + "\n"}\n兼容等级\n${manifest.level}\n\n检测到的能力\n$capabilities\n\n暂不支持项\n$unsupported\n\n提示 / 警告\n$warnings"
        mutableState.value = mutableState.value.copy(importReport = report, error = null)
    }
    private fun capabilityLabel(value: String): String = when (value) {
        "html_script" -> "卡片内 HTML 脚本"
        "external_urls" -> "外部网络资源"
        "tavern_helper" -> "酒馆助手扩展数据"
        "LittleWhiteBox" -> "小白 X 扩展数据"
        "mvu" -> "变量与状态扩展"
        "world" -> "世界书扩展"
        else -> value
    }
    suspend fun exportCard(id: CharacterId, format: CardContainerFormat, uri: Uri) = container.safAssetTransferCoordinator.exportCard(id, format, uri)
    suspend fun openCharacter(id: CharacterId): DomainResult<ChatSessionSnapshot> = container.chatFacade.createSession(id).also { result -> if (result is DomainResult.Ok) mutableEffects.emit(CharactersEffect.OpenChat(result.value.summary.id)) else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message) }
    suspend fun openOrResumeCharacter(id: CharacterId): DomainResult<ChatSessionSnapshot> {
        val latest = container.chatFacade.sessions.value
            .filter { it.characterId == id }
            .maxByOrNull { it.updatedAtEpochMs }
        return if (latest != null) {
            container.chatFacade.openSession(latest.id).also { result ->
                if (result is DomainResult.Ok) mutableEffects.emit(CharactersEffect.OpenChat(result.value.summary.id))
                else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message)
            }
        } else {
            openCharacter(id)
        }
    }
    suspend fun openOrResumeGroup(id: GroupId): DomainResult<ChatSessionSnapshot> {
        val latest = container.chatFacade.sessions.value
            .filter { it.groupId == id }
            .maxByOrNull { it.updatedAtEpochMs }
        return if (latest != null) {
            container.chatFacade.openSession(latest.id).also { result ->
                if (result is DomainResult.Ok) mutableEffects.emit(CharactersEffect.OpenChat(result.value.summary.id))
                else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message)
            }
        } else {
            container.chatFacade.createGroupSession(id).also { result ->
                if (result is DomainResult.Ok) mutableEffects.emit(CharactersEffect.OpenChat(result.value.summary.id))
                else if (result is DomainResult.Err) mutableState.value = mutableState.value.copy(error = result.error.message)
            }
        }
    }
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

    // ---------- Batch 7B：标签/文件夹过滤与批量编辑 ----------

    fun updateFilterQuery(transform: (AssetFilterQuery) -> AssetFilterQuery) {
        mutableState.value = mutableState.value.copy(filterQuery = transform(mutableState.value.filterQuery))
    }

    fun enterBulkEditMode() { mutableState.value = mutableState.value.copy(bulkEditMode = true, selectedIds = emptySet()) }
    fun exitBulkEditMode() { mutableState.value = mutableState.value.copy(bulkEditMode = false, selectedIds = emptySet()) }

    fun toggleSelected(id: String) {
        val current = mutableState.value.selectedIds
        mutableState.value = mutableState.value.copy(selectedIds = if (id in current) current - id else current + id)
    }

    fun selectAll(ids: Collection<String>) { mutableState.value = mutableState.value.copy(selectedIds = ids.toSet()) }
    fun clearSelection() { mutableState.value = mutableState.value.copy(selectedIds = emptySet()) }

    fun toFilterAsset(summary: CharacterSummary): TagFilterAsset = TagFilterAsset(
        kind = AssetTargetKind.CHARACTER,
        id = summary.id.value,
        name = summary.name,
        creator = summary.creator,
        builtInTags = summary.tags,
        updatedAtEpochMs = summary.updatedAtEpochMs,
    )

    suspend fun bulkDeleteCharacters(ids: Collection<String>): BulkEditResult =
        container.tagAndDataMaidService.bulkDeleteCharacters(ids) { id ->
            container.characterFacade.deleteCharacter(CharacterId(id))
        }.also { refreshCharacters() }

    suspend fun bulkAddTag(ids: Collection<String>, tagId: String): BulkEditResult =
        container.tagAndDataMaidService.bulkAddTag(AssetTargetKind.CHARACTER, ids, tagId)

    suspend fun bulkRemoveTag(ids: Collection<String>, tagId: String): BulkEditResult =
        container.tagAndDataMaidService.bulkRemoveTag(AssetTargetKind.CHARACTER, ids, tagId)

    suspend fun bulkSetFolder(ids: Collection<String>, folderTagId: String?): BulkEditResult =
        container.tagAndDataMaidService.bulkSetFolder(AssetTargetKind.CHARACTER, ids, folderTagId)
}
