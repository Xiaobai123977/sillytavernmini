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
        val hasScript = Regex("<\\s*script\\b", RegexOption.IGNORE_CASE).containsMatchIn(content)
        val urls = Regex("https://[^\\s\\\"'<>)]{1,}", RegexOption.IGNORE_CASE)
            .findAll(content).map { it.value.trimEnd('.', ',') }.toList()
        val deniedHosts = urls.filterNot { url ->
            val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
            security.allowExternalHttps && host != null && security.allowedExternalHttpsHosts.isNotEmpty() && host in security.allowedExternalHttpsHosts
        }
        val externalAllowed = urls.isEmpty() || deniedHosts.isEmpty()
        if (hasScript && "html_script" in capabilities.capabilities && externalAllowed) {
            val reasons = buildList {
                add("HTML contains script content")
                add("Capability manifest grants html_script")
                add(if (urls.isEmpty()) "No external HTTPS links" else "External HTTPS links pass BridgeSecurityPolicy")
            }
            return Decision(RenderMode.SANDBOXED_INTERACTIVE_IFRAME, reasons, urls.isNotEmpty())
        }
        val reasons = buildList {
            add("HTML content detected")
            if (hasScript && "html_script" !in capabilities.capabilities) add("html_script capability is absent")
            if (hasScript && !externalAllowed) add("External HTTPS links are blocked by BridgeSecurityPolicy: ${deniedHosts.joinToString()}")
            if (!hasScript) add("No script element detected")
        }
        return Decision(RenderMode.STATIC_HTML, reasons, externalAllowed)
    }
}
