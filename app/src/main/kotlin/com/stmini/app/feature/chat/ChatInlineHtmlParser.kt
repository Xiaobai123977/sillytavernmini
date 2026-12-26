package com.stmini.app.feature.chat

import kotlin.math.roundToInt

/** One ordered piece of a message body: native Compose markdown or a rich HTML fragment for the WebView host. */
internal sealed interface MixedContentSegment {
    data class Markdown(val markdown: String) : MixedContentSegment
    data class Html(val html: String) : MixedContentSegment
}

internal enum class StreamingPendingKind { HTML_FENCE, DETAILS, RICH_HTML }

internal data class StreamingRenderState(
    val visibleMarkdown: String,
    val htmlBlocks: List<String>,
    val segments: List<MixedContentSegment>,
    val pendingKind: StreamingPendingKind? = null,
    val pendingSource: String? = null,
    val pendingLabel: String = "",
    val fingerprint: Long = 0L,
    val htmlFingerprint: Long = 0L,
) {
    val hasPendingHtml: Boolean get() = pendingKind != null
    val hasRenderableHtml: Boolean get() = htmlBlocks.isNotEmpty()
    val joinedHtml: String get() = htmlBlocks.joinToString("\n")
}

internal const val STREAMING_HTML_PENDING_LABEL = "前端界面生成中…"

internal data class HtmlTagToken(
    val name: String,
    val closing: Boolean,
    val selfClosing: Boolean,
    val attrs: Map<String, String>,
    val start: Int,
    val endExclusive: Int,
)

internal data class NativeHtmlBlock(
    val tag: String,
    val start: Int,
    val endExclusive: Int,
    val open: Boolean,
    val openTagEnd: Int,
    val closeTagStart: Int,
)

private val VOID_HTML_TAGS = setOf(
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr",
)

private val RAW_TEXT_HTML_TAGS = setOf("style", "script")

private val RICH_HTML_BLOCK_TAGS = setOf(
    "style", "script", "div", "table", "svg", "canvas", "iframe", "html", "head", "body",
    "section", "article", "main", "header", "footer", "nav", "aside", "form",
    "video", "audio", "picture", "template", "object",
)

private val NATIVE_BLOCK_TAGS = setOf("details", "center", "blockquote")

private val BLOCK_STACK_TAGS = RICH_HTML_BLOCK_TAGS + setOf("details")

private val HTML_BLOCK_TAG_REGEX = Regex(
    """<\s*(?:!doctype|html|head|body|style|script|div|details|iframe|canvas|svg)\b""",
    RegexOption.IGNORE_CASE,
)

/** Linear-time HTML tag scanner. Returns null for comments, malformed tags and incomplete fragments. */
internal fun scanHtmlTagAt(text: String, start: Int): HtmlTagToken? {
    if (start !in text.indices || text[start] != '<') return null
    val n = text.length
    var i = start + 1
    if (i >= n) return null
    if (text.startsWith("!--", i)) return null
    if (text[i] == '!' || text[i] == '?') {
        val end = text.indexOf('>', i + 1)
        if (end < 0) return null
        val raw = text.substring(i + 1, end).trim().lowercase()
        val name = if (raw.startsWith("doctype")) "!doctype" else return null
        return HtmlTagToken(name, closing = false, selfClosing = false, attrs = emptyMap(), start = start, endExclusive = end + 1)
    }
    var closing = false
    if (text[i] == '/') {
        closing = true
        i++
    }
    if (i >= n || !text[i].isLetter()) return null
    val nameStart = i
    while (i < n && (text[i].isLetterOrDigit() || text[i] == '-' || text[i] == '_' || text[i] == ':')) i++
    val name = text.substring(nameStart, i).lowercase()
    if (closing) {
        while (i < n && text[i].isWhitespace()) i++
        if (i < n && text[i] == '>') return HtmlTagToken(name, true, false, emptyMap(), start, i + 1)
        return null
    }
    val attrs = linkedMapOf<String, String>()
    while (i < n) {
        while (i < n && text[i].isWhitespace()) i++
        if (i >= n) return null
        val ch = text[i]
        if (ch == '>') return HtmlTagToken(name, false, false, attrs, start, i + 1)
        if (ch == '/') {
            if (i + 1 < n && text[i + 1] == '>') return HtmlTagToken(name, false, true, attrs, start, i + 2)
            i++
            continue
        }
        if (ch == '<') return null
        val attrStart = i
        while (i < n && !text[i].isWhitespace() && text[i] != '=' && text[i] != '>' && text[i] != '/' && text[i] != '<') i++
        if (i == attrStart) {
            i++
            continue
        }
        val attrName = text.substring(attrStart, i).lowercase()
        while (i < n && text[i].isWhitespace()) i++
        var attrValue = ""
        if (i < n && text[i] == '=') {
            i++
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) return null
            if (text[i] == '"' || text[i] == '\'') {
                val quote = text[i]
                i++
                val valueStart = i
                while (i < n && text[i] != quote) {
                    if (text[i] == '<') return null
                    i++
                }
                if (i >= n) return null
                attrValue = text.substring(valueStart, i)
                i++
            } else {
                val valueStart = i
                while (i < n && !text[i].isWhitespace() && text[i] != '>') {
                    if (text[i] == '<') return null
                    i++
                }
                attrValue = text.substring(valueStart, i)
            }
        }
        if (attrName.isNotEmpty() && !attrs.containsKey(attrName)) attrs[attrName] = attrValue
    }
    return null
}

private fun findRawTextClose(text: String, open: HtmlTagToken): HtmlTagToken? {
    val needle = "</" + open.name
    var searchFrom = open.endExclusive
    while (searchFrom < text.length) {
        val idx = text.indexOf(needle, searchFrom, ignoreCase = true)
        if (idx < 0) return null
        val afterName = idx + needle.length
        if (afterName < text.length && (text[afterName].isWhitespace() || text[afterName] == '>')) {
            val token = scanHtmlTagAt(text, idx)
            if (token != null && token.closing && token.name == open.name) return token
        }
        searchFrom = idx + 2
    }
    return null
}

