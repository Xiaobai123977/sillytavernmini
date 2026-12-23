package com.stmini.app.platform

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class PersistentSpeechConfigRepository(
    private val secretStore: SecretStore,
    private val backupStore: TransactionalSecretBackupStore,
    private val blobStore: RecoverableBlobStore,
    private val secretTransactionMutex: Mutex,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SpeechConfigRepository {
    private val lock = Mutex()
    private val json = Json { encodeDefaults = true }
    private val snapshotKey = "speech_config_snapshot"
    private val initializedKey = "speech_config_initialized"
    private val journalKey = "speech_config_tx_journal"
    private val state = MutableStateFlow(SpeechConfig.of())
    override val config: StateFlow<SpeechConfig> = state.asStateFlow()

    suspend fun recoverOnStartup(): DomainResult<Unit> = withContext(ioDispatcher) { lock.withLock {
        try {
            val journal = blobStore.read(journalKey)?.let { json.parseToJsonElement(it.decodeToString()).jsonObject }
            val status = journal?.get("state")?.jsonPrimitive?.content
            val journalTxId = journal?.get("txId")?.jsonPrimitive?.content
            if (journal != null && (journalTxId == null || !isOwnedSpeechBackupId(journalTxId))) {
                return@withLock integrity("invalid_speech_journal_namespace")
            }
            if (journal != null && status == "PENDING") {
                val tx = journal.getValue("txId").jsonPrimitive.content
                val old = journal.getValue("old").jsonPrimitive.content
                val next = journal.getValue("new").jsonPrimitive.content
                val current = blobStore.read(snapshotKey)?.decodeToString()
                if (current == next) {
                    journal.getValue("deleteRefs").jsonArray.forEach { secretStore.delete(it.jsonPrimitive.content) }
                    writeJournal(journal, "COMMITTED")
                } else {
                    backupStore.restoreEncryptedBackup(tx).forEach { (ref, value) -> if (value == null) secretStore.delete(ref) else secretStore.put(ref, value) }
                    journal.getValue("addedRefs").jsonArray.forEach { secretStore.delete(it.jsonPrimitive.content) }
                    if (old.isBlank()) blobStore.remove(snapshotKey) else blobStore.put(snapshotKey, old.toByteArray())
                    writeJournal(journal, "ORPHANED")
                }
                backupStore.deleteEncryptedBackup(tx)
            } else if (journal != null && status in setOf("COMMITTED", "ORPHANED")) backupStore.deleteEncryptedBackup(journalTxId!!)
            val active = journalTxId
            backupStore.listBackupIds("speech_").filterNot { it == active }.forEach { backupStore.deleteEncryptedBackup(it) }
            val raw = blobStore.read(snapshotKey)
            if (raw != null) {
                val root = json.parseToJsonElement(raw.decodeToString()).jsonObject
                if (root["schemaVersion"]?.jsonPrimitive?.int != 1) return@withLock integrity("speech_config_schema_invalid")
                val decoded = decode(root)
                if (decoded.hasApiKey && !secretStore.has(decoded.secretRef)) return@withLock integrity("speech_api_key_missing")
                state.value = decoded.copySecret(secretStore.has(decoded.secretRef))
            } else {
                if (blobStore.read(initializedKey) != null) return@withLock integrity("speech_snapshot_missing")
                if (secretStore.has("speech_api_key")) return@withLock integrity("speech_snapshot_missing")
                state.value = SpeechConfig.of()
            }
            DomainResult.Ok(Unit)
        } catch (e: CancellationException) { throw e
        } catch (e: Error) { throw e
        } catch (e: SecretStoreIntegrityException) { DomainResult.Err(e.domainError)
        } catch (_: Exception) { integrity("speech_config_recovery_failed") }
    } }

    override suspend fun saveConfig(config: SpeechConfig, secretUpdate: SecretUpdate): DomainResult<SpeechConfig> = withContext(ioDispatcher) { lock.withLock {
        try {
            val ref = state.value.secretRef.ifBlank { config.secretRef }
            val next = SpeechConfig.of(config.engine, config.autoSpeak, config.voiceBubbles, config.baseUrl, config.speechPath, config.model, config.voice, config.speed, config.instructions, config.authMode, ref, when (secretUpdate) { is SecretUpdate.Set -> true; SecretUpdate.Clear -> false; SecretUpdate.Keep -> secretStore.has(ref) })
            val effective = when (secretUpdate) { SecretUpdate.Keep -> emptyMap(); SecretUpdate.Clear -> mapOf(ref to null); is SecretUpdate.Set -> mapOf(ref to secretUpdate.secret) }
            commit(next, effective, if (secretUpdate == SecretUpdate.Clear) setOf(ref) else emptySet())
            val result = next.copySecret(secretStore.has(ref))
            state.value = result
            DomainResult.Ok(result)
        } catch (e: CancellationException) { throw e }
        catch (e: Error) { throw e }
        catch (e: SecretStoreIntegrityException) { DomainResult.Err(e.domainError) }
        catch (e: Exception) { DomainResult.Err(DomainError.IntegrityFailed("speech_config_save_failed", "Speech configuration could not be saved")) }
    } }

    override suspend fun clearEndpoint(): DomainResult<SpeechConfig> {
        val current = state.value
        return saveConfig(SpeechConfig.of(current.engine, current.autoSpeak, current.voiceBubbles, "", current.speechPath, current.model, current.voice, current.speed, current.instructions, current.authMode, current.secretRef, false), SecretUpdate.Clear)
    }

    private suspend fun commit(next: SpeechConfig, updates: Map<String, SecretMaterial?>, deletes: Set<String>) = backupStore.inSecretTransaction {
        val oldBytes = blobStore.read(snapshotKey)
        val nextText = encode(next)
        val refs = updates.keys + deletes
        val tx = "speech_${UUID.randomUUID()}"
        backupStore.writeEncryptedBackup(tx, refs)
        val added = updates.filterValues { it != null }.keys.filterNot { secretStore.has(it) }
        val pending = buildJsonObject {
            put("txId", tx); put("state", "PENDING"); put("old", oldBytes?.decodeToString().orEmpty()); put("new", nextText)
            put("addedRefs", JsonArray(added.map(::JsonPrimitive))); put("deleteRefs", JsonArray(deletes.map(::JsonPrimitive)))
        }
        blobStore.put(journalKey, pending.toString().toByteArray())
        updates.forEach { (ref, value) -> if (value != null) secretStore.put(ref, value) }
        blobStore.put(snapshotKey, nextText.toByteArray())
        blobStore.put(initializedKey, byteArrayOf(1))
        deletes.forEach { secretStore.delete(it) }
        writeJournal(pending, "COMMITTED")
        backupStore.deleteEncryptedBackup(tx)
    }

    private fun encode(c: SpeechConfig) = buildJsonObject {
        put("schemaVersion", 1); put("engine", c.engine.name); put("autoSpeak", c.autoSpeak.name); put("voiceBubbles", c.voiceBubbles)
        put("baseUrl", c.baseUrl); put("speechPath", c.speechPath); put("model", c.model); put("voice", c.voice); put("speed", c.speed)
        put("instructions", c.instructions); put("authMode", c.authMode.name); put("secretRef", c.secretRef); put("hasApiKey", c.hasApiKey)
    }.toString()
    private fun decode(root: JsonObject) = SpeechConfig.of(
        TtsEngineKind.valueOf(root.getValue("engine").jsonPrimitive.content), AutoSpeakMode.valueOf(root.getValue("autoSpeak").jsonPrimitive.content),
        root.getValue("voiceBubbles").jsonPrimitive.boolean, root.getValue("baseUrl").jsonPrimitive.content, root.getValue("speechPath").jsonPrimitive.content,
        root.getValue("model").jsonPrimitive.content, root.getValue("voice").jsonPrimitive.content, root.getValue("speed").jsonPrimitive.double,
        root.getValue("instructions").jsonPrimitive.content, SpeechAuthMode.valueOf(root.getValue("authMode").jsonPrimitive.content),
        root.getValue("secretRef").jsonPrimitive.content, root.getValue("hasApiKey").jsonPrimitive.boolean,
    )
    private fun writeJournal(journal: JsonObject, status: String) { blobStore.put(journalKey, JsonObject(journal + ("state" to JsonPrimitive(status))).toString().toByteArray()) }
    private fun isOwnedSpeechBackupId(txId: String): Boolean = isValidBackupTxId(txId) &&
        txId.startsWith("speech_") && txId.length > "speech_".length

    private fun integrity(code: String): DomainResult.Err = DomainResult.Err(DomainError.IntegrityFailed(code, "Speech configuration integrity validation failed"))
    private fun SpeechConfig.copySecret(has: Boolean) = SpeechConfig.of(engine, autoSpeak, voiceBubbles, baseUrl, speechPath, model, voice, speed, instructions, authMode, secretRef, has)
}
