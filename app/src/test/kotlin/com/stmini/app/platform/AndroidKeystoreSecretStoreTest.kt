package com.stmini.app.platform

import com.stmini.core.model.SecretMaterial
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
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
        fun hasKey(version: Int) = keys.containsKey(version)
        override fun createKey(aliasVersion:Int) { keys.putIfAbsent(aliasVersion,ByteArray(32) { (it+aliasVersion).toByte() }) }
        override fun deleteKey(aliasVersion:Int) { if (failDelete) error("delete failed") else keys.remove(aliasVersion) }
        override fun encrypt(aliasVersion:Int,iv:ByteArray,aad:ByteArray,plaintext:ByteArray):ByteArray = crypt(Cipher.ENCRYPT_MODE,aliasVersion,iv,aad,plaintext)
        override fun decrypt(aliasVersion:Int,iv:ByteArray,aad:ByteArray,ciphertext:ByteArray):ByteArray = crypt(Cipher.DECRYPT_MODE,aliasVersion,iv,aad,ciphertext)
        private fun crypt(mode:Int,v:Int,iv:ByteArray,aad:ByteArray,input:ByteArray):ByteArray {
            val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(mode,SecretKeySpec(keys[v] ?: error("missing key"),"AES"),GCMParameterSpec(128,iv)); c.updateAAD(aad); return c.doFinal(input)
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