/** Finds the matching closing tag token for an opening tag, skipping raw style/script bodies. */
internal fun findHtmlElementCloseTag(text: String, open: HtmlTagToken, fromIndex: Int = open.endExclusive): HtmlTagToken? {
    if (open.name in RAW_TEXT_HTML_TAGS) return findRawTextClose(text, open)
    val n = text.length
    var pos = fromIndex.coerceAtLeast(open.endExclusive)
    var depth = 1
    while (pos < n) {
        val idx = text.indexOf('<', pos)
        if (idx < 0) return null
        if (text.startsWith("<!--", idx)) {
            val end = text.indexOf("-->", idx + 4)
            pos = if (end < 0) n else end + 3
            continue
        }
        val tag = scanHtmlTagAt(text, idx)
        if (tag == null) {
            pos = idx + 1
            continue
        }
        if (tag.name == open.name) {
            if (tag.closing) {
                depth--
                if (depth == 0) return tag
            } else if (!tag.selfClosing && tag.name !in VOID_HTML_TAGS) {
                depth++
                if (depth > 4096) return null
            }
        } else if (!tag.closing && !tag.selfClosing && tag.name in RAW_TEXT_HTML_TAGS) {
            val rawClose = findRawTextClose(text, tag) ?: return null
            pos = rawClose.endExclusive
            continue
        }
        pos = tag.endExclusive
    }
    return null
}

internal fun findHtmlElementClose(text: String, open: HtmlTagToken, fromIndex: Int = open.endExclusive): Int? =
    findHtmlElementCloseTag(text, open, fromIndex)?.endExclusive

private data class FenceInfo(val tickCount: Int, val info: String)

private fun fenceInfo(line: String): FenceInfo? {
    var i = 0
    while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
    var ticks = 0
    while (i < line.length && line[i] == '`') {
        ticks++
        i++
    }
    if (ticks < 3) return null
    return FenceInfo(ticks, line.substring(i).trim())
}

private fun isClosingFence(line: String, minTicks: Int): Boolean {
    var i = 0
    while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
    var ticks = 0
    while (i < line.length && line[i] == '`') {
        ticks++
        i++
    }
    if (ticks < minTicks) return false
    while (i < line.length) {
        if (line[i] != ' ' && line[i] != '\t') return false
        i++
    }
    return true
}

private fun fenceLanguage(info: String): String =
    info.substringBefore(' ').substringBefore('\t').lowercase()

internal fun stableContentHash64(value: String): Long {
    var hash = -3750763034362895579L // 14695981039346656037 as signed Long
    for (ch in value) {
        hash = hash xor ch.code.toLong()
        hash *= 1099511628211L
    }
    return hash
}

private fun normalizeMarkdownText(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ""
    val sb = StringBuilder(trimmed.length)
    var newlines = 0
    for (ch in trimmed) {
        if (ch == '\n') {
            newlines++
            if (newlines <= 2) sb.append(ch)
        } else {
            newlines = 0
            sb.append(ch)
        }
    }
    return sb.toString().trim()
}

private fun normalizeSegments(parts: List<MixedContentSegment>): Pair<List<MixedContentSegment>, List<String>> {
    val segments = mutableListOf<MixedContentSegment>()
    val htmlBlocks = mutableListOf<String>()
    fun addMarkdown(raw: String) {
        val text = normalizeMarkdownText(raw)
        if (text.isEmpty()) return
        val last = segments.lastOrNull()
        if (last is MixedContentSegment.Markdown) {
            segments[segments.lastIndex] = MixedContentSegment.Markdown(normalizeMarkdownText(last.markdown + "\n\n" + text))
        } else {
            segments += MixedContentSegment.Markdown(text)
        }
    }
    parts.forEach { part ->
        when (part) {
            is MixedContentSegment.Markdown -> addMarkdown(part.markdown)
            is MixedContentSegment.Html -> {
                val html = part.html.trim()
                if (html.isNotEmpty()) {
                    htmlBlocks += html
                    segments += MixedContentSegment.Html(html)
                }
            }
        }
    }
    return segments to htmlBlocks
}

/** Splits a markdown chunk into normal prose and balanced rich HTML blocks (style/div/table/svg/etc). */
internal fun splitProseRichHtml(raw: String): List<MixedContentSegment> {
    if (raw.isEmpty()) return emptyList()
    val parts = mutableListOf<MixedContentSegment>()
    val markdown = StringBuilder()
    fun flushMarkdown() {
        if (markdown.isNotEmpty()) {
            parts += MixedContentSegment.Markdown(markdown.toString())
            markdown.clear()
        }
    }
    val n = raw.length
    var i = 0
    while (i < n) {
        val ch = raw[i]
        if (ch == '`') {
            val end = raw.indexOf('`', i + 1)
            if (end > i) {
                markdown.append(raw, i, end + 1)
                i = end + 1
                continue
            }
            markdown.append(ch)
            i++
            continue
        }
        if (ch != '<') {
            if (ch == '&') {
                // Keep entity scanner linear; inline rendering decodes entities later.
            }
            markdown.append(ch)
            i++
            continue
        }
        if (raw.startsWith("<!--", i)) {
            val end = raw.indexOf("-->", i + 4)
            if (end >= 0) {
                markdown.append(raw, i, end + 3)
                i = end + 3
                continue
            }
            markdown.append(ch)
            i++
            continue
        }
        if (raw.startsWith("<!doctype", i, ignoreCase = true)) {
            val htmlStart = raw.indexOf("<html", i + 1, ignoreCase = true)
            if (htmlStart >= 0) {
                val htmlOpen = scanHtmlTagAt(raw, htmlStart)
                if (htmlOpen != null && htmlOpen.name == "html") {
                    val end = findHtmlElementClose(raw, htmlOpen)
                    if (end != null) {
                        flushMarkdown()
                        val html = raw.substring(i, end).trim()
                        if (html.isNotEmpty()) parts += MixedContentSegment.Html(html)
                        i = end
                        continue
                    }
                }
            }
            markdown.append(ch)
            i++
            continue
        }
        val tag = scanHtmlTagAt(raw, i)
        if (tag == null || tag.closing) {
            markdown.append(ch)
            i++
            continue
        }
        if (tag.name in NATIVE_BLOCK_TAGS) {
            val close = if (!tag.selfClosing) findHtmlElementCloseTag(raw, tag) else null
            if (close != null) {
                markdown.append(raw, i, close.endExclusive)
                i = close.endExclusive
                continue
            }
            markdown.append(raw, i, tag.endExclusive)
            i = tag.endExclusive
            continue
        }
        if (tag.name in RICH_HTML_BLOCK_TAGS && !tag.selfClosing) {
            val close = findHtmlElementCloseTag(raw, tag)
            if (close != null) {
                var blockEnd = close.endExclusive
                if (tag.name == "html" || tag.name == "body") {
                    // Whole-document fragments may be followed by nothing; adjacent merging still applies below.
                }
                while (true) {
                    var p = blockEnd
                    while (p < n && raw[p].isWhitespace()) p++
                    if (p >= n || raw[p] != '<') break
                    if (raw.startsWith("<!--", p)) break
                    val next = scanHtmlTagAt(raw, p)
                    if (next == null || next.closing || next.selfClosing || next.name !in RICH_HTML_BLOCK_TAGS) break
                    val nextClose = findHtmlElementCloseTag(raw, next) ?: break
                    blockEnd = nextClose.endExclusive
                }
                flushMarkdown()
                val html = raw.substring(i, blockEnd).trim()
                if (html.isNotEmpty()) parts += MixedContentSegment.Html(html)
                i = blockEnd
                continue
            }
            // Unclosed rich block: keep the remainder in markdown and stop scanning (linear O(n) guard).
            markdown.append(raw, i, n)
            i = n
            continue
        }
        markdown.append(ch)
        i++
    }
    flushMarkdown()
    return parts
}

