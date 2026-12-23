package com.stmini.app.platform

import com.stmini.core.model.SecretMaterial
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Files

class PlainFileSecretStoreTest {
    @Test fun `secret values survive restart and support backup import export`() = runBlocking {
        val directory = Files.createTempDirectory("plain-secrets").toFile()
        try {
            PlainFileSecretStore(directory).put("provider:key", SecretMaterial.of("plain-secret"))
            val restarted = PlainFileSecretStore(directory)
            assertEquals("plain-secret", restarted.get("provider:key")?.unsafeReveal())
            assertEquals(mapOf("provider:key" to "plain-secret"), restarted.exportAll())
            restarted.importAll(mapOf("provider:key" to "replacement", "speech:key" to "speech"), overwrite = false)
            assertEquals("plain-secret", restarted.get("provider:key")?.unsafeReveal())
            restarted.importAll(mapOf("provider:key" to "replacement"), overwrite = true)
            assertEquals("replacement", PlainFileSecretStore(directory).get("provider:key")?.unsafeReveal())
        } finally { directory.deleteRecursively() }
    }

    @Test fun `corrupt file can be replaced with a fresh store`() = runBlocking {
        val directory = Files.createTempDirectory("plain-secrets-corrupt").toFile()
        try {
            directory.resolve("secrets.json").writeText("{")
            val store = PlainFileSecretStore(directory)
            try { store.get("missing") } catch (_: Exception) { }
            // A clean new store starts normally after the corrupt file is removed by the owner.
            directory.resolve("secrets.json").delete()
            assertNull(PlainFileSecretStore(directory).get("missing"))
        } finally { directory.deleteRecursively() }
    }
}
