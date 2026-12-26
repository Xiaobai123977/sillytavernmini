package com.stmini.core.engine.facade

import com.stmini.core.model.ConnectionProfile
import com.stmini.core.model.ConnectionProfileCodec
import com.stmini.core.model.ConnectionProfileStorePort
import com.stmini.core.model.ConnectionProfilesState
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.InMemoryConnectionProfileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 连接档案服务：互斥锁保护的一组「AI 连接配置快照」，支持保存/切换/删除与幂等持久化。
 * 纯 JVM 实现，仅依赖 core-model 端口；applyProfile 通过回调原子应用档案（协调者注入宿主实现）。
 */
class ConnectionProfileService(
    private val store: ConnectionProfileStorePort = InMemoryConnectionProfileStore(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { "profile-" + java.util.UUID.randomUUID().toString().replace("-", "").take(10) },
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(ConnectionProfilesState())

    /** 当前档案集合与激活档案（StateFlow）。 */
    val state: StateFlow<ConnectionProfilesState> = _state.asStateFlow()

    /** 启动/备份恢复时从 store 加载；损坏 JSON 优雅回退为空状态。 */
    suspend fun restore() {
        mutex.withLock {
            _state.value = ConnectionProfileCodec.decode(store.read())
        }
    }

    suspend fun listProfiles(): List<ConnectionProfile> = mutex.withLock { _state.value.profiles }

    suspend fun activeProfile(): ConnectionProfile? = mutex.withLock {
        _state.value.activeProfileId?.let { activeId -> _state.value.profiles.firstOrNull { it.id == activeId } }
    }

    suspend fun activeProfileName(): String? = activeProfile()?.name

    /** 精确 id → 大小写不敏感精确名 → 唯一前缀匹配（不唯一则返回 null）。 */
    suspend fun findByIdOrName(query: String): ConnectionProfile? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        return mutex.withLock {
            val profiles = _state.value.profiles
            profiles.firstOrNull { it.id == trimmed }
                ?: profiles.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                ?: profiles.filter { it.name.startsWith(trimmed, ignoreCase = true) }.takeIf { it.size == 1 }?.first()
        }
    }

    /** 创建或更新档案：校验非空名称，跨 id 的大小写不敏感重名视为冲突。 */
    suspend fun saveProfile(profile: ConnectionProfile): DomainResult<ConnectionProfile> {
        val name = profile.name.trim()
        if (name.isEmpty()) {
            return DomainResult.Err(DomainError.Validation("profile_name_required", "连接档案名称不能为空"))
        }
        return mutex.withLock {
            val current = _state.value
            val existing = current.profiles.firstOrNull { it.id == profile.id }
            val nameOwner = current.profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (nameOwner != null && nameOwner.id != profile.id) {
                return@withLock DomainResult.Err(
                    DomainError.Conflict.of("profile", name, setOf("name"), "已存在同名连接档案：${nameOwner.name}"),
                )
            }
            val next = (existing ?: profile).copy(
                id = existing?.id ?: profile.id.ifBlank { idGenerator() },
                name = name,
                description = profile.description.trim(),
                updatedAtEpochMs = clock(),
            )
            val profiles = current.profiles.filter { it.id != next.id } + next
            persistLocked(current.copy(profiles = profiles.sortedBy { it.name.lowercase() }))
            DomainResult.Ok(next)
        }
    }

    /** 删除档案；若删除的是激活档案则同时清除 activeProfileId。 */
    suspend fun deleteProfile(idOrName: String): DomainResult<Unit> {
        val target = findByIdOrName(idOrName)
            ?: return DomainResult.Err(DomainError.NotFound("profile", idOrName, "连接档案不存在：$idOrName"))
        return mutex.withLock {
            val current = _state.value
            val profiles = current.profiles.filter { it.id != target.id }
            val activeId = current.activeProfileId?.takeIf { it != target.id }
            persistLocked(ConnectionProfilesState(activeProfileId = activeId, profiles = profiles))
            DomainResult.Ok(Unit)
        }
    }

    /** 把当前 AI 连接配置捕获为新档案。 */
    @Suppress("LongParameterList")
    suspend fun captureCurrentAsProfile(
        name: String,
        description: String = "",
        currentProviderId: String? = null,
        currentPoolEntryId: String? = null,
        currentModelId: String? = null,
        currentPresetId: String? = null,
        currentReasoningTemplateId: String? = null,
        currentTemp: Double? = null,
        currentMaxTokens: Int? = null,
        currentStream: Boolean? = null,
    ): DomainResult<ConnectionProfile> = saveProfile(
        ConnectionProfile(
            id = "",
            name = name,
            description = description,
            providerId = currentProviderId?.takeIf { it.isNotBlank() },
            poolEntryId = currentPoolEntryId?.takeIf { it.isNotBlank() },
            modelId = currentModelId?.takeIf { it.isNotBlank() },
            presetId = currentPresetId?.takeIf { it.isNotBlank() },
            reasoningTemplateId = currentReasoningTemplateId?.takeIf { it.isNotBlank() },
            temperature = currentTemp,
            maxOutputTokens = currentMaxTokens,
            streamEnabled = currentStream,
            updatedAtEpochMs = clock(),
        ),
    )

    /**
     * 原子应用档案：先经 onApply 回调切换（池节点优先级/选择、激活预设、思考模板与采样覆盖），
     * 成功后才记录 activeProfileId 并持久化；回调失败时档案状态保持不变。
     */
    suspend fun applyProfile(
        idOrName: String,
        onApply: suspend (ConnectionProfile) -> DomainResult<Unit>,
    ): DomainResult<ConnectionProfile> {
        val target = findByIdOrName(idOrName)
            ?: return DomainResult.Err(DomainError.NotFound("profile", idOrName, "连接档案不存在：$idOrName"))
        when (val applied = onApply(target)) {
            is DomainResult.Err -> return applied
            is DomainResult.Ok -> Unit
        }
        return mutex.withLock {
            val current = _state.value
            if (current.profiles.any { it.id == target.id }) {
                persistLocked(current.copy(activeProfileId = target.id))
            }
            DomainResult.Ok(target)
        }
    }

    /** 清除激活档案选择（不删除档案本身）。 */
    suspend fun clearActiveProfile(): DomainResult<Unit> {
        return mutex.withLock {
            persistLocked(_state.value.copy(activeProfileId = null))
            DomainResult.Ok(Unit)
        }
    }

    private suspend fun persistLocked(next: ConnectionProfilesState) {
        _state.value = next
        store.write(ConnectionProfileCodec.encode(next))
    }
}