internal fun extractMixedHtmlContent(body: String): ExtractedHtmlContent {
    if (body.isBlank()) return ExtractedHtmlContent("", emptyList())
    val normalized = body.replace("\r\n", "\n").replace("\r", "\n")
    val parts = mutableListOf<MixedContentSegment>()
    val mdBuffer = StringBuilder()

    fun flushMarkdown() {
        if (mdBuffer.isEmpty()) return
        val raw = mdBuffer.toString()
        mdBuffer.clear()
        parts += splitProseRichHtml(raw)
    }

    val lines = normalized.split('\n')
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val open = fenceInfo(line)
        if (open == null) {
            mdBuffer.append(line).append('\n')
            i++
            continue
        }
        val lang = fenceLanguage(open.info)
        val codeLines = mutableListOf<String>()
        var j = i + 1
        var closed = false
        while (j < lines.size) {
            if (isClosingFence(lines[j], open.tickCount)) {
                closed = true
                break
            }
            codeLines += lines[j]
            j++
        }
        val code = codeLines.joinToString("\n")
        val isHtmlFence = lang == "html" || lang == "htm" ||
            (lang.isEmpty() && HTML_BLOCK_TAG_REGEX.containsMatchIn(code))
        if (isHtmlFence && (closed || lang == "html" || lang == "htm")) {
            flushMarkdown()
            val cleanHtml = code.trim()
            if (cleanHtml.isNotEmpty()) parts += MixedContentSegment.Html(cleanHtml)
        } else {
            val endIndex = if (closed) j else lines.lastIndex
            for (lineIndex in i..endIndex) {
                mdBuffer.append(lines[lineIndex]).append('\n')
            }
        }
        i = if (closed) j + 1 else lines.size
    }
    flushMarkdown()

    val (segments, htmlBlocks) = normalizeSegments(parts)
    val visibleMarkdown = normalizeMarkdownText(
        segments.mapNotNull { (it as? MixedContentSegment.Markdown)?.markdown }.joinToString("\n\n"),
    )
    return ExtractedHtmlContent(visibleMarkdown = visibleMarkdown, htmlBlocks = htmlBlocks, segments = segments)
}

/** Finds the first unclosed rich HTML fence in a streaming draft. */
private data class UnclosedFence(val startOffset: Int, val content: String)

private fun findUnclosedHtmlFence(text: String): UnclosedFence? {
    val n = text.length
    var offset = 0
    while (offset < n) {
        val lineEnd = text.indexOf('\n', offset).let { if (it < 0) n else it }
        val line = text.substring(offset, lineEnd)
        val open = fenceInfo(line)
        if (open == null) {
            if (lineEnd >= n) break
            offset = lineEnd + 1
            continue
        }
        var scan = if (lineEnd < n) lineEnd + 1 else n
        var closed = false
        while (scan <= n) {
            val end = text.indexOf('\n', scan).let { if (it < 0) n else it }
            val candidate = text.substring(scan, end)
            if (isClosingFence(candidate, open.tickCount)) {
                closed = true
                offset = if (end < n) end + 1 else n + 1
                break
            }
            if (end >= n) break
            scan = end + 1
        }
        if (!closed) {
            val contentStart = if (lineEnd < n) lineEnd + 1 else n
            val content = text.substring(contentStart)
            val lang = fenceLanguage(open.info)
            val isHtml = lang == "html" || lang == "htm" ||
                (lang.isEmpty() && HTML_BLOCK_TAG_REGEX.containsMatchIn(content))
            return if (isHtml) UnclosedFence(offset, content) else null
        }
    }
    return null
}

private data class UnclosedBlock(val startIndex: Int, val kind: StreamingPendingKind)

private data class OpenBlock(val name: String, val startIndex: Int)

private fun incompleteBlockTagStart(text: String, pos: Int): Int? {
    val n = text.length
    if (pos < 0 || pos >= n || text[pos] != '<') return null
    var i = pos + 1
    var closing = false
    if (i < n && text[i] == '/') {
        closing = true
        i++
    }
    if (i >= n) return null
    if (text[i] == '!' || text[i] == '?' || text[i] == '/') return null
    val nameStart = i
    while (i < n && text[i].isLetter()) i++
    if (i == nameStart) return null
    val name = text.substring(nameStart, i).lowercase()
    val rest = text.substring(i)
    if (rest.any { it == '>' }) return null
    val known = BLOCK_STACK_TAGS.any { it == name || it.startsWith(name) }
    if (!known) return null
    if (closing) return null // an incomplete closing tag is handled by the open stack, not a fresh pending block
    return pos
}

