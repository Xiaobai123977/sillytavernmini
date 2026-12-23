package com.stmini.app.platform

import android.content.Context
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.stmini.core.model.DomainResult
import com.stmini.core.model.SecretMaterial
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPlatformPersistenceTest {
    @Test fun keystore_round_trip_survives_store_recreation() = runBlocking { withTimeout(10_000) {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.filesDir, "platform-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val first = AndroidKeystoreSecretStore(File(directory, "secrets"))
            first.initialize()
            first.put("instrumentation:test", SecretMaterial.of("android-keystore-secret"))
            val reloaded = AndroidKeystoreSecretStore(File(directory, "secrets"))
            reloaded.initialize()
            assertEquals("android-keystore-secret", reloaded.get("instrumentation:test")?.unsafeReveal())
        } finally { directory.deleteRecursively() }
    } }

    @Test fun real_android_keystore_rotation_and_corruption_fail_closed() = runBlocking { withTimeout(10_000) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.filesDir, "rotation-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = AndroidKeystoreSecretStore(File(directory, "secrets"))
            store.initialize()
            store.put("instrumentation:rotation", SecretMaterial.of("rotation-secret"))
            store.rotateKey()
            val rotated = File(directory, "secrets/keystore_secrets.enc").readBytes()
            assertEquals(2, java.nio.ByteBuffer.wrap(rotated, 6, 2).short.toInt())
            val reloaded = AndroidKeystoreSecretStore(File(directory, "secrets"))
            reloaded.initialize()
            assertEquals("rotation-secret", reloaded.get("instrumentation:rotation")?.unsafeReveal())

            rotated[rotated.lastIndex] = rotated.last().toInt().xor(1).toByte()
            File(directory, "secrets/keystore_secrets.enc").writeBytes(rotated)
            try {
                AndroidKeystoreSecretStore(File(directory, "secrets")).initialize()
                throw AssertionError("Expected corrupted secret envelope to fail closed")
            } catch (failure: SecretStoreIntegrityException) {
                assertEquals("secret_store_corrupted", failure.domainError.code)
            }
        } finally { directory.deleteRecursively() }
    } }

    @Test fun real_content_uri_round_trip_asset_length_unknown_length_and_partial_failure() = runBlocking { withTimeout(20_000) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val resolver = context.contentResolver
        val root = File(instrumentation.context.cacheDir, "test-saf-provider")
        root.mkdirs()
        val normalUri = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/normal.PNG")
        val unknownUri = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/unknown/unknown")
        try {
            val source = SafByteSource(resolver, normalUri, maxBytes = 32)
            val (bytes, name) = source.readNamed()
            assertEquals("real content", bytes.toString(Charsets.UTF_8))
            assertEquals("normal.png", name)

            val outputUri = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/output.bin")
            SafByteSink(context, resolver, outputUri, maxBytes = 32).write(bytes)
            delay(100)
            assertEquals("real content", SafByteSource(resolver, outputUri, maxBytes = 32).readAll().toString(Charsets.UTF_8))

            try {
                SafByteSource(resolver, normalUri, maxBytes = 8).readAll()
                throw AssertionError("Expected AssetFileDescriptor length limit")
            } catch (failure: SafIoException) { assertEquals("file_too_large", failure.code) }

            try {
                SafByteSource(resolver, unknownUri, maxBytes = 32).readAll()
                throw AssertionError("Expected unknown-length streaming limit")
            } catch (failure: SafIoException) { assertEquals("file_too_large", failure.code) }

            try {
                SafByteSink(context, resolver, Uri.parse("content://${TestSafContentProvider.AUTHORITY}/partial/out"))
                    .write(ByteArray(128 * 1024) { 1 })
                throw AssertionError("Expected partial provider write failure")
            } catch (failure: SafIoException) { assertEquals("saf_io_failed", failure.code) }
        } finally {
            root.deleteRecursively()
        }
    } }

    @Test fun real_content_uri_worldbook_transfer_uses_container_business_coordinator() = runBlocking { withTimeout(20_000) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val directory = File(context.filesDir, "coordinator-saf-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val container = com.stmini.app.di.StminiAppContainer(directory, platformContext = context)
            val created = container.resourceFacade.createWorldbook("Coordinator SAF round trip")
            assertTrue(created is DomainResult.Ok)
            val sourceUri = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/output/worldbook-source.json")
            val destinationUri = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/output/worldbook-copy.json")
            assertTrue(container.safAssetTransferCoordinator.exportWorldbook((created as DomainResult.Ok).value.summary.id, sourceUri) is DomainResult.Ok)
            val imported = container.safAssetTransferCoordinator.importWorldbook(sourceUri, "Coordinator SAF imported")
            assertTrue(imported is DomainResult.Ok)
            assertTrue(container.safAssetTransferCoordinator.exportWorldbook((imported as DomainResult.Ok).value.summary.id, destinationUri) is DomainResult.Ok)
            val source = SafByteSource(context.contentResolver, sourceUri).readAll().toString(Charsets.UTF_8)
            val destination = SafByteSource(context.contentResolver, destinationUri).readAll().toString(Charsets.UTF_8)
            assertEquals(source, destination)
        } finally { directory.deleteRecursively() }
    } }

    @Test fun real_content_uri_permission_loss_maps_to_auth_error() = runBlocking { withTimeout(10_000) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val denied = Uri.parse("content://${TestSafContentProvider.AUTHORITY}/denied/file.bin")
        val coordinator = SafAssetTransferCoordinator(context = context)
        val result = coordinator.transfer {
            SafByteSource(context.contentResolver, denied).readAll()
            DomainResult.Ok(Unit)
        }
        assertTrue(result is DomainResult.Err)
        assertEquals("saf_permission_denied", (result as DomainResult.Err).error.code)
    } }
}
