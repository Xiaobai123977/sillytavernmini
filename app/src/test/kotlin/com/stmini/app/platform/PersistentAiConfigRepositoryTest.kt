package com.stmini.app.platform

import com.stmini.app.di.AppBootstrapHolder
import com.stmini.app.di.AppBootstrapState
import com.stmini.app.di.SafeBootstrapError
import com.stmini.app.di.StminiAppContainer
import com.stmini.core.model.AiPoolEntry
import com.stmini.core.model.AiProviderConfig
import com.stmini.core.model.AiRoutingConfig
import com.stmini.core.model.Clock
import com.stmini.core.model.DomainError
import com.stmini.core.model.DomainResult
import com.stmini.core.model.OpenAiWireMode
import com.stmini.core.model.OptionalField
import com.stmini.core.model.PoolEntryId
import com.stmini.core.model.ProviderId
import com.stmini.core.model.ProviderKind
import com.stmini.core.model.SamplingConfig
import com.stmini.core.model.SecretMaterial
import com.stmini.core.model.SecretUpdate
import com.stmini.core.storage.store.RecoverableBlobStore
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class PersistentAiConfigRepositoryTest {
    private class TestCipher(val threads: MutableList<String> = mutableListOf()) : SecretCipher {
        private val keys = mutableMapOf<Int, ByteArray>()
        override fun createKey(aliasVersion: Int) { keys.putIfAbsent(aliasVersion, ByteArray(32) { (it + aliasVersion).toByte() }) }
        override fun deleteKey(aliasVersion: Int) { keys.remove(aliasVersion) }
        override fun encrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray = crypt(javax.crypto.Cipher.ENCRYPT_MODE, aliasVersion, iv, aad, plaintext)
        override fun decrypt(aliasVersion: Int, iv: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray = crypt(javax.crypto.Cipher.DECRYPT_MODE, aliasVersion, iv, aad, ciphertext)
        private fun crypt(mode: Int, version: Int, iv: ByteArray, aad: ByteArray, input: ByteArray): ByteArray {
            threads += Thread.currentThread().name
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(mode, javax.crypto.spec.SecretKeySpec(keys[version] ?: error("missing key"), "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(input)
        }
    }

    private data class Fixture(
        val root: File,
        val cipher: TestCipher,
        val secret: AndroidKeystoreSecretStore,
        val blob: RecoverableBlobStore,
        val repository: PersistentAiConfigRepository,
    )

    private suspend fun fixture(ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO): Fixture {
        val root = Files.createTempDirectory("ai-config-test").toFile()
        val cipher = TestCipher()
        val mutex = Mutex()
        val secret = AndroidKeystoreSecretStore(File(root, "secrets"), cipher, mutex)
        secret.initialize()
        val blob = RecoverableBlobStore(File(root, "storage"), object : Clock { override fun nowEpochMs() = System.currentTimeMillis() })
        val repository = PersistentAiConfigRepository(secret, secret, blob, mutex, ioDispatcher)
        return Fixture(root, cipher, secret, blob, repository)
    }

    private fun provider(headers: Map<String, String> = emptyMap()) = AiProviderConfig.of(
        id = ProviderId("provider-1"), name = "Provider", kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://API.Example.test/v1", apiWireMode = OpenAiWireMode.RESPONSES,
        defaultHeaders = headers, additionalSensitiveHeaderNames = setOf("x-custom-secret"),
        secretRef = "provider-secret", hasApiKey = false, enabled = false, updatedAtEpochMs = 123456L,
    )

    @Test
    fun `all schema fields and optional states survive snapshot reload`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            val configured = provider(mapOf("User-Agent" to "stmini", "Authorization" to "Bearer header", "X-Custom-Secret" to "custom-header"))
            val saved = f.repository.saveProvider(configured, SecretUpdate.Set(SecretMaterial.of("api-key")))
            assertTrue(saved is DomainResult.Ok)
            val unsetPool = AiPoolEntry.of(PoolEntryId("pool-unset"), ProviderId("provider-1"), "model-unset", "Unset", 7, 3, false, "override-unset", false, SamplingConfig.of(0.2, 0.8, 40, 2048, -0.1, 0.3, OptionalField.Unset))
            val explicitPool = AiPoolEntry.of(PoolEntryId("pool-explicit"), ProviderId("provider-1"), "model-explicit", "Explicit", 8, 2, true, "override-explicit", false, SamplingConfig.of(stopSequences = OptionalField.Explicit.ofList(emptyList())))
            assertTrue(f.repository.savePoolEntry(unsetPool, SecretUpdate.Set(SecretMaterial.of("override-one"))) is DomainResult.Ok)
            assertTrue(f.repository.savePoolEntry(explicitPool, SecretUpdate.Set(SecretMaterial.of("override-two"))) is DomainResult.Ok)
            val routing = AiRoutingConfig(false, 0, 0, 1, 2)
            assertTrue(f.repository.updateRoutingConfig(routing) is DomainResult.Ok)
            val journal = Json.parseToJsonElement(f.blob.read("ai_config_tx_journal")!!.decodeToString()).jsonObject
            assertTrue(journal.getValue("oldConfigSnapshot").jsonPrimitive.isString)
            assertTrue(journal.getValue("newConfigSnapshot").jsonPrimitive.content.contains("routing"))
            assertTrue(journal.getValue("affectedSecretRefs").jsonArray.isNotEmpty())
            assertTrue(journal.getValue("affectedSecretRefs").jsonArray.all { it.jsonPrimitive.content.isNotBlank() })
            assertTrue(journal.getValue("newlyAddedSecretRefs").jsonArray.all { it.jsonPrimitive.content.isNotBlank() })
            assertTrue(journal.getValue("deleteSecretRefs").jsonArray.all { it.jsonPrimitive.content.isNotBlank() })
            assertTrue(journal.getValue("createdAtEpochMs").jsonPrimitive.long > 0)
            val raw = f.blob.read("ai_config_snapshot")!!.decodeToString()
            assertFalse(raw.contains("Bearer header"))
            assertFalse(raw.contains("custom-header"))

            val reloaded = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(reloaded.recoverOnStartup() is DomainResult.Ok)
            val restored = reloaded.providers.value.single()
            assertEquals("Provider", restored.name)
            assertEquals(ProviderKind.OPENAI_COMPATIBLE, restored.kind)
            assertEquals("https://api.example.test/v1", restored.baseUrl)
            assertEquals(OpenAiWireMode.RESPONSES, restored.apiWireMode)
            assertEquals(mapOf("User-Agent" to "stmini", "Authorization" to "Bearer header", "X-Custom-Secret" to "custom-header"), restored.defaultHeaders)
            assertEquals(setOf("x-custom-secret"), restored.additionalSensitiveHeaderNames)
            assertEquals("provider-secret", restored.secretRef)
            assertTrue(restored.hasApiKey)
            assertFalse(restored.enabled)
            assertEquals(123456L, restored.updatedAtEpochMs)
            assertEquals(routing, reloaded.routingConfig.value)
            val pools = reloaded.poolEntries.value.associateBy { it.id.value }
            assertTrue(pools.getValue("pool-unset").sampling.stopSequences is OptionalField.Unset)
            val explicit = pools.getValue("pool-explicit").sampling.stopSequences
            assertTrue(explicit is OptionalField.Explicit)
            assertTrue((explicit as OptionalField.Explicit).value.isEmpty())
            assertTrue(pools.getValue("pool-unset").hasOverrideApiKey)
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `invalid routing values are rejected and sensitive header loss fails closed`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            val invalidRouting = f.repository.updateRoutingConfig(AiRoutingConfig(connectTimeoutMs = 0))
            assertEquals("invalid_routing_config", (invalidRouting as DomainResult.Err).error.code)
            assertTrue(invalidRouting.error is DomainError.Validation)
            assertTrue(f.repository.saveProvider(provider(mapOf("Authorization" to "Bearer x")), SecretUpdate.Set(SecretMaterial.of("key"))) is DomainResult.Ok)
            f.secret.delete("header:provider-1:authorization")
            val reloaded = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            val result = reloaded.recoverOnStartup()
            assertEquals("missing_sensitive_header", (result as DomainResult.Err).error.code)
            assertTrue(reloaded.providers.value.isEmpty())
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `pending overwrite and clear restore the old secret and retain orphaned journal state`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            assertTrue(f.repository.saveProvider(provider(), SecretUpdate.Set(SecretMaterial.of("old-key"))) is DomainResult.Ok)
            val oldSnapshot = f.blob.read("ai_config_snapshot")!!.decodeToString()
            suspend fun crash(tx: String, update: suspend () -> Unit) {
                f.secret.writeEncryptedBackup(tx, setOf("provider-secret"))
                update()
                f.blob.put("ai_config_tx_journal", journal(tx, oldSnapshot, "new-snapshot", emptyList(), emptyList()).toString().toByteArray())
                val recovered = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex).recoverOnStartup()
                assertTrue(recovered is DomainResult.Ok)
                assertEquals("old-key", f.secret.get("provider-secret")!!.unsafeReveal())
                assertEquals("ORPHANED", Json.parseToJsonElement(f.blob.read("ai_config_tx_journal")!!.decodeToString()).jsonObject.getValue("state").jsonPrimitive.content)
                assertTrue(f.secret.listBackupIds().isEmpty())
            }
            crash("overwrite-tx") { f.secret.put("provider-secret", SecretMaterial.of("new-key")) }
            crash("clear-tx") { f.secret.delete("provider-secret") }
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `force detach recovery replays deletion and commits before backup cleanup`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            assertTrue(f.repository.saveProvider(provider(mapOf("Authorization" to "provider-key-header")), SecretUpdate.Set(SecretMaterial.of("provider-key"))) is DomainResult.Ok)
            val pool = AiPoolEntry.of(PoolEntryId("pool"), ProviderId("provider-1"), "model", "Pool", 1, overrideSecretRef = "override")
            assertTrue(f.repository.savePoolEntry(pool, SecretUpdate.Set(SecretMaterial.of("override-key"))) is DomainResult.Ok)
            val oldSnapshot = f.blob.read("ai_config_snapshot")!!.decodeToString()
            val oldRoot = Json.parseToJsonElement(oldSnapshot).jsonObject
            val newSnapshot = JsonObject(oldRoot + ("providers" to JsonArray(emptyList())) + ("poolEntries" to JsonArray(emptyList()))).toString()
            f.secret.writeEncryptedBackup("detach-tx", setOf("provider-secret", "header:provider-1:authorization", "override"))
            f.blob.put("ai_config_snapshot", newSnapshot.toByteArray())
            f.blob.put("ai_config_tx_journal", journal("detach-tx", oldSnapshot, newSnapshot, emptyList(), listOf("provider-secret", "header:provider-1:authorization", "override")).toString().toByteArray())
            val reloaded = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(reloaded.recoverOnStartup() is DomainResult.Ok)
            assertFalse(f.secret.has("provider-secret"))
            assertFalse(f.secret.has("header:provider-1:authorization"))
            assertFalse(f.secret.has("override"))
            assertTrue(reloaded.providers.value.isEmpty())
            assertEquals("COMMITTED", Json.parseToJsonElement(f.blob.read("ai_config_tx_journal")!!.decodeToString()).jsonObject.getValue("state").jsonPrimitive.content)
            assertTrue(f.secret.listBackupIds().isEmpty())
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `orphan backup without a journal is cleaned on startup`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            f.secret.writeEncryptedBackup("orphan-tx", setOf("missing-ref"))
            assertTrue(f.secret.listBackupIds().contains("orphan-tx"))
            assertTrue(PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex).recoverOnStartup() is DomainResult.Ok)
            assertTrue(f.secret.listBackupIds().isEmpty())
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `AI journal rejects speech backup namespace without touching backup or secret`() = runBlocking { withTimeout(10_000) {
        for (status in listOf("PENDING", "COMMITTED")) {
            val f = fixture()
            try {
                f.secret.put("speech_api_key", SecretMaterial.of("current-speech-key"))
                f.secret.writeEncryptedBackup("speech_tx1", setOf("speech_api_key"))
                val entry = JsonObject(journal("speech_tx1", "", "", emptyList(), emptyList()) + ("state" to JsonPrimitive(status)))
                f.blob.put("ai_config_tx_journal", entry.toString().toByteArray())
                val repository = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)

                val result = repository.recoverOnStartup() as DomainResult.Err
                assertEquals("invalid_ai_journal_namespace", (result.error as DomainError.IntegrityFailed).code)
                assertEquals(setOf("speech_tx1"), f.secret.listBackupIds())
                assertEquals("current-speech-key", f.secret.get("speech_api_key")?.unsafeReveal())
                assertTrue(repository.providers.value.isEmpty())
            } finally { f.root.deleteRecursively() }
        }
        Unit
    } }

    @Test
    fun `AI journal rejects malformed transaction IDs before backup access or state publication`() = runBlocking { withTimeout(10_000) {
        val invalidIds = listOf("ai_bad/name", """ai_bad\name""", "ai_bad..name", "ai_bad.name", "ai_" + "a".repeat(126))
        for (txId in invalidIds) {
            for (status in listOf("PENDING", "COMMITTED")) {
                val f = fixture()
                try {
                    f.secret.writeEncryptedBackup("ai_keep", emptySet())
                    f.secret.put("provider-secret", SecretMaterial.of("preserved"))
                    val journal = JsonObject(journal(txId, "", "", emptyList(), emptyList()) + ("state" to JsonPrimitive(status)))
                    f.blob.put("ai_config_tx_journal", journal.toString().toByteArray())
                    val repository = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
                    val initialProviders = repository.providers.value
                    val initialPools = repository.poolEntries.value
                    val initialRouting = repository.routingConfig.value

                    val result = repository.recoverOnStartup() as DomainResult.Err
                    assertEquals("invalid_ai_journal_namespace", (result.error as DomainError.IntegrityFailed).code)
                    assertEquals(setOf("ai_keep"), f.secret.listBackupIds())
                    assertEquals("preserved", f.secret.get("provider-secret")?.unsafeReveal())
                    assertSame(initialProviders, repository.providers.value)
                    assertSame(initialPools, repository.poolEntries.value)
                    assertSame(initialRouting, repository.routingConfig.value)
                } finally { f.root.deleteRecursively() }
            }
        }
        Unit
    } }

    @Test
    fun `AI orphan cleanup preserves speech and third party backup namespaces`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            listOf("ai_orphan", "legacyorphan", "speech_tx1", "other_tx2").forEach { f.secret.writeEncryptedBackup(it, setOf("missing-$it")) }
            assertTrue(PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex).recoverOnStartup() is DomainResult.Ok)
            assertEquals(setOf("speech_tx1", "other_tx2"), f.secret.listBackupIds().toSet())
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `saveProvider moves blocking work away from restricted caller dispatcher`() = runBlocking { withTimeout(10_000) {
        val io = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "platform-io") }.asCoroutineDispatcher()
        val caller = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "restricted-caller") }.asCoroutineDispatcher()
        val f = fixture(io)
        try {
            val result = withContext(caller) { f.repository.saveProvider(provider(), SecretUpdate.Set(SecretMaterial.of("thread-secret"))) }
            assertTrue(result is DomainResult.Ok)
            assertTrue(f.cipher.threads.isNotEmpty())
            assertTrue(f.cipher.threads.none { it == "restricted-caller" })
        } finally { caller.close(); io.close(); f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `container shares repository state flow and bootstrap initializes once`() = runBlocking { withTimeout(10_000) {
        val root = Files.createTempDirectory("container-test").toFile()
        try {
            val f = fixture()
            val container = StminiAppContainer(root, secretStoreOverride = f.secret, blobStoreOverride = f.blob, aiConfigRepositoryOverride = f.repository)
            assertSame(f.repository.providers, container.aiGatewayFacade.providers)
            val calls = AtomicInteger()
            val holder = AppBootstrapHolder {
                calls.incrementAndGet()
                StminiAppContainer(root)
            }
            holder.initializeOnce()
            holder.initializeOnce()
            holder.bootstrapState.first { it is AppBootstrapState.Ready }
            assertEquals(1, calls.get())
            val safe = SafeBootstrapError.from(DomainError.IntegrityFailed("secret_store_corrupted", "api-key=top-secret path=/data/user/0/com.stmini/files/secrets"))
            assertFalse(safe.summary.contains("top-secret"))
            assertFalse(safe.summary.contains("/data/user/0"))
            assertFalse(safe.recoveryHint.contains("top-secret"))
        } finally { root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `SAF coordinator preserves codec errors and applies error priority`() = runBlocking { withTimeout(10_000) {
        val coordinator = SafAssetTransferCoordinator()
        assertEquals("file_too_large", ((coordinator.transfer<Nothing> { throw SafIoException("file_too_large", "secret") } as DomainResult.Err).error).code)
        assertEquals("saf_open_failed", ((coordinator.transfer<Nothing> { throw SafIoException("saf_open_failed", "secret") } as DomainResult.Err).error).code)
        assertEquals("saf_io_failed", ((coordinator.transfer<Nothing> { throw SafIoException("other", "secret") } as DomainResult.Err).error).code)
        val codec = DomainResult.Err(DomainError.Validation("codec_invalid", "codec rejected document"))
        assertSame(codec, coordinator.transfer { codec })
        assertEquals("saf_permission_denied", ((coordinator.transfer<Nothing> { throw SecurityException("secret") } as DomainResult.Err).error).code)
        assertEquals("evil.png", sanitizeSafDisplayName("/../evil.PNG"))
        assertEquals("imported_asset.bin", sanitizeSafDisplayName("..\\.."))
        assertEquals("imported_asset.bin", sanitizeSafDisplayName(""))
        Unit
    } }

    @Test
    fun `sensitive header refs are deleted for partial clear complete clear and provider deletion`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            assertTrue(f.repository.saveProvider(provider(mapOf("Authorization" to "auth", "X-Custom-Secret" to "custom")), SecretUpdate.Set(SecretMaterial.of("key"))) is DomainResult.Ok)
            assertTrue(f.secret.has("header:provider-1:authorization"))
            assertTrue(f.secret.has("header:provider-1:x-custom-secret"))

            val partial = provider(mapOf("Authorization" to "auth"))
            assertTrue(f.repository.saveProvider(partial, SecretUpdate.Keep) is DomainResult.Ok)
            assertFalse(f.secret.has("header:provider-1:x-custom-secret"))
            assertTrue(f.secret.has("header:provider-1:authorization"))
            val afterPartial = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(afterPartial.recoverOnStartup() is DomainResult.Ok)
            assertEquals(mapOf("Authorization" to "auth"), afterPartial.providers.value.single().defaultHeaders)

            assertTrue(f.repository.saveProvider(provider(), SecretUpdate.Keep) is DomainResult.Ok)
            assertFalse(f.secret.has("header:provider-1:authorization"))
            val afterClear = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(afterClear.recoverOnStartup() is DomainResult.Ok)
            assertTrue(afterClear.providers.value.single().defaultHeaders.isEmpty())

            assertTrue(f.repository.saveProvider(provider(mapOf("Cookie" to "cookie-value")), SecretUpdate.Keep) is DomainResult.Ok)
            assertTrue(f.repository.deleteProvider(ProviderId("provider-1"), forceDetach = false) is DomainResult.Ok)
            assertFalse(f.secret.has("header:provider-1:cookie"))
            val afterDelete = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(afterDelete.recoverOnStartup() is DomainResult.Ok)
            assertTrue(afterDelete.providers.value.isEmpty())
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `persisted routing values outside update ranges fail closed without publishing state`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            assertTrue(f.repository.saveProvider(provider(), SecretUpdate.Set(SecretMaterial.of("key"))) is DomainResult.Ok)
            val original = Json.parseToJsonElement(f.blob.read("ai_config_snapshot")!!.decodeToString()).jsonObject
            val invalids = listOf(
                buildJsonObject { put("stickySessionEnabled", JsonPrimitive(true)); put("cooldownSeconds", JsonPrimitive(-1)); put("maxFailoverAttempts", JsonPrimitive(3)); put("connectTimeoutMs", JsonPrimitive(1)); put("readTimeoutMs", JsonPrimitive(1)) },
                buildJsonObject { put("stickySessionEnabled", JsonPrimitive(true)); put("cooldownSeconds", JsonPrimitive(0)); put("maxFailoverAttempts", JsonPrimitive(-1)); put("connectTimeoutMs", JsonPrimitive(1)); put("readTimeoutMs", JsonPrimitive(1)) },
                buildJsonObject { put("stickySessionEnabled", JsonPrimitive(true)); put("cooldownSeconds", JsonPrimitive(0)); put("maxFailoverAttempts", JsonPrimitive(0)); put("connectTimeoutMs", JsonPrimitive(0)); put("readTimeoutMs", JsonPrimitive(1)) },
                buildJsonObject { put("stickySessionEnabled", JsonPrimitive(true)); put("cooldownSeconds", JsonPrimitive(0)); put("maxFailoverAttempts", JsonPrimitive(0)); put("connectTimeoutMs", JsonPrimitive(1)); put("readTimeoutMs", JsonPrimitive(0)) },
            )
            invalids.forEach { routing ->
                f.blob.put("ai_config_snapshot", JsonObject(original + ("routing" to routing)).toString().toByteArray())
                val reloaded = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
                val result = reloaded.recoverOnStartup()
                assertTrue(result is DomainResult.Err)
                assertEquals("invalid_routing_config", (result as DomainResult.Err).error.code)
                assertTrue(result.error is DomainError.IntegrityFailed)
                assertTrue(reloaded.providers.value.isEmpty())
                assertTrue(reloaded.poolEntries.value.isEmpty())
            }
        } finally { f.root.deleteRecursively() }
        Unit
    } }

    @Test
    fun `cancellation propagates from recovery instead of becoming integrity failure`() = runBlocking {
        val f = fixture()
        try {
            val result = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Job()) {
                    kotlinx.coroutines.currentCoroutineContext().cancel()
                    f.repository.recoverOnStartup()
                }
            }
            assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        } finally { f.root.deleteRecursively() }
    }

    private fun journal(tx: String, old: String, next: String, added: List<String>, deletes: List<String>) = buildJsonObject {
        put("txId", JsonPrimitive(tx))
        put("state", JsonPrimitive("PENDING"))
        put("old", JsonPrimitive(old))
        put("new", JsonPrimitive(next))
        put("addedRefs", JsonArray(added.map(::JsonPrimitive)))
        put("deleteRefs", JsonArray(deletes.map(::JsonPrimitive)))
    }

    @Test
    fun `pool capabilities round trip and legacy snapshots default to automatic`() = runBlocking { withTimeout(10_000) {
        val f = fixture()
        try {
            assertTrue(f.repository.saveProvider(provider(), SecretUpdate.Set(SecretMaterial.of("key"))) is DomainResult.Ok)
            val entry = AiPoolEntry.of(PoolEntryId("cap-pool"), ProviderId("provider-1"), "gpt-4o", "GPT", 1, capabilities = com.stmini.core.model.ModelCapabilities(true, false))
            assertTrue(f.repository.savePoolEntry(entry, SecretUpdate.Keep) is DomainResult.Ok)
            val raw = Json.parseToJsonElement(f.blob.read("ai_config_snapshot")!!.decodeToString()).jsonObject
            val pools = raw.getValue("poolEntries").jsonArray.map { element ->
                val obj = element.jsonObject
                if (obj["id"]?.jsonPrimitive?.content == "cap-pool") JsonObject(obj - "capabilities") else element
            }
            f.blob.put("ai_config_snapshot", JsonObject(raw + ("poolEntries" to JsonArray(pools))).toString().toByteArray())
            val restored = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(restored.recoverOnStartup() is DomainResult.Ok)
            assertEquals(com.stmini.core.model.ModelCapabilities(), restored.poolEntries.value.single().capabilities)
            assertTrue(restored.savePoolEntry(entry, SecretUpdate.Keep) is DomainResult.Ok)
            val again = PersistentAiConfigRepository(f.secret, f.secret, f.blob, f.secret.secretTransactionMutex)
            assertTrue(again.recoverOnStartup() is DomainResult.Ok)
            assertEquals(com.stmini.core.model.ModelCapabilities(true, false), again.poolEntries.value.single().capabilities)
        } finally { f.root.deleteRecursively() }
        Unit
    } }
}