private fun findUnclosedHtmlBlock(text: String): UnclosedBlock? {
    val stack = ArrayDeque<OpenBlock>()
    val n = text.length
    var pos = 0
    while (pos < n) {
        if (pos == 0 || text[pos - 1] == '\n') {
            val lineEnd = text.indexOf('\n', pos).let { if (it < 0) n else it }
            val line = text.substring(pos, lineEnd)
            val open = fenceInfo(line)
            if (open != null) {
                var scan = if (lineEnd < n) lineEnd + 1 else n
                var closed = false
                while (scan <= n) {
                    val end = text.indexOf('\n', scan).let { if (it < 0) n else it }
                    if (isClosingFence(text.substring(scan, end), open.tickCount)) {
                        closed = true
                        pos = if (end < n) end + 1 else n
                        break
                    }
                    if (end >= n) break
                    scan = end + 1
                }
                if (!closed) return null
                continue
            }
        }
        val ch = text[pos]
        if (ch == '`') {
            val end = text.indexOf('`', pos + 1)
            if (end > pos) {
                pos = end + 1
                continue
            }
            pos++
            continue
        }
        if (ch != '<') {
            pos++
            continue
        }
        if (text.startsWith("<!--", pos)) {
            val end = text.indexOf("-->", pos + 4)
            pos = if (end < 0) n else end + 3
            continue
        }
        val tag = scanHtmlTagAt(text, pos)
        if (tag == null) {
            val incomplete = incompleteBlockTagStart(text, pos)
            if (incomplete != null) {
                val start = stack.firstOrNull()?.startIndex ?: incomplete
                val name = stack.firstOrNull()?.name ?: afterTagName(text, incomplete)
                val kind = if (name == "details") StreamingPendingKind.DETAILS else StreamingPendingKind.RICH_HTML
                return UnclosedBlock(start, kind)
            }
            pos++
            continue
        }
        if (tag.closing) {
            if (tag.name in BLOCK_STACK_TAGS) {
                var match = -1
                for (idx in stack.lastIndex downTo 0) {
                    if (stack[idx].name == tag.name) {
                        match = idx
                        break
                    }
                }
                if (match >= 0) {
                    while (stack.size > match) stack.removeAt(stack.lastIndex)
                }
            }
            pos = tag.endExclusive
            continue
        }
        if (!tag.selfClosing && tag.name in BLOCK_STACK_TAGS) {
            if (tag.name in RAW_TEXT_HTML_TAGS) {
                val close = findHtmlElementCloseTag(text, tag)
                if (close == null) {
                    val first = stack.firstOrNull()
                    return UnclosedBlock(
                        startIndex = first?.startIndex ?: tag.start,
                        kind = if (first?.name == "details") StreamingPendingKind.DETAILS else StreamingPendingKind.RICH_HTML,
                    )
                }
                pos = close.endExclusive
                continue
            }
            stack.addLast(OpenBlock(tag.name, tag.start))
            if (stack.size > 512) {
                val first = stack.first()
                return UnclosedBlock(
                    first.startIndex,
                    if (first.name == "details") StreamingPendingKind.DETAILS else StreamingPendingKind.RICH_HTML,
                )
            }
        }
        pos = tag.endExclusive
    }
    val first = stack.firstOrNull() ?: return null
    return UnclosedBlock(
        startIndex = first.startIndex,
        kind = if (first.name == "details") StreamingPendingKind.DETAILS else StreamingPendingKind.RICH_HTML,
    )
}

private fun afterTagName(text: String, pos: Int): String {
    var i = pos + 1
    if (i < text.length && text[i] == '/') i++
    val start = i
    while (i < text.length && text[i].isLetter()) i++
    return text.substring(start, i).lowercase()
}

/** Streaming render-state extraction: separates completed prose/html from an unclosed rich frontend block. */
internal fun extractStreamingRenderState(partialText: String): StreamingRenderState {
    if (partialText.isBlank()) {
        return StreamingRenderState("", emptyList(), emptyList(), fingerprint = stableContentHash64(""))
    }
    val normalized = partialText.replace("\r\n", "\n").replace("\r", "\n")
    val unclosedFence = findUnclosedHtmlFence(normalized)
    if (unclosedFence != null) {
        val extracted = extractMixedHtmlContent(normalized.substring(0, unclosedFence.startOffset))
        val pendingSource = unclosedFence.content.trim()
        val joined = extracted.htmlBlocks.joinToString("\n")
        val fingerprint = stableContentHash64(
            "fence|" + extracted.visibleMarkdown + "|" + joined + "|" + pendingSource,
        )
        return StreamingRenderState(
            visibleMarkdown = extracted.visibleMarkdown,
            htmlBlocks = extracted.htmlBlocks,
            segments = extracted.segments,
            pendingKind = StreamingPendingKind.HTML_FENCE,
            pendingSource = pendingSource,
            pendingLabel = STREAMING_HTML_PENDING_LABEL,
            fingerprint = fingerprint,
            htmlFingerprint = stableContentHash64(joined),
        )
    }
    val unclosedBlock = findUnclosedHtmlBlock(normalized)
    if (unclosedBlock != null) {
        val prefix = normalized.substring(0, unclosedBlock.startIndex)
        val extracted = extractMixedHtmlContent(prefix)
        val pendingSource = normalized.substring(unclosedBlock.startIndex).trim()
        val joined = extracted.htmlBlocks.joinToString("\n")
        val fingerprint = stableContentHash64(
            unclosedBlock.kind.name + "|" + extracted.visibleMarkdown + "|" + joined + "|" + pendingSource,
        )
        return StreamingRenderState(
            visibleMarkdown = extracted.visibleMarkdown,
            htmlBlocks = extracted.htmlBlocks,
            segments = extracted.segments,
            pendingKind = unclosedBlock.kind,
            pendingSource = pendingSource,
            pendingLabel = STREAMING_HTML_PENDING_LABEL,
            fingerprint = fingerprint,
            htmlFingerprint = stableContentHash64(joined),
        )
    }
    val extracted = extractMixedHtmlContent(normalized)
    val joined = extracted.htmlBlocks.joinToString("\n")
    return StreamingRenderState(
        visibleMarkdown = extracted.visibleMarkdown,
        htmlBlocks = extracted.htmlBlocks,
        segments = extracted.segments,
        pendingKind = null,
        pendingSource = null,
        pendingLabel = "",
        fingerprint = stableContentHash64("complete|" + extracted.visibleMarkdown + "|" + joined),
        htmlFingerprint = stableContentHash64(joined),
    )
}

