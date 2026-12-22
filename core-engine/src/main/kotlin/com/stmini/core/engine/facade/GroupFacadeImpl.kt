package com.stmini.core.engine.facade

import com.stmini.core.model.*
import kotlinx.coroutines.flow.StateFlow

class GroupFacadeImpl(private val repository: GroupRepository) : GroupFacade {
    override val groups: StateFlow<List<GroupSummary>> = repository.groups
    override suspend fun listGroups(page: PageRequest) = repository.listPage(page)
    override suspend fun getGroup(id: GroupId) = repository.get(id)
    override suspend fun createGroup(name: String, memberIds: List<CharacterId>, strategy: GroupActivationStrategy) = repository.create(name, memberIds, strategy)
    override suspend fun patchGroup(id: GroupId, patch: FieldPatch) = repository.patch(id, patch)
    override suspend fun setGroupMembers(id: GroupId, baseRevision: Long, memberIds: List<CharacterId>, disabledMemberIds: Set<CharacterId>) = repository.setMembers(id, baseRevision, memberIds, disabledMemberIds)
    override suspend fun deleteGroup(id: GroupId) = repository.delete(id)
}
