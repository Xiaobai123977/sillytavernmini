package com.stmini.core.engine.macro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Batch5AvatarMacroTest {
    @Test
    fun `avatar macros fall back to local virtual routes when context omits paths`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Ada", user = "You")
        assertEquals(
            "/avatar/char|/avatar/user|/avatar/char|/avatar/user",
            engine.evaluate("{{char_avatar}}|{{user_avatar}}|{{charAvatar}}|{{userAvatar}}", ctx).text,
        )
    }

    @Test
    fun `explicit avatar paths take precedence over fallback routes`() {
        val engine = MacroEngine()
        val ctx = MacroContext(char = "Ada", user = "You", charAvatar = "/avatars/ada.png", userAvatar = "/User Avatars/me.png")
        assertEquals(
            "/avatars/ada.png|/User Avatars/me.png|/avatars/ada.png|/User Avatars/me.png",
            engine.evaluate("{{char_avatar}}|{{user_avatar}}|{{charAvatar}}|{{userAvatar}}", ctx).text,
        )
        val partial = MacroContext(char = "Ada", user = "You", charAvatar = "/avatars/ada.png")
        assertEquals(
            "/avatars/ada.png|/avatar/user",
            engine.evaluate("{{char_avatar}}|{{user_avatar}}", partial).text,
        )
    }
}
