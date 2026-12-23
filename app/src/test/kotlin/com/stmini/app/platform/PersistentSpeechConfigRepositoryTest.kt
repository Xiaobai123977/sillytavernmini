package com.stmini.app.platform

import com.stmini.core.model.*
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PersistentSpeechConfigRepositoryTest {
    private class Secrets : SecretStore {
        val values = linkedMapOf<String, SecretMaterial>()
        override suspend fun get(ref: String) = values[ref]
        override suspend fun put(ref: String, secret: SecretMaterial) { values[ref] = secret }
        override suspend fun delete(ref: String) { values.remove(ref) }
        override suspend fun has(ref: String) = values.containsKey(ref)
    }
    private class Backups(private val secrets: Secrets) : TransactionalSecretBackupStore {
        val values = linkedMapOf<String, Map<String, SecretMaterial?>>()
        override suspend fun <T> inSecretTransaction(block: suspend () -> T) = block()
        override suspend fun writeEncryptedBackup(txId: String, refsToBackup: Set<String>) { values[txId] = refsToBackup.associateWith { secrets.get(it) } }
        override suspend fun restoreEncryptedBackup(txId: String) = values[txId] ?: error("missing")
        override suspend fun deleteEncryptedBackup(txId: String) { values.remove(txId) }
        override suspend fun listBackupIds(prefix: String?) = values.keys.filter { prefix == null || it.startsWith(prefix) }.toSet()
    }
    private data class Fixture(val root: File, val secrets: Secrets, val backup: Backups, val blob: RecoverableBlobStore, val repo: PersistentSpeechConfigRepository, val ai: PersistentAiConfigRepository)
    private suspend fun fixture(): Fixture {
        val root = Files.createTempDirectory("speech-test").toFile()
        val secrets = Secrets(); val backup = Backups(secrets); val mutex = kotlinx.coroutines.sync.Mutex()
        val blob = RecoverableBlobStore(File(root, "storage"), object : Clock { override fun nowEpochMs() = System.currentTimeMillis() })
        return Fixture(root, secrets, backup, blob, PersistentSpeechConfigRepository(secrets, backup, blob, mutex), PersistentAiConfigRepository(secrets, backup, blob, mutex))
    }

    @Test fun `system config is ready without key and API config survives reload`() = runBlocking {
        val f = fixture(); try {
            assertTrue(f.repo.recoverOnStartup() is DomainResult.Ok)
            assertTrue(f.repo.config.value.ready)
            val cfg = SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = "https://tts.example/v1", model = "tts-1", voice = "alloy", hasApiKey = true)
            assertTrue(f.repo.saveConfig(cfg, SecretUpdate.Set(SecretMaterial.of("speech-secret"))) is DomainResult.Ok)
            val reload = PersistentSpeechConfigRepository(f.secrets, f.backup, f.blob, kotlinx.coroutines.sync.Mutex())
            assertTrue(reload.recoverOnStartup() is DomainResult.Ok)
            assertEquals("tts-1", reload.config.value.model)
            assertTrue(reload.config.value.hasApiKey)
            f.secrets.delete("speech_api_key")
            assertTrue((reload.recoverOnStartup() as DomainResult.Err).error is DomainError.IntegrityFailed)
        } finally { f.root.deleteRecursively() }
    }

    @Test fun `AI recovery preserves speech pending backup and speech recovery restores its secret`() = runBlocking {
        val f = fixture(); try {
            assertTrue(f.repo.saveConfig(SpeechConfig.of(), SecretUpdate.Keep) is DomainResult.Ok)
            f.secrets.put("speech_api_key", SecretMaterial.of("old"))
            val oldSnapshot = f.blob.read("speech_config_snapshot")!!.decodeToString()
            f.backup.writeEncryptedBackup("speech_tx-1", setOf("speech_api_key"))
            f.secrets.put("speech_api_key", SecretMaterial.of("new"))
            val next = """{"schemaVersion":1,"engine":"OPENAI_COMPATIBLE","autoSpeak":"OFF","voiceBubbles":true,"baseUrl":"https://tts.example","speechPath":"/audio/speech","model":"m","voice":"v","speed":1.0,"instructions":"","authMode":"BEARER","secretRef":"speech_api_key","hasApiKey":true}"""
            val journal = buildJsonObject { put("txId", "speech_tx-1"); put("state", "PENDING"); put("old", oldSnapshot); put("new", next); put("addedRefs", JsonArray(emptyList())); put("deleteRefs", JsonArray(emptyList())) }
            f.blob.put("speech_config_tx_journal", journal.toString().toByteArray())
            assertTrue(f.ai.recoverOnStartup() is DomainResult.Ok)
            assertTrue(f.backup.listBackupIds("speech_").contains("speech_tx-1"))
            assertTrue(f.repo.recoverOnStartup() is DomainResult.Ok)
            assertEquals("old", f.secrets.get("speech_api_key")?.unsafeReveal())
            assertTrue(f.backup.listBackupIds("speech_").isEmpty())
        } finally { f.root.deleteRecursively() }
    }

    @Test fun `speech journal rejects AI and legacy backup namespaces without touching backups or secrets`() = runBlocking {
        for (txId in listOf("ai_tx1", "legacytx")) {
            for (status in listOf("PENDING", "COMMITTED")) {
                val f = fixture(); try {
                    val initialConfig = f.repo.config.value
                    val ref = "secret_$txId"
                    f.secrets.put(ref, SecretMaterial.of("current-$txId"))
                    f.backup.writeEncryptedBackup(txId, setOf(ref))
                    val journal = buildJsonObject {
                        put("txId", txId); put("state", status); put("old", ""); put("new", "")
                        put("addedRefs", JsonArray(emptyList())); put("deleteRefs", JsonArray(emptyList()))
                    }
                    f.blob.put("speech_config_tx_journal", journal.toString().toByteArray())

                    val result = f.repo.recoverOnStartup() as DomainResult.Err
                    assertEquals("invalid_speech_journal_namespace", (result.error as DomainError.IntegrityFailed).code)
                    assertTrue(f.backup.values.containsKey(txId))
                    assertEquals("current-$txId", f.secrets.get(ref)?.unsafeReveal())
                    assertSame(initialConfig, f.repo.config.value)
                } finally { f.root.deleteRecursively() }
            }
        }
    }

    @Test fun `speech journal rejects malformed transaction IDs before backup access or state publication`() = runBlocking {
        val invalidIds = listOf("speech_bad/name", """speech_bad\name""", "speech_bad..name", "speech_bad.name", "speech_" + "a".repeat(122))
        for (txId in invalidIds) {
            for (status in listOf("PENDING", "COMMITTED")) {
                val f = fixture(); try {
                    val initialConfig = f.repo.config.value
                    f.backup.writeEncryptedBackup("speech_keep", emptySet())
                    f.secrets.put("speech_api_key", SecretMaterial.of("preserved"))
                    val journal = buildJsonObject {
                        put("txId", txId); put("state", status); put("old", ""); put("new", "")
                        put("addedRefs", JsonArray(emptyList())); put("deleteRefs", JsonArray(emptyList()))
                    }
                    f.blob.put("speech_config_tx_journal", journal.toString().toByteArray())

                    val result = f.repo.recoverOnStartup() as DomainResult.Err
                    assertEquals("invalid_speech_journal_namespace", (result.error as DomainError.IntegrityFailed).code)
                    assertEquals(setOf("speech_keep"), f.backup.values.keys)
                    assertEquals("preserved", f.secrets.get("speech_api_key")?.unsafeReveal())
                    assertSame(initialConfig, f.repo.config.value)
                } finally { f.root.deleteRecursively() }
            }
        }
    }

    @Test fun `clear endpoint deletes key and rotation sees all namespaces`() = runBlocking {
        val f = fixture(); try {
            f.repo.saveConfig(SpeechConfig.of(engine = TtsEngineKind.OPENAI_COMPATIBLE, baseUrl = "https://tts.example", hasApiKey = true), SecretUpdate.Set(SecretMaterial.of("x")))
            assertTrue(f.repo.clearEndpoint() is DomainResult.Ok)
            assertFalse(f.secrets.has("speech_api_key"))
            f.backup.writeEncryptedBackup("speech_pending", setOf("speech_api_key"))
            assertTrue(f.backup.listBackupIds(null).contains("speech_pending"))
        } finally { f.root.deleteRecursively() }
    }

    @Test fun `corrupt snapshot fails closed`() = runBlocking {
        val f = fixture(); try { f.blob.put("speech_config_snapshot", "broken".toByteArray()); assertTrue((f.repo.recoverOnStartup() as DomainResult.Err).error is DomainError.IntegrityFailed) } finally { f.root.deleteRecursively() }
    }
}
