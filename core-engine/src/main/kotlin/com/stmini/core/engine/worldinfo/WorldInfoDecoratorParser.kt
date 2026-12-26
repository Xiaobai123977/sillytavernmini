package com.stmini.core.engine.worldinfo

/**
 * Structured representation of CCv3 `@@` / `@@@` lorebook decorators extracted from an entry's content.
 *
 * Unknown or invalid decorators are ignored during evaluation (triggering any immediately following
 * `@@@` fallback decorators) and preserved in [unknownDecorators] for diagnostics or extensions.
 */
data class WorldInfoDecorators(
    val activate: Boolean = false,
    val dontActivate: Boolean = false,
    val activateOnlyAfter: Int? = null,
    val activateOnlyEvery: Int? = null,
    val keepActivateAfterMatch: Boolean = false,
    val dontActivateAfterMatch: Boolean = false,
    val additionalKeys: List<List<String>> = emptyList(),
    val excludeKeys: List<String> = emptyList(),
    val excludeKeysAll: List<String> = emptyList(),
    val isGreeting: Int? = null,
    val ignoreOnMaxContext: Boolean = false,
    val scanDepth: Int? = null,
    val reverseDepth: Int? = null,
    val instructDepth: Int? = null,
    val depth: Int? = null,
    val role: String? = null,
    val position: WorldInfoPosition? = null,
    val positionName: String? = null,
    val appliedDecorators: List<String> = emptyList(),
    val unknownDecorators: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = !activate &&
            !dontActivate &&
            activateOnlyAfter == null &&
            activateOnlyEvery == null &&
            !keepActivateAfterMatch &&
            !dontActivateAfterMatch &&
            additionalKeys.isEmpty() &&
            excludeKeys.isEmpty() &&
            excludeKeysAll.isEmpty() &&
            isGreeting == null &&
            !ignoreOnMaxContext &&
            scanDepth == null &&
            reverseDepth == null &&
            instructDepth == null &&
            depth == null &&
            role == null &&
            position == null &&
            appliedDecorators.isEmpty() &&
            unknownDecorators.isEmpty()
}

data class WorldInfoDecoratorParseResult(
    val decorators: WorldInfoDecorators,
    val content: String,
)

/**
 * Pure parser for CCv3 lorebook `@@` decorators and `@@@` fallback chains.
 *
 * Parses consecutive decorator lines at the top of an entry's content, strips them (along with
 * surrounding blank separator newlines) to yield clean prompt content, and leaves raw JSON intact.
 */
object WorldInfoDecoratorParser {
    private val VALID_ROLES = setOf("assistant", "system", "user")

    private val KNOWN_NAMES = setOf(
        "activate",
        "dont_activate",
        "activate_only_after",
        "activate_only_every",
        "keep_activate_after_match",
        "dont_activate_after_match",
        "additional_keys",
        "exclude_keys",
        "exclude_keys_all",
        "is_greeting",
        "ignore_on_max_context",
        "scan_depth",
        "reverse_depth",
        "instruct_depth",
        "depth",
        "role",
        "position",
    )

    fun isKnownDecoratorName(name: String): Boolean = name.lowercase() in KNOWN_NAMES

    fun stripDecorators(content: String): String = parse(content).content