/** Finds top-level native block HTML elements (details/center/blockquote) outside fenced code. */
internal fun findTopLevelNativeHtmlBlocks(raw: String): List<NativeHtmlBlock> {
    val result = mutableListOf<NativeHtmlBlock>()
    val n = raw.length
    var i = 0
    while (i < n) {
        if (i == 0 || raw[i - 1] == '\n') {
            val lineEnd = raw.indexOf('\n', i).let { if (it < 0) n else it }
            val open = fenceInfo(raw.substring(i, lineEnd))
            if (open != null) {
                var scan = if (lineEnd < n) lineEnd + 1 else n
                var closed = false
                while (scan <= n) {
                    val end = raw.indexOf('\n', scan).let { if (it < 0) n else it }
                    if (isClosingFence(raw.substring(scan, end), open.tickCount)) {
                        closed = true
                        i = if (end < n) end + 1 else n
                        break
                    }
                    if (end >= n) break
                    scan = end + 1
                }
                if (!closed) break
                continue
            }
        }
        val ch = raw[i]
        if (ch == '`') {
            val end = raw.indexOf('`', i + 1)
            if (end > i) {
                i = end + 1
                continue
            }
            i++
            continue
        }
        if (ch != '<') {
            i++
            continue
        }
        if (raw.startsWith("<!--", i)) {
            val end = raw.indexOf("-->", i + 4)
            i = if (end < 0) n else end + 3
            continue
        }
        val tag = scanHtmlTagAt(raw, i)
        if (tag == null) {
            i++
            continue
        }
        if (!tag.closing && !tag.selfClosing && tag.name in NATIVE_BLOCK_TAGS) {
            val close = findHtmlElementCloseTag(raw, tag)
            if (close != null) {
                val openAttr = tag.attrs["open"]
                val open = tag.attrs.containsKey("open") && openAttr?.lowercase() !in setOf("false", "0")
                result += NativeHtmlBlock(tag.name, tag.start, close.endExclusive, open, tag.endExclusive, close.start)
                i = close.endExclusive
                continue
            }
        }
        i = tag.endExclusive
    }
    return result
}

internal fun splitDetailsContent(inner: String): Pair<String, String> {
    val n = inner.length
    var i = 0
    while (i < n) {
        if (inner.startsWith("<!--", i)) {
            val end = inner.indexOf("-->", i + 4)
            i = if (end < 0) n else end + 3
            continue
        }
        val tag = scanHtmlTagAt(inner, i)
        if (tag != null && !tag.closing && tag.name == "summary") {
            val close = findHtmlElementCloseTag(inner, tag)
            if (close != null) {
                val summary = inner.substring(tag.endExclusive, close.start).trim()
                val body = (inner.substring(0, tag.start) + inner.substring(close.endExclusive)).trim()
                return summary to body
            }
        }
        i++
    }
    return "" to inner.trim()
}

internal sealed interface InlineHtmlStyleFrame {
    data class Override(
        val name: String,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val underline: Boolean? = null,
        val lineThrough: Boolean? = null,
        val monospace: Boolean? = null,
        val colorArgb: Long? = null,
        val backgroundArgb: Long? = null,
        val fontSizeScale: Float? = null,
        val baseline: Int? = null,
        val href: String? = null,
        val imageSrc: String? = null,
    ) : InlineHtmlStyleFrame
}

internal data class InlineHtmlStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val lineThrough: Boolean = false,
    val monospace: Boolean = false,
    val colorArgb: Long? = null,
    val backgroundArgb: Long? = null,
    val fontSizeScale: Float = 1f,
    val baseline: Int = 0,
    val href: String? = null,
    val imageSrc: String? = null,
)

internal data class InlineHtmlSpan(
    val text: String,
    val style: InlineHtmlStyle = InlineHtmlStyle(),
    val rubyText: String? = null,
)

private data class HtmlStyleFrame(
    val name: String,
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val lineThrough: Boolean? = null,
    val monospace: Boolean? = null,
    val colorArgb: Long? = null,
    val backgroundArgb: Long? = null,
    val fontSizeScale: Float? = null,
    val baseline: Int? = null,
    val href: String? = null,
    val imageSrc: String? = null,
)

private data class RubyCapture(
    val base: StringBuilder = StringBuilder(),
    val annotation: StringBuilder = StringBuilder(),
    var inAnnotation: Boolean = false,
    val style: InlineHtmlStyle = InlineHtmlStyle(),
)

private val NAMED_CSS_COLORS = mapOf(
    "black" to 0xFF000000L, "white" to 0xFFFFFFFFL, "red" to 0xFFFF0000L, "green" to 0xFF008000L,
    "lime" to 0xFF00FF00L, "blue" to 0xFF0000FFL, "yellow" to 0xFFFFFF00L, "orange" to 0xFFFFA500L,
    "purple" to 0xFF800080L, "pink" to 0xFFFFC0CBL, "gray" to 0xFF808080L, "grey" to 0xFF808080L,
    "silver" to 0xFFC0C0C0L, "maroon" to 0xFF800000L, "navy" to 0xFF000080L, "teal" to 0xFF008080L,
    "aqua" to 0xFF00FFFFL, "cyan" to 0xFF00FFFFL, "fuchsia" to 0xFFFF00FFL, "magenta" to 0xFFFF00FFL,
    "olive" to 0xFF808000L, "brown" to 0xFFA52A2AL, "gold" to 0xFFFFD700L, "coral" to 0xFFFF7F50L,
    "transparent" to 0x00000000L,
)

