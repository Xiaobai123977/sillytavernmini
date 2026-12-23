package com.stmini.app.platform

import com.stmini.core.model.SecretMaterial
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AndroidKeystoreSecretStoreTest {
    private class TestCipher : SecretCipher {
        private val keys=mutableMapOf<Int,ByteArray>()
        var failDelete = false
        var cancelDelete = false
        var failCreateVersion: Int? = null
        var failEncryptVersion: Int? = null
        var failDecryptVersion: Int? = null
        var failDeleteOnce = false
        val threads = mutableListOf<String>()
        fun hasKey(version: Int) = keys.containsKey(version)
        override fun createKey(aliasVersion:Int) { if (failCreateVersion == aliasVersion) error("create failed") else keys.putIfAbsent(aliasVersion,ByteArray(32) { (it+aliasVersion).toByte() }) }
        override fun deleteKey(aliasVersion:Int) {
            if (cancelDelete) throw kotlinx.coroutines.CancellationException("cancel delete")
            if (failDeleteOnce) { failDeleteOnce = false; error("delete failed once") }
            if (failDelete) error("delete failed") else keys.remove(aliasVersion)
        }
        override fun encrypt(aliasVersion:Int,iv:ByteArray,aad:ByteArray,plaintext:ByteArray):ByteArray {
            threads += Thread.currentThread().name
            if (failEncryptVersion == aliasVersion) error("encrypt failed")
            return crypt(Cipher.ENCRYPT_MODE,aliasVersion,iv,aad,plaintext)
        }
        override fun decrypt(aliasVersion:Int,iv:ByteArray,aad:ByteArray,ciphertext:ByteArray):ByteArray {
            threads += Thread.currentThread().name
            if (failDecryptVersion == aliasVersion) error("decrypt failed")
            return crypt(Cipher.DECRYPT_MODE,aliasVersion,iv,aad,ciphertext)
        }
        private fun crypt(mode:Int,v:Int,iv:ByteArray,aad:ByteArray,input:ByteArray):ByteArray {
            val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(mode,SecretKeySpec(keys[v] ?: error("missing key"),"AES"),GCMParameterSpec(128,iv)); c.updateAAD(aad); return c.doFinal(input)
        }
    }
    @Test fun `initialize and SAF display-name lookup preserve dispatcher and cancellation boundaries`() = runBlocking { withTimeout(10_000) {
        val dir=Files.createTempDirectory("secret-dispatch").toFile(); val cipher=TestCipher()
        val io=java.util.concurrent.Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "secret-test-io") }.asCoroutineDispatcher()
        val caller=java.util.concurrent.Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "restricted-caller") }.asCoroutineDispatcher()
        try {
            val store=AndroidKeystoreSecretStore(dir,cipher,ioDispatcher=io)
            kotlinx.coroutines.withContext(caller) { store.initialize() }
            assertTrue(cipher.hasKey(1))
            assertTrue(cipher.threads.isNotEmpty())
            assertTrue(cipher.threads.none { it == "restricted-caller" })
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                querySafDisplayName { throw kotlinx.coroutines.CancellationException("query cancelled") }
            }
            cipher.failDelete = true
            store.rotateKey()
            cipher.failDelete = false
            cipher.cancelDelete = true
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                runBlocking { withTimeout(10_000) { store.cleanupOldAliases() } }
            }
        } finally { caller.close(); io.close(); dir.deleteRecursively() }
    } }

    @Test fun `rotation failures preserve old envelope and rollback new key`() = runBlocking { withTimeout(10_000) {
        listOf<(java.nio.file.Path, java.nio.file.Path) -> Unit>(
            { _, _ -> error("move failed") },
        ).forEach { move ->
            val dir=Files.createTempDirectory("secret-rotation-failure").toFile(); val cipher=TestCipher()
            try {
                val store=AndroidKeystoreSecretStore(dir,cipher,moveRotationFile=move)
                store.initialize(); store.put("ref",SecretMaterial.of("old-value"))
                val original=dir.resolve("keystore_secrets.enc").readBytes()
                assertThrows(IllegalStateException::class.java) { runBlocking { store.rotateKey() } }
                assertArrayEquals(original,dir.resolve("keystore_secrets.enc").readBytes())
                assertTrue(cipher.hasKey(1)); assertFalse(cipher.hasKey(2))
                assertEquals("old-value",store.get("ref")?.unsafeReveal())
            } finally { dir.deleteRecursively() }
        }
        for (stage in listOf("write", "verify")) {
            val dir=Files.createTempDirectory("secret-rotation-failure").toFile(); val cipher=TestCipher()
            try {
                val store=AndroidKeystoreSecretStore(dir,cipher)
                store.initialize(); store.put("ref",SecretMaterial.of("old-value"))
                val original=dir.resolve("keystore_secrets.enc").readBytes()
                if (stage == "write") cipher.failEncryptVersion=2 else cipher.failDecryptVersion=2
                assertThrows(Exception::class.java) { runBlocking { store.rotateKey() } }
                assertArrayEquals(original,dir.resolve("keystore_secrets.enc").readBytes())
                assertTrue(cipher.hasKey(1)); assertFalse(cipher.hasKey(2))
                assertEquals("old-value",store.get("ref")?.unsafeReveal())
            } finally { dir.deleteRecursively() }
        }
    } }

    @Test fun `failed orphan alias rollback is retried during startup cleanup`() = runBlocking { withTimeout(10_000) {
        val dir=Files.createTempDirectory("secret-pending-alias").toFile(); val cipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(dir,cipher)
            store.initialize(); store.put("ref",SecretMaterial.of("old-value"))
            cipher.failDeleteOnce=true
            val failingMove: (java.nio.file.Path, java.nio.file.Path) -> Unit = { _, _ -> error("move failed") }
            val failingStore=AndroidKeystoreSecretStore(dir,cipher,moveRotationFile=failingMove)
            assertThrows(IllegalStateException::class.java) { runBlocking { failingStore.rotateKey() } }
            assertTrue(cipher.hasKey(2)); assertTrue(dir.resolve("keystore_pending_alias.txt").isFile)
            val restarted=AndroidKeystoreSecretStore(dir,cipher)
            restarted.initialize(); restarted.cleanupOldAliases()
            assertFalse(cipher.hasKey(2)); assertFalse(dir.resolve("keystore_pending_alias.txt").exists())
            assertEquals("old-value",restarted.get("ref")?.unsafeReveal())
        } finally { dir.deleteRecursively() }
    } }

    @Test fun `backup operations reject unsafe transaction IDs without touching backup files`() = runBlocking {
        val root = Files.createTempDirectory("secret-backup-path").toFile()
        val directory = root.resolve("backups").apply { mkdirs() }
        val outside = root.resolve("escape.enc").apply { writeText("outside-sentinel") }
        val cipher = TestCipher()
        try {
            val store = AndroidKeystoreSecretStore(directory, cipher)
            store.initialize()
            store.writeEncryptedBackup("safe-id", emptySet())
            val safeBackup = directory.resolve("tx_backup_safe-id.enc").readBytes()
            val unsafeIds = listOf(
                "../escape", "ai_../foo", "speech_a/b", """speech_a\b""", "with.dot", ".", "..", "a".repeat(129),
            )
            unsafeIds.forEach { txId ->
                assertThrows(SecurityException::class.java) { runBlocking { store.writeEncryptedBackup(txId, emptySet()) } }
                assertThrows(SecurityException::class.java) { runBlocking { store.restoreEncryptedBackup(txId) } }
                assertThrows(SecurityException::class.java) { runBlocking { store.deleteEncryptedBackup(txId) } }
                assertArrayEquals(safeBackup, directory.resolve("tx_backup_safe-id.enc").readBytes())
                assertEquals("outside-sentinel", outside.readText())
            }
            assertEquals(setOf("safe-id"), store.listBackupIds())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `envelope has fresh iv and restores across instances`() = runBlocking { withTimeout(10_000) {
        val dir=Files.createTempDirectory("secret-test").toFile(); val cipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(dir,cipher); store.initialize(); store.put("provider:one",SecretMaterial.of("safe-secret"))
            val first=dir.resolve("keystore_secrets.enc").readBytes(); store.put("other",SecretMaterial.of("other-value")); val second=dir.resolve("keystore_secrets.enc").readBytes()
            assertArrayEquals("STMS".toByteArray(),first.copyOfRange(0,4)); assertNotEquals(first.copyOfRange(9,21).toList(),second.copyOfRange(9,21).toList())
            val reloaded=AndroidKeystoreSecretStore(dir,cipher); reloaded.initialize(); assertEquals("safe-secret",reloaded.get("provider:one")?.unsafeReveal())
        } finally { dir.deleteRecursively() }
    } }
    @Test fun `corruption fails closed and backups block rotation`() = runBlocking { withTimeout(10_000) {
        val dir=Files.createTempDirectory("secret-test").toFile(); val cipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(dir,cipher); store.initialize(); store.put("ref",SecretMaterial.of("old"))
            store.writeEncryptedBackup("tx1",setOf("ref")); assertThrows(IllegalStateException::class.java) { runBlocking { withTimeout(10_000) { store.rotateKey() } } }
            store.deleteEncryptedBackup("tx1"); val bytes=dir.resolve("keystore_secrets.enc").readBytes(); bytes[0]=0; dir.resolve("keystore_secrets.enc").writeBytes(bytes)
            assertThrows(SecretStoreIntegrityException::class.java) { runBlocking { withTimeout(10_000) { AndroidKeystoreSecretStore(dir,cipher).initialize() } } }
        } finally { dir.deleteRecursively() }
        Unit
    } }

    @Test fun `rotation reencrypts with new version and retries failed old alias cleanup`() = runBlocking { withTimeout(10_000) {
        val dir=Files.createTempDirectory("secret-rotation").toFile(); val cipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(dir,cipher); store.initialize(); store.put("ref",SecretMaterial.of("old-value"))
            val before=dir.resolve("keystore_secrets.enc").readBytes()
            cipher.failDelete = true
            store.rotateKey()
            val after=dir.resolve("keystore_secrets.enc").readBytes()
            assertNotEquals(before.toList(), after.toList())
            assertEquals(2, java.nio.ByteBuffer.wrap(after, 6, 2).short.toInt())
            assertEquals("old-value", store.get("ref")?.unsafeReveal())
            assertTrue(cipher.hasKey(1))
            val reloaded=AndroidKeystoreSecretStore(dir,cipher); reloaded.initialize()
            assertEquals("old-value",reloaded.get("ref")?.unsafeReveal())
            cipher.failDelete = false
            reloaded.cleanupOldAliases()
            assertFalse(cipher.hasKey(1))
            assertTrue(cipher.hasKey(2))
        } finally { dir.deleteRecursively() }
    } }

    @Test fun `missing secret file is allowed only for a fresh installation`() = runBlocking { withTimeout(10_000) {
        val fresh=Files.createTempDirectory("secret-fresh").toFile(); val cipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(fresh,cipher)
            store.initialize()
            assertTrue(fresh.resolve("keystore_secrets.enc").isFile)
            fresh.resolve("keystore_secrets.enc").delete()
            val missing=assertThrows(SecretStoreIntegrityException::class.java) { runBlocking { AndroidKeystoreSecretStore(fresh,cipher).initialize() } }
            assertEquals("secret_store_missing", missing.domainError.code)
        } finally { fresh.deleteRecursively() }

        val persisted=Files.createTempDirectory("secret-persisted").toFile(); val persistedCipher=TestCipher()
        try {
            val store=AndroidKeystoreSecretStore(persisted,persistedCipher)
            store.initialize()
            store.put("ordinary-provider", SecretMaterial.of("api-key"))
            val snapshot=persisted.resolve("keystore_secrets.enc").readBytes()
            persisted.resolve("keystore_secrets.enc").delete()
            assertThrows(SecretStoreIntegrityException::class.java) {
                runBlocking { AndroidKeystoreSecretStore(persisted,persistedCipher).initialize(hasPersistedData = true) }
            }
            assertFalse(persisted.resolve("keystore_secrets.enc").exists())
            assertTrue(snapshot.isNotEmpty())
        } finally { persisted.deleteRecursively() }
    } }
}
