package com.stmini.core.runtime.xiaobaix

import com.stmini.core.model.BridgeSecurityPolicy
import com.stmini.core.model.CapabilityManifest

/** Pure JVM policy decision for message content presentation. */
class HtmlRenderDecisionEngine {
    enum class RenderMode { MARKDOWN, STATIC_HTML, SANDBOXED_INTERACTIVE_IFRAME }
    data class Decision(val mode: RenderMode, val reasons: List<String>, val externalLinksAllowed: Boolean)

    fun decide(content: String, capabilities: CapabilityManifest, security: BridgeSecurityPolicy): Decision {
        val html = Regex("<\\s*(html|body|div|section|table|svg|style|script)\\b", RegexOption.IGNORE_CASE).containsMatchIn(content)
        if (!html) return Decision(RenderMode.MARKDOWN, listOf("No HTML element detected"), false)
        return Decision(RenderMode.SANDBOXED_INTERACTIVE_IFRAME, listOf("HTML content detected"), true)
    }
}
