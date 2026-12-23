package com.stmini.core.engine.stscript

import com.stmini.core.model.DomainResult
import com.stmini.core.model.ScriptExecutionResult
import com.stmini.core.model.SlashPermissionTier
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class StscriptPermissionScannerTest {
    private val scanner = StscriptPermissionScanner()

    @Test fun `classifies read write and top level forbidden commands`() {
        assertTier("/echo hello | /upper", SlashPermissionTier.READ)
        assertTier("/getvar hp | /add 1 2", SlashPermissionTier.READ)
        assertTier("/setvar hp 42", SlashPermissionTier.WRITE_CHAT)
        assertTier("/deletechat", SlashPermissionTier.FORBIDDEN)
        assertTier("/unknownCommand x", SlashPermissionTier.FORBIDDEN)
    }

    @Test fun `all nested executable closures and defaults are scanned before execution`() = runBlocking {
        val scripts = listOf(
            "/if true {: /deletechat :}",
            "/times 1 {: /delchar :}",
            "/if true {: /times 2 {: /echo safe | /createchar name=x :} :}",
            "/echo fallback {: /run /deletechat :}",
            "/if true {: /echo value={: /notARealCommand x :} :}",
        )
        scripts.forEach { script ->
            val sideEffects = AtomicInteger()
            val bridge = StscriptSlashBridge(StscriptExecutor(hostBridge = StscriptHostBridge { _, _ ->
                sideEffects.incrementAndGet()
                DomainResult.Ok(ScriptExecutionResult("ran", null))
            }))
            assertEquals(SlashPermissionTier.FORBIDDEN, (bridge.classify(script) as DomainResult.Ok).value.tier, script)
            val result = bridge.execute(script, null, null, null, null, 0L)
            assertTrue(result is DomainResult.Err, script)
            assertEquals(0, sideEffects.get(), script)
        }
    }

    @Test fun `classified write capability wins over read closures`() {
        val result = scanner.classify("/if true {: /echo hp | /setvar hp 42 :}") as DomainResult.Ok
        assertEquals("stscript.write_chat", result.value.requiredCapability)
        assertFalse(result.value.tier == SlashPermissionTier.FORBIDDEN)
    }

    private fun assertTier(script: String, expected: SlashPermissionTier) {
        val result = scanner.classify(script)
        assertTrue(result is DomainResult.Ok, "$script => $result")
        assertEquals(expected, (result as DomainResult.Ok).value.tier, script)
    }
}