internal fun parseCssColorArgb(value: String): Long? {
    val trimmedValue = value.trim()
    val raw = if (trimmedValue.endsWith("!important", ignoreCase = true)) {
        trimmedValue.dropLast("!important".length).trim()
    } else {
        trimmedValue
    }
    if (raw.isEmpty()) return null
    val lower = raw.lowercase()
    NAMED_CSS_COLORS[lower]?.let { return it }
    if (lower.startsWith("#")) {
        val hex = lower.substring(1)
        if (hex.isEmpty() || hex.any { it !in "0123456789abcdef" }) return null
        return when (hex.length) {
            3 -> {
                val r = hex.substring(0, 1).repeat(2).toInt(16)
                val g = hex.substring(1, 2).repeat(2).toInt(16)
                val b = hex.substring(2, 3).repeat(2).toInt(16)
                0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
            }
            4 -> {
                val r = hex.substring(0, 1).repeat(2).toInt(16)
                val g = hex.substring(1, 2).repeat(2).toInt(16)
                val b = hex.substring(2, 3).repeat(2).toInt(16)
                val a = hex.substring(3, 4).repeat(2).toInt(16)
                (a.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
            }
            6 -> {
                val r = hex.substring(0, 2).toInt(16)
                val g = hex.substring(2, 4).toInt(16)
                val b = hex.substring(4, 6).toInt(16)
                0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
            }
            8 -> {
                val r = hex.substring(0, 2).toInt(16)
                val g = hex.substring(2, 4).toInt(16)
                val b = hex.substring(4, 6).toInt(16)
                val a = hex.substring(6, 8).toInt(16)
                (a.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
            }
            else -> null
        }
    }
    if (lower.startsWith("rgb(") || lower.startsWith("rgba(")) {
        val open = lower.indexOf('(')
        val close = lower.indexOf(')', open + 1)
        if (open < 0 || close < 0) return null
        val pieces = lower.substring(open + 1, close).split(',').map { it.trim() }
        if (pieces.size !in 3..4) return null
        fun channel(part: String): Int? {
            return if (part.endsWith("%")) part.dropLast(1).toDoubleOrNull()?.let { (it * 255.0 / 100.0).roundToInt().coerceIn(0, 255) }
            else part.toDoubleOrNull()?.roundToInt()?.coerceIn(0, 255)
        }
        val r = channel(pieces[0]) ?: return null
        val g = channel(pieces[1]) ?: return null
        val b = channel(pieces[2]) ?: return null
        val a = if (pieces.size == 4) {
            val p = pieces[3]
            if (p.endsWith("%")) p.dropLast(1).toDoubleOrNull()?.div(100.0)?.coerceIn(0.0, 1.0) ?: return null
            else p.toDoubleOrNull()?.coerceIn(0.0, 1.0) ?: return null
        } else 1.0
        val alpha = (a * 255.0).roundToInt().coerceIn(0, 255)
        return (alpha.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
    }
    return null
}

private fun styleFrameFromStyleAttr(name: String, style: String): HtmlStyleFrame {
    var bold: Boolean? = null
    var italic: Boolean? = null
    var underline: Boolean? = null
    var lineThrough: Boolean? = null
    var monospace: Boolean? = null
    var color: Long? = null
    var background: Long? = null
    var fontScale: Float? = null
    style.split(';').forEach { declaration ->
        val colon = declaration.indexOf(':')
        if (colon <= 0) return@forEach
        val prop = declaration.substring(0, colon).trim().lowercase()
        val value = declaration.substring(colon + 1).trim()
        val lowerValue = value.lowercase()
        when (prop) {
            "color" -> parseCssColorArgb(value)?.let { color = it }
            "background", "background-color" -> {
                parseCssColorArgb(value)?.let { background = it } ?: run {
                    value.split(' ', ',').map { it.trim() }.firstNotNullOfOrNull { parseCssColorArgb(it) }?.let { background = it }
                }
            }
            "font-weight" -> bold = when {
                lowerValue.contains("bold") -> true
                lowerValue == "normal" || lowerValue == "lighter" -> false
                else -> lowerValue.toIntOrNull()?.let { it >= 600 } ?: bold
            }
            "font-style" -> italic = when {
                lowerValue.contains("italic") || lowerValue.contains("oblique") -> true
                lowerValue == "normal" -> false
                else -> italic
            }
            "text-decoration", "text-decoration-line" -> {
                if (lowerValue.contains("none")) {
                    underline = false
                    lineThrough = false
                } else {
                    if (lowerValue.contains("underline")) underline = true
                    if (lowerValue.contains("line-through")) lineThrough = true
                }
            }
            "font-family" -> monospace = lowerValue.contains("mono") || lowerValue.contains("courier") || lowerValue.contains("consolas")
            "font-size" -> {
                val scale = when {
                    lowerValue.endsWith("px") -> lowerValue.dropLast(2).toFloatOrNull()?.div(14f)
                    lowerValue.endsWith("em") -> lowerValue.dropLast(2).toFloatOrNull()
                    lowerValue.endsWith("%") -> lowerValue.dropLast(1).toFloatOrNull()?.div(100f)
                    lowerValue == "small" || lowerValue == "smaller" -> 0.85f
                    lowerValue == "x-small" || lowerValue == "xx-small" -> 0.72f
                    lowerValue == "large" || lowerValue == "larger" -> 1.15f
                    else -> null
                }
                if (scale != null && scale.isFinite() && scale > 0f) fontScale = scale.coerceIn(0.5f, 2.0f)
            }
        }
    }
    return HtmlStyleFrame(
        name = name, bold = bold, italic = italic, underline = underline, lineThrough = lineThrough,
        monospace = monospace, colorArgb = color, backgroundArgb = background, fontSizeScale = fontScale,
    )
}

private fun HtmlStyleFrame.toOverride(): InlineHtmlStyleFrame.Override = InlineHtmlStyleFrame.Override(
    name = name, bold = bold, italic = italic, underline = underline, lineThrough = lineThrough,
    monospace = monospace, colorArgb = colorArgb, backgroundArgb = backgroundArgb,
    fontSizeScale = fontSizeScale, baseline = baseline, href = href, imageSrc = imageSrc,
)

private fun decodeHtmlEntities(text: String): String {
    if (!text.contains('&')) return text
    val tb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch != '&') {
            tb.append(ch)
            i++
            continue
        }
        val semi = text.indexOf(';', i + 1)
        if (semi < 0 || semi - i > 12) {
            tb.append(ch)
            i++
            continue
        }
        val entity = text.substring(i + 1, semi)
        val decoded = when (entity.lowercase()) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            "nbsp" -> " "
            else -> when {
                entity.startsWith("#x") || entity.startsWith("#X") -> entity.substring(2).toIntOrNull(16)?.let { codePointToString(it) }
                entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.let { codePointToString(it) }
                else -> null
            }
        }
        if (decoded != null) {
            tb.append(decoded)
            i = semi + 1
        } else {
            tb.append(ch)
            i++
        }
    }
    return tb.toString()
}

private fun codePointToString(codePoint: Int): String? {
    if (codePoint !in 1..0x10FFFF) return null
    if (codePoint in 0xD800..0xDFFF) return null
    return String(Character.toChars(codePoint))
}

private fun decodeAttr(value: String): String = decodeHtmlEntities(value).trim()

private fun isHtmlBlockBoundaryTag(name: String): Boolean = name in setOf(
    "p", "div", "section", "article", "center", "blockquote", "details", "summary",
    "ul", "ol", "li", "table", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6", "pre",
)

/**
 * Parses markdown + inline HTML into styled spans. Handles malformed/unclosed tags gracefully in O(n).
 * No raw HTML tag source is emitted; style/script bodies are stripped.
 */
