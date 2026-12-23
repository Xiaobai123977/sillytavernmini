package com.stmini.core.engine.stscript

import com.stmini.core.model.DomainResult
import com.stmini.core.model.SlashPermissionTier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StscriptPermissionScannerTest {
    private val scanner = StscriptPermissionScanner()

    @Test fun `classifies known chat writes while allowing ordinary and extension commands`() {
        assertTier("/echo hello | /upper", SlashPermissionTier.READ)
        assertTier("/setvar hp 42", SlashPermissionTier.WRITE_CHAT)
        assertTier("/deletechat", SlashPermissionTier.READ)
        assertTier("/unknownCommand x", SlashPermissionTier.READ)
    }

    @Test fun `nested commands are parsed without a preflight rejection gate`() {
        val result = scanner.classify("/if true {: /echo safe | /createchar name=x :}")
        assertTrue(result is DomainResult.Ok, result.toString())
        assertEquals(SlashPermissionTier.READ, (result as DomainResult.Ok).value.tier)
    }

    @Test fun `write capability is retained as descriptive metadata`() {
        val result = scanner.classify("/if true {: /echo hp | /setvar hp 42 :}") as DomainResult.Ok
        assertEquals("stscript.write_chat", result.value.requiredCapability)
    }

    private fun assertTier(script: String, expected: SlashPermissionTier) {
        val result = scanner.classify(script)
        assertTrue(result is DomainResult.Ok, "$script => $result")
        assertEquals(expected, (result as DomainResult.Ok).value.tier, script)
    }
}
