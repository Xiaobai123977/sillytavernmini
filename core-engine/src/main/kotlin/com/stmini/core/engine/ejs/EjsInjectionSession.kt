package com.stmini.core.engine.ejs

/**
 * Single prompt entry registered via `injectPrompt(key, prompt, order, sticky, uid)`.
 */
data class EjsInjectedPrompt(
    val order: Int = 100,
    val prompt: String,
    val sticky: Int = 0,
    val uid: String,
)

/**
 * Post-processing search/replace rule passed to `getPromptsInjected(key, postprocess, outlet)`.
 */
data class EjsPostProcess(
    val search: EjsValue,
    val replace: String,
)

/**
 * Stateful session managing `injectPrompt` / `getPromptsInjected` / `applyOutletPromptsInjected`,
 * mirroring ST-Prompt-Template's `PromptInjectionSession`.
 */
class EjsInjectionSession(
    initialSnapshot: Map<String, List<EjsInjectedPrompt>>? = null,
) {
    private val promptInjected = LinkedHashMap<String, LinkedHashMap<String, EjsInjectedPrompt>>()
    private var forceOutlet: Boolean = false
    private val postprocessOutlets = LinkedHashMap<String, Pair<String, List<EjsPostProcess>>>()
    private var ppCounter: Int = 0

    init {
        if (initialSnapshot != null) {
            importSnapshot(initialSnapshot)
        }
    }

    fun injectPrompt(
        key: String,
        prompt: String,
        order: Int = 100,
        sticky: Int = 0,
        uid: String = "",
    ) {
        val bucket = promptInjected.getOrPut(key) { LinkedHashMap() }
        val resolvedUid = uid.ifEmpty { EjsValues.djb2HashHex("$key#$prompt") }
        bucket[resolvedUid] = EjsInjectedPrompt(
            order = order,
            prompt = prompt,
            sticky = sticky,
            uid = resolvedUid,
        )
    }

    fun getPromptsInjected(
        key: String,
        postprocess: List<EjsPostProcess> = emptyList(),
        outlet: Boolean = forceOutlet,
    ): String {
        if (outlet) {
            if (postprocess.isEmpty()) {
                return "{{outletPromptsInjected:$key}}"
            }
            val tokenId = "pp_${ppCounter++}"
            postprocessOutlets[tokenId] = key to postprocess.toList()
            return "{{outletPromptsInjectedPP:$tokenId}}"
        }
        return resolvePrompts(key, postprocess)
    }

    fun applyOutletPromptsInjected(content: String, recursion: Int = 10): String {
        if (content.isEmpty() ||
            (!content.contains("{{outletPromptsInjected:") && !content.contains("{{outletPromptsInjectedPP:"))
        ) {
            return content
        }
        var result = content
        val limit = recursion.coerceAtLeast(1)
        for (step in 0 until limit) {
            val hasPlain = result.contains("{{outletPromptsInjected:")
            val hasPP = result.contains("{{outletPromptsInjectedPP:")
            if (!hasPlain && !hasPP) break

            if (hasPP) {
                result = OUTLET_PP_REGEX.replace(result) { match ->
                    val tokenId = match.groupValues[1]
                    val entry = postprocessOutlets[tokenId]
                    if (entry != null) resolvePrompts(entry.first, entry.second) else ""
                }
            }
            if (hasPlain) {
                result = OUTLET_PLAIN_REGEX.replace(result) { match ->
                    val key = match.groupValues[1]
                    resolvePrompts(key)
                }
            }
        }
        return result
    }

    fun setForceOutlet(force: Boolean = true) {
        forceOutlet = force
    }

    fun isForceOutlet(): Boolean = forceOutlet

    fun hasPromptsInjected(key: String): Boolean = !promptInjected[key].isNullOrEmpty()

    fun tickSticky(count: Int = 1) {
        val keysToRemove = mutableListOf<String>()
        for ((key, bucket) in promptInjected) {
            val uidsToRemove = mutableListOf<String>()
            for ((uid, entry) in bucket) {
                val newSticky = entry.sticky - count
                if (newSticky >= 0) {
                    bucket[uid] = entry.copy(sticky = newSticky)
                } else {
                    uidsToRemove += uid
                }
            }
            for (uid in uidsToRemove) {
                bucket.remove(uid)
            }
            if (bucket.isEmpty()) {
                keysToRemove += key
            }
        }
        for (key in keysToRemove) {
            promptInjected.remove(key)
        }
    }

    fun exportSnapshot(): Map<String, List<EjsInjectedPrompt>> {
        val out = LinkedHashMap<String, List<EjsInjectedPrompt>>()
        for ((key, bucket) in promptInjected) {
            if (bucket.isNotEmpty()) {
                out[key] = bucket.values.toList()
            }
        }
        return out
    }

    fun importSnapshot(snapshot: Map<String, List<EjsInjectedPrompt>>?) {
        promptInjected.clear()
        postprocessOutlets.clear()
        if (snapshot == null) return
        for ((key, items) in snapshot) {
            if (items.isEmpty()) continue
            val bucket = LinkedHashMap<String, EjsInjectedPrompt>()
            for (item in items) {
                val resolvedUid = item.uid.ifEmpty { EjsValues.djb2HashHex("$key#${item.prompt}") }
                bucket[resolvedUid] = item.copy(uid = resolvedUid)
            }
            if (bucket.isNotEmpty()) {
                promptInjected[key] = bucket
            }
        }
    }

    fun clear() {
        promptInjected.clear()
        postprocessOutlets.clear()
        forceOutlet = false
        ppCounter = 0
    }

    private fun resolvePrompts(key: String, postprocess: List<EjsPostProcess> = emptyList()): String {
        val bucket = promptInjected[key] ?: return ""
        var combined = bucket.values
            .sortedBy { it.order }
            .joinToString("\n") { it.prompt }

        for (pp in postprocess) {
            combined = when (val s = pp.search) {
                is EjsValue.RegexVal -> {
                    if (s.isGlobal) {
                        s.compiled.replace(combined) { pp.replace }
                    } else {
                        s.compiled.replaceFirst(combined, Regex.escapeReplacement(pp.replace))
                    }
                }
                else -> combined.replaceFirst(EjsValues.toJsString(s), pp.replace)
            }
        }
        return combined
    }

    companion object {
        private val OUTLET_PLAIN_REGEX = Regex("""\{\{outletPromptsInjected:(.+?)\}\}""")
        private val OUTLET_PP_REGEX = Regex("""\{\{outletPromptsInjectedPP:(.+?)\}\}""")
    }
}
