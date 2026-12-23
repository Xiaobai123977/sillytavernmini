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

    @Test fun saf_sink_enforces_limit_before_provider_write() = runBlocking { withTimeout(10_000) {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val resolver=context.contentResolver
        val uri=Uri.parse("content://com.stmini.test/nonexistent")
        val sink=SafByteSink(context,resolver,uri,4)
        try { sink.write(ByteArray(5)); throw AssertionError("Expected bounded write failure") }
        catch (failure: SafIoException) { assertEquals("file_too_large",failure.code) }
    } }
}