    fun parse(content: String): WorldInfoDecoratorParseResult {
        if (content.isEmpty()) {
            return WorldInfoDecoratorParseResult(WorldInfoDecorators(), content)
        }

        val lines = content.split('\n')
        val firstNonBlankIndex = lines.indexOfFirst { it.trimEnd('\r').isNotBlank() }
        if (firstNonBlankIndex == -1) {
            return WorldInfoDecoratorParseResult(WorldInfoDecorators(), content)
        }
        val firstLine = lines[firstNonBlankIndex].trimEnd('\r')
        if (!firstLine.startsWith("@@")) {
            return WorldInfoDecoratorParseResult(WorldInfoDecorators(), content)
        }

        var activate = false
        var dontActivate = false
        var activateOnlyAfter: Int? = null
        var activateOnlyEvery: Int? = null
        var keepActivateAfterMatch = false
        var dontActivateAfterMatch = false
        val additionalKeys = mutableListOf<List<String>>()
        var excludeKeys: List<String>? = null
        var excludeKeysAll: List<String>? = null
        var isGreeting: Int? = null
        var ignoreOnMaxContext = false
        var scanDepth: Int? = null
        var reverseDepth: Int? = null
        var instructDepth: Int? = null
        var depth: Int? = null
        var role: String? = null
        var position: WorldInfoPosition? = null
        var positionName: String? = null

        val seenSingleDecorators = mutableSetOf<String>()
        val appliedDecorators = mutableListOf<String>()
        val unknownDecorators = mutableListOf<String>()

        fun tryApply(normalizedLine: String): Boolean {
            val body = normalizedLine.removePrefix("@@")
            if (body.isEmpty()) return false
            val wsIndex = body.indexOfFirst { it == ' ' || it == '\t' }
            val rawName = if (wsIndex == -1) body else body.substring(0, wsIndex)
            val name = rawName.lowercase()
            val rawValue = if (wsIndex == -1) "" else body.substring(wsIndex + 1).trim()

            if (name !in KNOWN_NAMES) return false

            // Validate value before accepting; invalid values trigger fallback chains per CCv3 spec.
            when (name) {
                "activate" -> {
                    if (rawValue.isNotEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        activate = true
                        appliedDecorators += "@@$name"
                    }
                    return true
                }
                "dont_activate" -> {
                    if (rawValue.isNotEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        dontActivate = true
                        appliedDecorators += "@@$name"
                    }
                    return true
                }
                "keep_activate_after_match" -> {
                    if (rawValue.isNotEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        keepActivateAfterMatch = true
                        appliedDecorators += "@@$name"
                    }
                    return true
                }
                "dont_activate_after_match" -> {
                    if (rawValue.isNotEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        dontActivateAfterMatch = true
                        appliedDecorators += "@@$name"
                    }
                    return true
                }
                "ignore_on_max_context" -> {
                    if (rawValue.isNotEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        ignoreOnMaxContext = true
                        appliedDecorators += "@@$name"
                    }
                    return true
                }
                "activate_only_after" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it >= 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        activateOnlyAfter = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "activate_only_every" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it > 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        activateOnlyEvery = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "is_greeting" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it >= 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        isGreeting = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "scan_depth" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it >= 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        scanDepth = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "reverse_depth" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it >= 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        reverseDepth = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "instruct_depth" -> {
                    val n = rawValue.toIntOrNull()?.takeIf { it >= 0 } ?: return false
                    if (seenSingleDecorators.add(name)) {
                        instructDepth = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "depth" -> {
                    val n = rawValue.toIntOrNull() ?: return false
                    if (seenSingleDecorators.add(name)) {
                        depth = n
                        appliedDecorators += "@@$name $n"
                    }
                    return true
                }
                "role" -> {
                    val normalizedRole = rawValue.lowercase()
                    if (normalizedRole !in VALID_ROLES) return false
                    if (seenSingleDecorators.add(name)) {
                        role = normalizedRole
                        appliedDecorators += "@@$name $normalizedRole"
                    }
                    return true
                }
                "position" -> {
                    val normalizedPos = rawValue.lowercase()
                    val parsedPos = WorldInfoPosition.parseOrNull(normalizedPos) ?: return false
                    if (seenSingleDecorators.add(name)) {
                        position = parsedPos
                        positionName = normalizedPos
                        appliedDecorators += "@@$name $normalizedPos"
                    }
                    return true
                }
                "additional_keys" -> {
                    val keys = parseCsv(rawValue)
                    if (keys.isEmpty()) return false
                    // Per CCv3 spec, @@additional_keys can be used multiple times.
                    additionalKeys += keys
                    appliedDecorators += "@@$name ${keys.joinToString(",")}"
                    return true
                }
                "exclude_keys" -> {
                    val keys = parseCsv(rawValue)
                    if (keys.isEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        excludeKeys = keys
                        appliedDecorators += "@@$name ${keys.joinToString(",")}"
                    }
                    return true
                }
                "exclude_keys_all" -> {
                    val keys = parseCsv(rawValue)
                    if (keys.isEmpty()) return false
                    if (seenSingleDecorators.add(name)) {
                        excludeKeysAll = keys
                        appliedDecorators += "@@$name ${keys.joinToString(",")}"
                    }
                    return true
                }
                else -> return false
            }
        }

        var inFallbackMode = false
        var contentStartIndex = lines.size

        for (i in firstNonBlankIndex until lines.size) {
            val line = lines[i].trimEnd('\r')
            if (!line.startsWith("@@")) {
                contentStartIndex = i
                break
            }
            if (line.startsWith("@@@")) {
                if (!inFallbackMode) {
                    continue
                }
                val candidate = line.substring(1)
                if (tryApply(candidate)) {
                    inFallbackMode = false
                } else {
                    unknownDecorators += candidate
                    inFallbackMode = true
                }
            } else {
                if (tryApply(line)) {
                    inFallbackMode = false
                } else {
                    unknownDecorators += line
                    inFallbackMode = true
                }
            }
        }

        // Trim blank separator newlines directly following the decorator block per CCv3 spec.
        var bodyStart = contentStartIndex
        while (bodyStart < lines.size && lines[bodyStart].trimEnd('\r').isEmpty()) {
            bodyStart++
        }
        val cleanContent = if (bodyStart >= lines.size) {
            ""
        } else {
            lines.subList(bodyStart, lines.size).joinToString("\n")
        }

        return WorldInfoDecoratorParseResult(
            decorators = WorldInfoDecorators(
                activate = activate,
                dontActivate = dontActivate,
                activateOnlyAfter = activateOnlyAfter,
                activateOnlyEvery = activateOnlyEvery,
                keepActivateAfterMatch = keepActivateAfterMatch,
                dontActivateAfterMatch = dontActivateAfterMatch,
                additionalKeys = additionalKeys.toList(),
                excludeKeys = excludeKeys.orEmpty(),
                excludeKeysAll = excludeKeysAll.orEmpty(),
                isGreeting = isGreeting,
                ignoreOnMaxContext = ignoreOnMaxContext,
                scanDepth = scanDepth,
                reverseDepth = reverseDepth,
                instructDepth = instructDepth,
                depth = depth,
                role = role,
                position = position,
                positionName = positionName,
                appliedDecorators = appliedDecorators.toList(),
                unknownDecorators = unknownDecorators.toList(),
            ),
            content = cleanContent,
        )
    }

    private fun parseCsv(raw: String): List<String> =
        raw.split(',').map(String::trim).filter(String::isNotEmpty)
}