internal fun parseInlineRichSpans(text: String): List<InlineHtmlSpan> {
    if (text.isEmpty()) return emptyList()
    val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
    val spans = mutableListOf<InlineHtmlSpan>()
    val htmlStack = mutableListOf<HtmlStyleFrame>()
    var mdBold = false
    var mdItalic = false
    var rubyCapture: RubyCapture? = null
    val buffer = StringBuilder()
    var currentRuby: RubyCapture? = null

    fun effectiveStyle(): InlineHtmlStyle {
        var bold = mdBold
        var italic = mdItalic
        var underline = false
        var lineThrough = false
        var monospace = false
        var color: Long? = null
        var background: Long? = null
        var scale = 1f
        var baseline = 0
        var href: String? = null
        var imageSrc: String? = null
        htmlStack.forEach { frame ->
            frame.bold?.let { bold = it }
            frame.italic?.let { italic = it }
            frame.underline?.let { underline = it }
            frame.lineThrough?.let { lineThrough = it }
            frame.monospace?.let { monospace = it }
            frame.colorArgb?.let { color = it }
            frame.backgroundArgb?.let { background = it }
            frame.fontSizeScale?.let { scale *= it }
            frame.baseline?.let { baseline = it }
            frame.href?.let { href = it }
            frame.imageSrc?.let { imageSrc = it }
        }
        return InlineHtmlStyle(
            bold = bold, italic = italic, underline = underline, lineThrough = lineThrough,
            monospace = monospace, colorArgb = color, backgroundArgb = background,
            fontSizeScale = scale.coerceIn(0.5f, 2.5f), baseline = baseline, href = href, imageSrc = imageSrc,
        )
    }

    fun appendText(rawText: String, styleOverride: InlineHtmlStyle? = null) {
        if (rawText.isEmpty()) return
        val decoded = decodeHtmlEntities(rawText)
        val capture = rubyCapture
        if (capture != null) {
            if (capture.inAnnotation) capture.annotation.append(decoded) else capture.base.append(decoded)
            return
        }
        val style = styleOverride ?: effectiveStyle()
        val last = spans.lastOrNull()
        if (last != null && last.rubyText == null && last.style == style) {
            spans[spans.lastIndex] = last.copy(text = last.text + decoded)
        } else {
            spans += InlineHtmlSpan(decoded, style)
        }
    }

    fun flushBuffer() {
        if (buffer.isEmpty()) return
        val rawText = buffer.toString()
        buffer.clear()
        appendText(rawText)
    }

    fun findMatchingStyleFrame(name: String): Int {
        for (idx in htmlStack.lastIndex downTo 0) {
            if (htmlStack[idx].name == name) return idx
        }
        return -1
    }

    fun popMatching(name: String, appendQuote: Boolean = false): Boolean {
        val idx = findMatchingStyleFrame(name)
        if (idx < 0) return false
        while (htmlStack.size > idx) htmlStack.removeAt(htmlStack.lastIndex)
        if (appendQuote) appendText("”")
        return true
    }

    fun pushFrame(frame: HtmlStyleFrame) {
        htmlStack += frame
    }

    fun skipRawElement(name: String, from: Int): Int {
        val needle = "</$name"
        var search = from
        while (search < normalized.length) {
            val idx = normalized.indexOf(needle, search, ignoreCase = true)
            if (idx < 0) return normalized.length
            val after = idx + needle.length
            if (after >= normalized.length || normalized[after].isWhitespace() || normalized[after] == '>') {
                val close = scanHtmlTagAt(normalized, idx)
                if (close != null && close.closing && close.name == name) return close.endExclusive
            }
            search = idx + 2
        }
        return normalized.length
    }

    val n = normalized.length
    var i = 0
    while (i < n) {
        val ch = normalized[i]
        if (ch == '\\' && i + 1 < n) {
            buffer.append(normalized[i + 1])
            i += 2
            continue
        }
        if (ch == '`') {
            val end = normalized.indexOf('`', i + 1)
            if (end > i) {
                flushBuffer()
                if (rubyCapture == null) {
                    // Preserve the existing inline-code spacing convention while rendering monospace.
                    val style = effectiveStyle().copy(monospace = true)
                    spans += InlineHtmlSpan(" " + decodeHtmlEntities(normalized.substring(i + 1, end)) + " ", style)
                } else {
                    appendText(normalized.substring(i + 1, end))
                }
                i = end + 1
            } else {
                buffer.append(ch)
                i++
            }
            continue
        }
        if (ch == '*' && rubyCapture == null) {
            if (normalized.startsWith("**", i)) {
                if (mdBold) {
                    flushBuffer()
                    mdBold = false
                    i += 2
                } else {
                    val end = normalized.indexOf("**", i + 2)
                    if (end > i + 2) {
                        flushBuffer()
                        mdBold = true
                        i += 2
                    } else {
                        buffer.append("**")
                        i += 2
                    }
                }
                continue
            }
            if (mdItalic) {
                flushBuffer()
                mdItalic = false
                i++
            } else {
                val end = normalized.indexOf('*', i + 1)
                if (end > i + 1) {
                    flushBuffer()
                    mdItalic = true
                    i++
                } else {
                    buffer.append(ch)
                    i++
                }
            }
            continue
        }
        if (ch != '<') {
            buffer.append(ch)
            i++
            continue
        }
        if (normalized.startsWith("<!--", i)) {
            val end = normalized.indexOf("-->", i + 4)
            if (end >= 0) {
                flushBuffer()
                i = end + 3
                continue
            }
            buffer.append(ch)
            i++
            continue
        }
        val tag = scanHtmlTagAt(normalized, i)
        if (tag == null) {
            val incomplete = incompleteBlockTagStart(normalized, i)
            if (incomplete != null) {
                // Incomplete trailing block tag in a streamed paragraph: drop the partial tag instead of flashing source.
                flushBuffer()
                i = n
                continue
            }
            var probe = i + 1
            if (probe < n && normalized[probe] == '/') probe++
            if (probe < n && normalized[probe].isLetter()) {
                val nextLt = normalized.indexOf('<', i + 1).let { if (it < 0) n else it }
                val nextGt = normalized.indexOf('>', i + 1).let { if (it < 0) n else it }
                if (nextGt >= n || nextGt > nextLt) {
                    // Partial inline tag such as "<b" or "<span style=" while streaming: strip it.
                    flushBuffer()
                    i = nextLt
                    continue
                }
            }
            buffer.append(ch)
            i++
            continue
        }
        flushBuffer()
        val name = tag.name
        if (name == "!doctype") {
            i = tag.endExclusive
            continue
        }
        // Raw style/script contents are never shown as prose.
        if (!tag.closing && !tag.selfClosing && name in RAW_TEXT_HTML_TAGS) {
            val capture = rubyCapture
            if (capture != null) {
                // Inline style/script inside ruby is dropped too.
                i = skipRawElement(name, tag.endExclusive)
                continue
            }
            i = skipRawElement(name, tag.endExclusive)
            continue
        }
        if (tag.closing) {
            if (name == "ruby") {
                val capture = rubyCapture
                if (capture != null) {
                    rubyCapture = null
                    val base = capture.base.toString()
                    val annotation = capture.annotation.toString().trim()
                    if (base.isNotEmpty() || annotation.isNotEmpty()) {
                        val lastIdx = spans.lastIndex
                        if (base.isEmpty() && annotation.isEmpty()) {
                            // nothing
                        } else if (lastIdx >= 0 && spans[lastIdx].rubyText == null && spans[lastIdx].style == capture.style && spans[lastIdx].text == base && base.isNotEmpty() && annotation.isEmpty()) {
                            // already emitted identical base, no ruby
                        } else {
                            spans += InlineHtmlSpan(base.ifEmpty { annotation }, capture.style, annotation.ifEmpty { null })
                        }
                    }
                    currentRuby = null
                }
                i = tag.endExclusive
                continue
            }
            if (name == "rt") {
                rubyCapture?.inAnnotation = false
                i = tag.endExclusive
                continue
            }
            if (rubyCapture != null) {
                // Tags inside ruby base/annotation are stripped; text continues to be captured.
                i = tag.endExclusive
                continue
            }
            when (name) {
                "q" -> popMatching("q", appendQuote = true)
                "br" -> appendText("\n")
                "hr" -> appendText("\n────────\n")
                "details", "summary", "p", "div", "section", "article", "center", "blockquote", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6" ->
                    popMatching(name)
                "span", "font", "b", "strong", "i", "em", "u", "ins", "s", "del", "strike", "code", "kbd", "tt", "small", "sub", "sup", "mark", "a", "ruby" ->
                    popMatching(name)
                else -> Unit
            }
            i = tag.endExclusive
            continue
        }
        // Opening tag.
        if (rubyCapture != null) {
            if (name == "rt") {
                rubyCapture.inAnnotation = true
                i = tag.endExclusive
                continue
            }
            if (name == "br") {
                appendText("\n")
            } else if (name == "ruby") {
                // Nested ruby is flattened into the active capture.
            }
            i = tag.endExclusive
            continue
        }
        when (name) {
            "br" -> appendText("\n")
            "hr" -> appendText("\n────────\n")
            "img" -> {
                val src = tag.attrs["src"]?.let(::decodeAttr).orEmpty()
                val alt = tag.attrs["alt"]?.let(::decodeAttr).orEmpty()
                val style = effectiveStyle().copy(imageSrc = src.ifEmpty { null })
                if (style != InlineHtmlStyle()) {
                    val last = spans.lastOrNull()
                    val placeholder = alt.ifBlank { "[图片]" }
                    spans += InlineHtmlSpan(placeholder, style)
                } else {
                    spans += InlineHtmlSpan(alt.ifBlank { "[图片]" }, InlineHtmlStyle(imageSrc = src.ifEmpty { null }))
                }
            }
            "wbr" -> Unit
            "meta", "link", "base", "input", "source", "track", "col", "area", "embed", "param" -> Unit
            "b", "strong" -> pushFrame(HtmlStyleFrame(name, bold = true))
            "i", "em" -> pushFrame(HtmlStyleFrame(name, italic = true))
            "u", "ins" -> pushFrame(HtmlStyleFrame(name, underline = true))
            "s", "del", "strike" -> pushFrame(HtmlStyleFrame(name, lineThrough = true))
            "code", "kbd", "tt" -> pushFrame(HtmlStyleFrame(name, monospace = true))
            "small" -> pushFrame(HtmlStyleFrame(name, fontSizeScale = 0.85f))
            "sub" -> pushFrame(HtmlStyleFrame(name, fontSizeScale = 0.78f, baseline = -1))
            "sup" -> pushFrame(HtmlStyleFrame(name, fontSizeScale = 0.78f, baseline = 1))
            "mark" -> pushFrame(HtmlStyleFrame(name, backgroundArgb = 0x66FFD54FL))
            "span" -> pushFrame(styleFrameFromStyleAttr(name, tag.attrs["style"]?.let(::decodeAttr).orEmpty()))
            "font" -> {
                val color = tag.attrs["color"]?.let(::decodeAttr)?.let { parseCssColorArgb(it) }
                val frame = HtmlStyleFrame(name, colorArgb = color)
                pushFrame(frame)
            }
            "q" -> {
                pushFrame(HtmlStyleFrame(name))
                appendText("“")
            }
            "a" -> pushFrame(HtmlStyleFrame(name, href = tag.attrs["href"]?.let(::decodeAttr), underline = true))
            "ruby" -> {
                val style = effectiveStyle()
                rubyCapture = RubyCapture(style = style)
                currentRuby = rubyCapture
            }
            "rt" -> {
                // Stray <rt> outside ruby is ignored.
            }
            "details", "summary", "p", "div", "section", "article", "center", "blockquote", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "pre" -> {
                pushFrame(HtmlStyleFrame(name, bold = if (name == "summary") true else null))
                if (buffer.isNotEmpty() && !buffer.endsWith('\n')) appendText("\n")
                else if (spans.isNotEmpty() && !spans.last().text.endsWith('\n')) appendText("\n")
            }
            else -> {
                // Unknown tags are stripped without showing source; their contents remain visible.
            }
        }
        i = tag.endExclusive
    }
    flushBuffer()
    val leftoverRuby = rubyCapture
    if (leftoverRuby != null) {
        val base = leftoverRuby.base.toString()
        val annotation = leftoverRuby.annotation.toString().trim()
        if (base.isNotEmpty() || annotation.isNotEmpty()) {
            spans += InlineHtmlSpan(base.ifEmpty { annotation }, leftoverRuby.style, annotation.ifEmpty { null })
        }
        rubyCapture = null
    }
    // Merge adjacent identical spans for compact rendering.
    val merged = mutableListOf<InlineHtmlSpan>()
    spans.forEach { span ->
        val last = merged.lastOrNull()
        if (last != null && last.rubyText == null && span.rubyText == null && last.style == span.style) {
            merged[merged.lastIndex] = last.copy(text = last.text + span.text)
        } else if (span.text.isNotEmpty()) {
            merged += span
        }
    }
    return merged
}
