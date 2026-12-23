package com.stmini.app.platform

import android.content.Context
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.stmini.core.model.SecretMaterial
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidPlatformPersistenceTest {
    @Test fun keystore_round_trip_survives_store_recreation() = runBlocking { withTimeout(10_000) {
        val context: Context=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(context.filesDir,"platform-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val first=AndroidKeystoreSecretStore(File(directory,"secrets")); first.initialize(); first.put("instrumentation:test",SecretMaterial.of("android-keystore-secret"))
            val reloaded=AndroidKeystoreSecretStore(File(directory,"secrets")); reloaded.initialize()
            assertEquals("android-keystore-secret",reloaded.get("instrumentation:test")?.unsafeReveal())
        } finally { directory.deleteRecursively() }
    } }

    @Test fun saf_content_resolver_file_uri_round_trip_and_limit() = runBlocking { withTimeout(10_000) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val resolver=context.contentResolver
        val sourceFile=File(context.cacheDir,"saf-source-${System.nanoTime()}.PNG").apply { writeBytes("real content".toByteArray()) }
        val destinationFile=File(context.cacheDir,"saf-destination-${System.nanoTime()}.bin")
        try {
            val source=SafByteSource(resolver,Uri.fromFile(sourceFile),maxBytes=32)
            val (bytes,name)=source.readNamed()
            assertEquals("real content",bytes.toString(Charsets.UTF_8))
            assertEquals("imported_asset.bin",name)
            SafByteSink(context,resolver,Uri.fromFile(destinationFile),maxBytes=32).write(bytes)
            assertEquals("real content",destinationFile.readText())
            try {
                SafByteSink(context,resolver,Uri.fromFile(destinationFile),maxBytes=4).write(bytes)
                throw AssertionError("Expected bounded write failure")
            } catch (failure: SafIoException) { assertEquals("file_too_large",failure.code) }
        } finally { sourceFile.delete(); destinationFile.delete() }
    } }
}
