package com.stmini.core.engine.memory

import com.stmini.core.model.*
import kotlinx.serialization.json.*

class MemoryGardener(private val ids: IdGenerator, private val clock: Clock) {
    data class Distillation(
        val profile: RecallProfile,
        val upsertAtoms: List<RecallAtom>,
        val deleteAtomIds: List<String>,
        val globalProfile: RecallProfile?,
        val globalUpsertAtoms: List<RecallAtom>,
        val globalDeleteAtomIds: Set<String>,
        val prompt: String,
    )

    fun buildPrompt(scope: String, transcript: String, profile: RecallProfile, atoms: List<RecallAtom>, globalProfile: RecallProfile? = null, globalCapacityLeft: Int = 200, globalAtoms: List<RecallAtom> = emptyList()): String = buildString {
        appendLine("Role scope: $scope. Current core: ${profile.core}")
        if (globalProfile != null) appendLine("Global scope: global. Current globalCore: ${globalProfile.core}. Global capacity left: $globalCapacityLeft.")
        appendLine("Writable cards: ${Json.encodeToString(JsonArray.serializer(), JsonArray(atoms.filterNot { it.locked }.map(::atomJson)))}")
        if (globalAtoms.isNotEmpty()) appendLine("Writable global cards: ${Json.encodeToString(JsonArray.serializer(), JsonArray(globalAtoms.filterNot { it.locked }.map(::atomJson)))}")
        appendLine("Only return changed fields. Required atoms array, empty for no changes. Each change has id (existing or new), scope, kind (FACT/PREFERENCE/EVENT/RELATION), text, triggers, alwaysOn, or delete:true. Prefer merging. Role capacity left: ${profile.capacity - atoms.count { it.scope == scope }}.")
        appendLine("Respect locked cards. Never delete or modify them. Keep atom text at 200 characters, triggers at 12 items and 60 characters each, role profile core at 250 characters, monologue at 200 characters, and global atoms within capacity.")
        appendLine("Transcript:")
        append(transcript)
    }

    fun parse(response: String, scope: String, profile: RecallProfile, existingAtoms: List<RecallAtom>, checkpoint: MemoryCheckpoint, expectedGlobal: RecallProfile? = null, globalAtoms: List<RecallAtom> = emptyList(), allowGlobal: Boolean = false, transcript: String = ""): DomainResult<Distillation> = try {
        val jsonText = response.substring(response.indexOf('{').let { if (it < 0) throw IllegalArgumentException("JSON object missing") else it }, response.lastIndexOf('}') + 1)
        val root = Json.parseToJsonElement(jsonText).jsonObject
        val changes = root["atoms"]?.jsonArray ?: throw IllegalArgumentException("atoms array missing")
        val all = existingAtoms + globalAtoms
        val byId = all.associateBy { it.id }.toMutableMap()
        val touched = mutableSetOf<String>()
        val upserts = mutableListOf<RecallAtom>()
        val deletes = mutableListOf<String>()
        val globalUpserts = mutableListOf<RecallAtom>()
        val globalDeletes = linkedSetOf<String>()
        for (element in changes) {
            val change = element as? JsonObject ?: continue
            val requestedId = change["id"]?.jsonPrimitive?.contentOrNull ?: "new"
            val old = if (requestedId == "new") null else byId[requestedId]
            if (old != null && !touched.add(old.id)) continue
            if (old?.locked == true) continue
            val target = change["scope"]?.jsonPrimitive?.contentOrNull ?: old?.scope ?: scope
            if (target != scope && !(allowGlobal && target == "global") || old != null && old.scope != target) continue
            val deleting = change["delete"]?.jsonPrimitive?.booleanOrNull == true
            if (deleting) {
                if (old == null) continue
                byId.remove(old.id)
                if (target == "global") globalDeletes += old.id else deletes += old.id
                continue
            }
            val kind = change["kind"]?.jsonPrimitive?.contentOrNull?.let { runCatching { RecallKind.valueOf(it.uppercase()) }.getOrNull() } ?: old?.kind ?: RecallKind.FACT
            val text = change["text"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: old?.text ?: continue
            val triggers = (change["triggers"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: old?.triggers.orEmpty()
            val atom = RecallAtom.of(old?.id ?: ids.nextId("memory"), target, kind, text, triggers, old?.locked ?: false,
                change["alwaysOn"]?.jsonPrimitive?.booleanOrNull ?: old?.alwaysOn ?: false,
                (old?.version ?: 0) + 1, old?.createdAtEpochMs ?: clock.nowEpochMs(), clock.nowEpochMs(), old?.extra ?: RawJsonDocument.empty())
            if (target == scope && old == null && byId.values.count { it.scope == scope } >= profile.capacity) continue
            if (target == "global" && old == null && byId.values.count { it.scope == "global" } >= (expectedGlobal?.capacity ?: 0)) continue
            byId[atom.id] = atom
            if (target == "global") globalUpserts += atom else upserts += atom
        }
        val globalCapacity = expectedGlobal?.capacity ?: 0
        val now = clock.nowEpochMs()
        val nextProfile = RecallProfile.of(scope, checkpoint.upToMessageId, now, profile.version + 1, profile.accessPolicy, profile.capacity,
            profile.distillationEnabled, profile.distillationIntervalMessages,
            root["core"]?.jsonPrimitive?.contentOrNull ?: profile.core,
            root["monologue"]?.jsonPrimitive?.contentOrNull ?: profile.monologue, profile.extra)
        val nextGlobal = if (expectedGlobal != null && root["globalCore"] != null) RecallProfile.of("global", null, null, expectedGlobal.version + 1,
            expectedGlobal.accessPolicy, expectedGlobal.capacity, expectedGlobal.distillationEnabled, expectedGlobal.distillationIntervalMessages,
            root["globalCore"]?.jsonPrimitive?.contentOrNull ?: expectedGlobal.core, "", expectedGlobal.extra) else null
        DomainResult.Ok(Distillation(nextProfile, upserts, deletes, nextGlobal, globalUpserts, globalDeletes, buildPrompt(scope, transcript, profile, existingAtoms, expectedGlobal, globalCapacity, globalAtoms)))
    } catch (failure: Exception) {
        DomainResult.Err(DomainError.Validation("invalid_distillation", failure.message ?: "Invalid distillation response"))
    }

    fun commit(store: MemoryStore, result: Distillation, expectedAtoms: List<RecallAtom>, checkpoint: MemoryCheckpoint, expectedCheckpointRevision: Long?, expectedProfileVersion: Long?, expectedGlobalVersion: Long? = null): suspend () -> DomainResult<MemoryCheckpoint> = {
        store.commitDistillation(result.profile, expectedProfileVersion, expectedAtoms, result.upsertAtoms, result.deleteAtomIds, checkpoint,
            expectedCheckpointRevision, result.globalProfile, expectedGlobalVersion, result.globalUpsertAtoms, result.globalDeleteAtomIds)
    }

    private fun atomJson(atom: RecallAtom): JsonObject = buildJsonObject {
        put("id", atom.id); put("scope", atom.scope); put("kind", atom.kind.name.lowercase()); put("text", atom.text)
        put("triggers", JsonArray(atom.triggers.map(::JsonPrimitive))); put("locked", atom.locked); put("alwaysOn", atom.alwaysOn)
    }
}
