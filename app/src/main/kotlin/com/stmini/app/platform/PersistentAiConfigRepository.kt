package com.stmini.app.platform

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class PersistentAiConfigRepository(
    private val secretStore: SecretStore,
    private val backupStore: TransactionalSecretBackupStore,
    private val blobStore: RecoverableBlobStore,
    val secretTransactionMutex: Mutex,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AiConfigRepository {
    private val providersState = MutableStateFlow<List<AiProviderConfig>>(emptyList())
    private val poolsState = MutableStateFlow<List<AiPoolEntry>>(emptyList())
    private val routingState = MutableStateFlow(AiRoutingConfig())
    override val providers: StateFlow<List<AiProviderConfig>> = providersState.asStateFlow()
    override val poolEntries: StateFlow<List<AiPoolEntry>> = poolsState.asStateFlow()
    override val routingConfig: StateFlow<AiRoutingConfig> = routingState.asStateFlow()
    private val lock = Mutex()
    private val json = Json { encodeDefaults = true }
    private val snapshotKey = "ai_config_snapshot"
    private val journalKey = "ai_config_tx_journal"

    suspend fun recoverOnStartup(): DomainResult<Unit> = withContext(ioDispatcher) { lock.withLock {
        try {
            val journal = blobStore.read(journalKey)?.let { json.parseToJsonElement(it.decodeToString()).jsonObject }
            val journalState = journal?.get("state")?.jsonPrimitive?.content
            if (journal != null && journalState == "PENDING") {
                val tx = journal.getValue("txId").jsonPrimitive.content
                val old = journal.getValue("old").jsonPrimitive.content
                val next = journal.getValue("new").jsonPrimitive.content
                val current = blobStore.read(snapshotKey)?.decodeToString()
                if (current == next) {
                    journal.getValue("deleteRefs").jsonArray.forEach { secretStore.delete(it.jsonPrimitive.content) }
                    writeJournalState(journal, "COMMITTED")
                } else {
                    val backup = backupStore.restoreEncryptedBackup(tx)
                    backup.forEach { (ref, secret) -> if (secret == null) secretStore.delete(ref) else secretStore.put(ref, secret) }
                    journal.getValue("addedRefs").jsonArray.forEach { secretStore.delete(it.jsonPrimitive.content) }
                    if (old.isNotEmpty()) blobStore.put(snapshotKey, old.toByteArray()) else blobStore.remove(snapshotKey)
                    writeJournalState(journal, "ORPHANED")
                }
                backupStore.deleteEncryptedBackup(tx)
            } else if (journal != null && (journalState == "COMMITTED" || journalState == "ORPHANED")) {
                backupStore.deleteEncryptedBackup(journal.getValue("txId").jsonPrimitive.content)
            }
            val referencedTx = journal?.get("txId")?.jsonPrimitive?.content
            backupStore.listBackupIds().filterNot { it == referencedTx }.forEach { backupStore.deleteEncryptedBackup(it) }
            val raw = blobStore.read(snapshotKey)
            if (raw != null) {
                val root = json.parseToJsonElement(raw.decodeToString()).jsonObject
                if (root["schemaVersion"]?.jsonPrimitive?.int != 1) return@withLock integrity("ai_config_schema_invalid")
                val providers = root.getValue("providers").jsonArray.map(::decodeProvider)
                val pools = root.getValue("poolEntries").jsonArray.map(::decodePool)
                if (pools.any { pool -> providers.none { it.id == pool.providerId } }) return@withLock integrity("missing_provider_reference")
                val restored = providers.map { provider ->
                    val headers = provider.defaultHeaders.toMutableMap()
                    val names = root["sensitiveHeaders"]?.jsonObject?.get(provider.id.value)?.jsonObject ?: JsonObject(emptyMap())
                    names.forEach { (name, element) ->
                        val ref = element.jsonPrimitive.content
                        val secret = secretStore.get(ref) ?: return@withLock integrity("missing_sensitive_header")
                        headers[name] = secret.unsafeReveal()
                    }
                    AiProviderConfig.of(provider.id, provider.name, provider.kind, provider.baseUrl, provider.apiWireMode, headers,
                        provider.additionalSensitiveHeaderNames, provider.secretRef, secretStore.has(provider.secretRef), provider.enabled, provider.updatedAtEpochMs)
                }
                providersState.value = restored
                poolsState.value = pools.map { it.copyFlags(it.overrideSecretRef?.let { ref -> secretStore.has(ref) } ?: false) }
                routingState.value = decodeRouting(root.getValue("routing").jsonObject)
            }
            DomainResult.Ok(Unit)
        } catch (_: Throwable) { integrity("ai_config_recovery_failed") }
    } }

    override suspend fun getProvider(id: ProviderId): DomainResult<AiProviderConfig> = lock.withLock {
        providersState.value.firstOrNull { it.id == id }?.let { DomainResult.Ok(it) } ?: DomainResult.Err(DomainError.NotFound("provider", id.value, "Provider not found"))
    }
    override suspend fun saveProvider(config: AiProviderConfig, secretUpdate: SecretUpdate): DomainResult<AiProviderConfig> = withContext(ioDispatcher) { lock.withLock {
        val old = providersState.value.firstOrNull { it.id == config.id }
        if (old != null && secretUpdate == SecretUpdate.Keep && old.secretRef != config.secretRef) return@withLock DomainResult.Err(DomainError.Validation("immutable_secret_ref", "Secret reference cannot change while keeping the secret"))
        val actualRef = old?.secretRef ?: config.secretRef
        val nextConfig = if (actualRef != config.secretRef) AiProviderConfig.of(config.id, config.name, config.kind, config.baseUrl, config.apiWireMode, config.defaultHeaders, config.additionalSensitiveHeaderNames, actualRef, config.hasApiKey, config.enabled, config.updatedAtEpochMs) else config
        val nextProviders = providersState.value.filterNot { it.id == config.id } + nextConfig
        commit(nextProviders, poolsState.value, routingState.value, mapOf(actualRef to secretUpdate), emptySet())
        if (secretUpdate is SecretUpdate.Set) DomainResult.Ok(nextConfig.copyFlags(true)) else DomainResult.Ok(nextConfig.copyFlags(secretStore.has(actualRef)))
    } }
    override suspend fun deleteProvider(id: ProviderId, forceDetach: Boolean): DomainResult<Unit> = withContext(ioDispatcher) { lock.withLock {
        val provider = providersState.value.firstOrNull { it.id == id } ?: return@withLock DomainResult.Err(DomainError.NotFound("provider", id.value, "Provider not found"))
        val refs = poolsState.value.filter { it.providerId == id }
        if (refs.isNotEmpty() && !forceDetach) return@withLock DomainResult.Err(DomainError.Conflict.of("provider", id.value, setOf("poolEntries"), "Provider is referenced by pool entries"))
        val deletes = setOf(provider.secretRef) + refs.mapNotNull { it.overrideSecretRef }
        commit(providersState.value.filterNot { it.id == id }, poolsState.value.filterNot { forceDetach && it.providerId == id }, routingState.value, emptyMap(), deletes)
        DomainResult.Ok(Unit)
    } }
    override suspend fun savePoolEntry(entry: AiPoolEntry, overrideSecretUpdate: SecretUpdate): DomainResult<AiPoolEntry> = withContext(ioDispatcher) { lock.withLock {
        if (providersState.value.none { it.id == entry.providerId }) return@withLock DomainResult.Err(DomainError.NotFound("provider", entry.providerId.value, "Provider not found"))
        val update = entry.overrideSecretRef?.let { mapOf(it to overrideSecretUpdate) } ?: emptyMap()
        val next = poolsState.value.filterNot { it.id == entry.id } + entry
        commit(providersState.value, next, routingState.value, update, if (overrideSecretUpdate == SecretUpdate.Clear) entry.overrideSecretRef?.let(::setOf) ?: emptySet() else emptySet())
        DomainResult.Ok(entry.copyFlags(entry.overrideSecretRef?.let { secretStore.has(it) } ?: false))
    } }
    override suspend fun deletePoolEntry(id: PoolEntryId): DomainResult<Unit> = withContext(ioDispatcher) { lock.withLock {
        val old = poolsState.value.firstOrNull { it.id == id } ?: return@withLock DomainResult.Err(DomainError.NotFound("poolEntry", id.value, "Pool entry not found"))
        commit(providersState.value, poolsState.value.filterNot { it.id == id }, routingState.value, emptyMap(), old.overrideSecretRef?.let(::setOf) ?: emptySet()); DomainResult.Ok(Unit)
    } }
    override suspend fun updateRoutingConfig(config: AiRoutingConfig): DomainResult<AiRoutingConfig> = withContext(ioDispatcher) { lock.withLock {
        if (config.cooldownSeconds < 0 || config.maxFailoverAttempts < 0 || config.connectTimeoutMs <= 0 || config.readTimeoutMs <= 0) return@withLock DomainResult.Err(DomainError.Validation("invalid_routing_config", "Routing values are outside supported ranges"))
        commit(providersState.value, poolsState.value, config, emptyMap(), emptySet()); DomainResult.Ok(config)
    } }

    private suspend fun commit(providers: List<AiProviderConfig>, pools: List<AiPoolEntry>, routing: AiRoutingConfig, updates: Map<String, SecretUpdate>, deletes: Set<String>) = backupStore.inSecretTransaction {
        val sensitive = linkedMapOf<String, JsonObject>()
        val previousSensitive = blobStore.read(snapshotKey)?.let { bytes ->
            runCatching { json.parseToJsonElement(bytes.decodeToString()).jsonObject["sensitiveHeaders"]?.jsonObject ?: JsonObject(emptyMap()) }
                .getOrDefault(JsonObject(emptyMap()))
        } ?: JsonObject(emptyMap())
        val cleanProviders = providers.map { p ->
            val secretHeaders = linkedMapOf<String, String>()
            val clean = p.defaultHeaders.filter { (name, value) ->
                if (isSensitive(name, p.additionalSensitiveHeaderNames)) { secretHeaders[name] = value; false } else true
            }
            val refs = linkedMapOf<String, JsonPrimitive>()
            secretHeaders.forEach { (name, value) -> val ref="header:${p.id.value}:${name.lowercase()}"; updatesRef(ref, value); refs[name] = JsonPrimitive(ref) }
            if (refs.isEmpty()) {
                previousSensitive[p.id.value]?.jsonObject?.forEach { (name, ref) -> refs[name] = ref.jsonPrimitive }
            }
            sensitive[p.id.value] = JsonObject(refs)
            AiProviderConfig.of(p.id,p.name,p.kind,p.baseUrl,p.apiWireMode,clean,p.additionalSensitiveHeaderNames,p.secretRef,p.hasApiKey,p.enabled,p.updatedAtEpochMs)
        }
        val oldBytes = blobStore.read(snapshotKey)
        val effectiveUpdates = updates + pendingHeaderUpdates
        pendingHeaderUpdates.clear()
        val oldSecrets = (effectiveUpdates.keys + deletes).toSet()
        val tx = UUID.randomUUID().toString()
        backupStore.writeEncryptedBackup(tx, oldSecrets)
        val payload = snapshot(cleanProviders,pools,routing,sensitive)
        val effectiveDeletes = deletes + effectiveUpdates.filterValues { it == SecretUpdate.Clear }.keys
        val added = effectiveUpdates.filterValues { it is SecretUpdate.Set }.keys.filter { !secretStore.has(it) }
        blobStore.put(journalKey, buildJsonObject { put("txId",tx); put("state","PENDING"); put("old",oldBytes?.decodeToString().orEmpty()); put("new",payload); put("addedRefs",JsonArray(added.map(::JsonPrimitive))); put("deleteRefs",JsonArray(effectiveDeletes.map(::JsonPrimitive))) }.toString().toByteArray())
        effectiveUpdates.forEach { (ref, update) -> when(update) { SecretUpdate.Keep -> Unit; SecretUpdate.Clear -> Unit; is SecretUpdate.Set -> secretStore.put(ref, update.secret) } }
        blobStore.put(snapshotKey,payload.toByteArray())
        effectiveDeletes.forEach { secretStore.delete(it) }
        writeJournalState(buildJsonObject {
            put("txId", tx)
            put("state", "COMMITTED")
            put("old", oldBytes?.decodeToString().orEmpty())
            put("new", payload)
            put("addedRefs", JsonArray(added.map(::JsonPrimitive)))
            put("deleteRefs", JsonArray(effectiveDeletes.map(::JsonPrimitive)))
        }, "COMMITTED")
        backupStore.deleteEncryptedBackup(tx)
        providersState.value = cleanProviders.map { it.copyFlags(secretStore.has(it.secretRef)) }
        poolsState.value = pools.map { it.copyFlags(it.overrideSecretRef?.let { ref -> secretStore.has(ref) } ?: false) }; routingState.value = routing
    }
    private fun writeJournalState(journal: JsonObject, state: String) {
        blobStore.put(journalKey, JsonObject(journal + ("state" to JsonPrimitive(state))).toString().toByteArray())
    }

    private fun updatesRef(ref: String, value: String) { pendingHeaderUpdates[ref] = SecretUpdate.Set(SecretMaterial.of(value)) }
    private val pendingHeaderUpdates = mutableMapOf<String, SecretUpdate>()
    private fun snapshot(providers: List<AiProviderConfig>, pools: List<AiPoolEntry>, routing: AiRoutingConfig, sensitive: Map<String,JsonObject>): String = buildJsonObject {
        put("schemaVersion",1); put("providers",JsonArray(providers.map(::encodeProvider))); put("poolEntries",JsonArray(pools.map(::encodePool))); put("routing",encodeRouting(routing)); put("sensitiveHeaders",JsonObject(sensitive))
    }.toString()
    private fun encodeProvider(p: AiProviderConfig)=buildJsonObject { put("id",p.id.value); put("name",p.name); put("kind",p.kind.name); put("baseUrl",p.baseUrl); put("apiWireMode",p.apiWireMode?.name?.let(::JsonPrimitive) ?: JsonNull); put("defaultHeaders",JsonObject(p.defaultHeaders.mapValues { JsonPrimitive(it.value) })); put("additionalSensitiveHeaderNames",JsonArray(p.additionalSensitiveHeaderNames.map(::JsonPrimitive))); put("secretRef",p.secretRef); put("hasApiKey",p.hasApiKey); put("enabled",p.enabled); put("updatedAtEpochMs",p.updatedAtEpochMs) }
    private fun encodePool(p: AiPoolEntry)=buildJsonObject { put("id",p.id.value); put("providerId",p.providerId.value); put("modelId",p.modelId); put("displayName",p.displayName); put("priority",p.priority); put("weight",p.weight); put("enabled",p.enabled); put("overrideSecretRef",p.overrideSecretRef?.let(::JsonPrimitive) ?: JsonNull); put("hasOverrideApiKey",p.hasOverrideApiKey); put("sampling",encodeSampling(p.sampling)) }
    private fun encodeSampling(s: SamplingConfig)=buildJsonObject { val stop = s.stopSequences; put("temperature",s.temperature?.let(::JsonPrimitive) ?: JsonNull); put("topP",s.topP?.let(::JsonPrimitive) ?: JsonNull); put("topK",s.topK?.let(::JsonPrimitive) ?: JsonNull); put("maxOutputTokens",s.maxOutputTokens?.let(::JsonPrimitive) ?: JsonNull); put("presencePenalty",s.presencePenalty?.let(::JsonPrimitive) ?: JsonNull); put("frequencyPenalty",s.frequencyPenalty?.let(::JsonPrimitive) ?: JsonNull); put("stopSequences",if(stop is OptionalField.Explicit) buildJsonObject { put("state","explicit"); put("values",JsonArray(stop.value.map(::JsonPrimitive))) } else buildJsonObject { put("state","unset") }) }
    private fun encodeRouting(r: AiRoutingConfig)=buildJsonObject { put("stickySessionEnabled",r.stickySessionEnabled); put("cooldownSeconds",r.cooldownSeconds); put("maxFailoverAttempts",r.maxFailoverAttempts); put("connectTimeoutMs",r.connectTimeoutMs); put("readTimeoutMs",r.readTimeoutMs) }
    private fun decodeProvider(o: JsonElement): AiProviderConfig { val x=o.jsonObject; return AiProviderConfig.of(ProviderId(x.getValue("id").jsonPrimitive.content),x.getValue("name").jsonPrimitive.content,ProviderKind.valueOf(x.getValue("kind").jsonPrimitive.content),x.getValue("baseUrl").jsonPrimitive.content,x["apiWireMode"]?.jsonPrimitive?.contentOrNull?.let(OpenAiWireMode::valueOf),x.getValue("defaultHeaders").jsonObject.mapValues { it.value.jsonPrimitive.content },x.getValue("additionalSensitiveHeaderNames").jsonArray.map { it.jsonPrimitive.content }.toSet(),x.getValue("secretRef").jsonPrimitive.content,x.getValue("hasApiKey").jsonPrimitive.boolean,x.getValue("enabled").jsonPrimitive.boolean,x.getValue("updatedAtEpochMs").jsonPrimitive.long) }
    private fun decodePool(e: JsonElement): AiPoolEntry { val x=e.jsonObject; val s=x.getValue("sampling").jsonObject; val stop=s.getValue("stopSequences").jsonObject; val sequences: OptionalField<List<String>> = if(stop.getValue("state").jsonPrimitive.content=="unset") OptionalField.Unset else OptionalField.Explicit.ofList(stop.getValue("values").jsonArray.map { it.jsonPrimitive.content }); val sampling=SamplingConfig.of(s["temperature"]?.jsonPrimitive?.doubleOrNull,s["topP"]?.jsonPrimitive?.doubleOrNull,s["topK"]?.jsonPrimitive?.intOrNull,s["maxOutputTokens"]?.jsonPrimitive?.intOrNull,s["presencePenalty"]?.jsonPrimitive?.doubleOrNull,s["frequencyPenalty"]?.jsonPrimitive?.doubleOrNull,sequences); return AiPoolEntry.of(PoolEntryId(x.getValue("id").jsonPrimitive.content),ProviderId(x.getValue("providerId").jsonPrimitive.content),x.getValue("modelId").jsonPrimitive.content,x.getValue("displayName").jsonPrimitive.content,x.getValue("priority").jsonPrimitive.int,x.getValue("weight").jsonPrimitive.int,x.getValue("enabled").jsonPrimitive.boolean,x["overrideSecretRef"]?.jsonPrimitive?.contentOrNull,x.getValue("hasOverrideApiKey").jsonPrimitive.boolean,sampling) }
    private fun decodeRouting(o: JsonObject)=AiRoutingConfig(o.getValue("stickySessionEnabled").jsonPrimitive.boolean,o.getValue("cooldownSeconds").jsonPrimitive.int,o.getValue("maxFailoverAttempts").jsonPrimitive.int,o.getValue("connectTimeoutMs").jsonPrimitive.long,o.getValue("readTimeoutMs").jsonPrimitive.long)
    private fun isSensitive(name: String, additional: Set<String>)=name.lowercase() in (setOf("authorization","proxy-authorization","x-api-key","api-key","x-goog-api-key","cookie","set-cookie","proxy-authenticate","www-authenticate","api_key","apikey","token","secret") + additional.map { it.lowercase() })
    private fun integrity(code: String): DomainResult.Err = DomainResult.Err(DomainError.IntegrityFailed(code,"AI configuration integrity validation failed"))
    private fun AiProviderConfig.copyFlags(flag: Boolean)=AiProviderConfig.of(id,name,kind,baseUrl,apiWireMode,defaultHeaders,additionalSensitiveHeaderNames,secretRef,flag,enabled,updatedAtEpochMs)
    private fun AiPoolEntry.copyFlags(flag: Boolean)=AiPoolEntry.of(id,providerId,modelId,displayName,priority,weight,enabled,overrideSecretRef,flag,sampling)
}
