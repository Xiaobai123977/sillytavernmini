package com.stmini.app.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.engine.reasoning.ReasoningParser
import com.stmini.core.engine.reasoning.ReasoningTemplateCatalog
import com.stmini.core.model.ChatGenPreferences
import com.stmini.core.model.ChatMessage
import com.stmini.core.model.ReasoningTemplateConfig
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class ParsedVoiceMessage(
    val thinking: String,
    val body: String,
)

internal data class ExtractedHtmlContent(
    val visibleMarkdown: String,
    val htmlBlocks: List<String>,
    val segments: List<MixedContentSegment> = emptyList(),
) {
    val orderedSegments: List<MixedContentSegment>
        get() = segments.ifEmpty {
            buildList {
                if (visibleMarkdown.isNotBlank()) add(MixedContentSegment.Markdown(visibleMarkdown))
                htmlBlocks.forEach { html -> if (html.isNotBlank()) add(MixedContentSegment.Html(html)) }
            }
        }
}

internal fun extractHtmlCardBlocks(body: String): ExtractedHtmlContent {
    if (body.isBlank()) return ExtractedHtmlContent("", emptyList())
    return extractMixedHtmlContent(body)
}

internal fun containsCommunityHtmlCard(text: String): Boolean =
    extractHtmlCardBlocks(text).htmlBlocks.isNotEmpty()

/** Display/parse options for reasoning blocks, mirroring ChatGenPreferences fields. */
internal data class ReasoningDisplayOptions(
    val templateName: String = ReasoningTemplateCatalog.DEFAULT_TEMPLATE_NAME,
    val customTemplates: List<ReasoningTemplateConfig> = emptyList(),
    val autoParseReasoning: Boolean = true,
    val showReasoning: Boolean = true,
    val hideReasoning: Boolean = false,
) {
    val shouldDisplayReasoning: Boolean get() = showReasoning && !hideReasoning

    companion object {
        fun fromPreferences(prefs: ChatGenPreferences): ReasoningDisplayOptions = ReasoningDisplayOptions(
            templateName = prefs.reasoningTemplateName,
            customTemplates = prefs.customReasoningTemplates,
            autoParseReasoning = prefs.autoParseReasoning,
            showReasoning = prefs.showReasoning,
            hideReasoning = prefs.hideReasoning,
        )
    }
}

internal fun extractThinkingAndBody(
    message: ChatMessage,
    prefs: ChatGenPreferences,
): ParsedVoiceMessage = extractThinkingAndBody(message, ReasoningDisplayOptions.fromPreferences(prefs))

internal fun extractThinkingAndBody(
    message: ChatMessage,
    options: ReasoningDisplayOptions = ReasoningDisplayOptions(),
): ParsedVoiceMessage {
    val extraObj = message.extra.root as? JsonObject
    val extraThinking = (extraObj?.get("thinking") as? JsonPrimitive)?.contentOrNull
        ?.ifBlank { null }
        ?: (extraObj?.get("reasoning") as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
    val primaryTemplate = ReasoningTemplateCatalog.resolveByName(options.templateName, options.customTemplates)
    val extracted = mutableListOf<String>()
    var cleaned = message.text
    // Extract every complete reasoning block, guarding against pathological repeated delimiters.
    var guard = 0
    while (guard++ < 32) {
        val parsed = ReasoningParser.parseAuto(
            cleaned,
            template = primaryTemplate,
            customTemplates = options.customTemplates,
            autoParse = options.autoParseReasoning,
            strict = false,
        )
        if (!parsed.matched) break
        parsed.reasoning.takeIf(String::isNotBlank)?.let { extracted += it }
        if (parsed.content == cleaned) break
        cleaned = parsed.content
    }
    val open = ReasoningParser.parseStreamingAuto(
        cleaned,
        template = primaryTemplate,
        customTemplates = options.customTemplates,
        autoParse = options.autoParseReasoning,
        strict = false,
    )
    if (open.matched && open.isOpen) {
        open.reasoning.takeIf(String::isNotBlank)?.let { extracted += it }
        cleaned = open.content
    }
    val combinedThinking = buildList {
        if (!extraThinking.isNullOrBlank()) add(extraThinking.trim())
        extracted.forEach { if (it !in this) add(it) }
    }.joinToString("\n\n")
    return ParsedVoiceMessage(
        thinking = if (options.shouldDisplayReasoning) combinedThinking else "",
        body = cleaned.trim(),
    )
}

@Composable
internal fun CollapsibleThinkingBlock(
    thinking: String,
    defaultExpanded: Boolean = false,
    hidden: Boolean = false,
) {
    if (hidden || thinking.isBlank()) return
    val palette = StminiThemeTokens.palette
    var expanded by remember(thinking.hashCode()) { mutableStateOf(defaultExpanded) }
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Box(
            modifier = Modifier
                .clip(StminiShapes.Pill)
                .background(palette.surfaceSunk)
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            Text(
                if (expanded) "收起思考过程" else "思考过程 · ${thinking.length} 字",
                style = MaterialTheme.typography.labelMedium,
                color = palette.secondary,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(StminiShapes.Medium)
                    .background(palette.surfaceSunk.copy(alpha = 0.7f))
                    .border(1.dp, palette.hairline, StminiShapes.Medium)
                    .padding(12.dp),
            ) {
                Text(
                    thinking,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.secondary,
                )
            }
        }
    }
}

internal sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class CodeBlock(val lang: String, val code: String) : MdBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock
    data class Details(val summary: String, val body: String, val open: Boolean = false) : MdBlock
    data class Centered(val text: String) : MdBlock
    data object Divider : MdBlock
}

private val tableSeparatorCellRegex = Regex("""^:?-{2,}:?$""")

private fun splitTableRow(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
    if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length - 1)
    return trimmed.split('|').map { it.trim() }
}

private fun isTableSeparatorLine(line: String): Boolean {
    val trimmed = line.trim()
    if (!trimmed.contains('|') && !trimmed.contains("---")) return false
    val cells = splitTableRow(trimmed)
    return cells.isNotEmpty() && cells.all { tableSeparatorCellRegex.matches(it) }
}

private const val MAX_NATIVE_HTML_DEPTH = 8

internal fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    if (raw.isBlank()) return emptyList()
    val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
    return parseMarkdownBlocksInternal(normalized, depth = 0)
}

private fun parseMarkdownBlocksInternal(normalized: String, depth: Int): List<MdBlock> {
    if (normalized.isBlank()) return emptyList()
    val blocks = mutableListOf<MdBlock>()
    val ranges = if (depth <= MAX_NATIVE_HTML_DEPTH) findTopLevelNativeHtmlBlocks(normalized) else emptyList()
    var cursor = 0
    ranges.forEach { range ->
        if (range.start > cursor) {
            parseRegularMarkdownChunk(normalized.substring(cursor, range.start), blocks)
        }
        val innerStart = range.openTagEnd.coerceIn(0, normalized.length)
        val innerEnd = range.closeTagStart.coerceIn(innerStart, normalized.length)
        val inner = normalized.substring(innerStart, innerEnd)
        when (range.tag) {
            "details" -> {
                val (summary, body) = splitDetailsContent(inner)
                if (depth < MAX_NATIVE_HTML_DEPTH) {
                    blocks += MdBlock.Details(summary = summary, body = body, open = range.open)
                } else {
                    val visible = listOf(summary, body).filter { it.isNotBlank() }.joinToString("\n\n")
                    if (visible.isNotBlank()) blocks += MdBlock.Paragraph(visible)
                }
            }
            "center" -> if (inner.isNotBlank()) blocks += MdBlock.Centered(inner.trim())
            "blockquote" -> if (inner.isNotBlank()) blocks += MdBlock.Quote(inner.trim())
        }
        cursor = range.endExclusive.coerceIn(cursor, normalized.length)
    }
    if (cursor < normalized.length) {
        parseRegularMarkdownChunk(normalized.substring(cursor), blocks)
    }
    return blocks
}

private fun parseRegularMarkdownChunk(raw: String, blocks: MutableList<MdBlock>) {
    if (raw.isBlank()) return
    val lines = raw.split('\n')
    var i = 0
    val para = mutableListOf<String>()
    fun flushPara() {
        if (para.isNotEmpty()) {
            blocks += MdBlock.Paragraph(para.joinToString("\n"))
            para.clear()
        }
    }
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("```") -> {
                flushPara()
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    codeLines += lines[i]
                    i++
                }
                blocks += MdBlock.CodeBlock(lang, codeLines.joinToString("\n"))
            }
            line.contains('|') && i + 1 < lines.size && isTableSeparatorLine(lines[i + 1]) -> {
                flushPara()
                val headers = splitTableRow(line)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                    val cells = splitTableRow(lines[i])
                    rows += if (cells.size < headers.size) {
                        cells + List(headers.size - cells.size) { "" }
                    } else {
                        cells.take(headers.size)
                    }
                    i++
                }
                blocks += MdBlock.Table(headers, rows)
                continue
            }
            trimmed.startsWith("#") -> {
                val hashes = trimmed.takeWhile { it == '#' }.length
                val rest = trimmed.drop(hashes)
                if (hashes in 1..6 && rest.startsWith(" ")) {
                    flushPara()
                    blocks += MdBlock.Heading(hashes, rest.trim())
                } else {
                    para += line
                }
            }
            trimmed.startsWith(">") -> {
                flushPara()
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    quoteLines += lines[i].trimStart().removePrefix(">").trimStart()
                    i++
                }
                blocks += MdBlock.Quote(quoteLines.joinToString("\n"))
                continue
            }
            isStandaloneHrLine(trimmed.trimEnd()) -> {
                flushPara()
                blocks += MdBlock.Divider
            }
            line.isBlank() -> flushPara()
            else -> para += line
        }
        i++
    }
    flushPara()
}

private fun isStandaloneHrLine(line: String): Boolean {
    if (!line.startsWith("<hr", ignoreCase = true)) return false
    if (line.length <= 3) return false
    val next = line[3]
    if (!next.isWhitespace() && next != '>' && next != '/') return false
    val tag = scanHtmlTagAt(line, 0) ?: return false
    return !tag.closing && tag.name == "hr" && tag.endExclusive == line.length
}

internal fun buildInlineMarkdown(
    text: String,
    codeBg: Color,
    codeFg: Color,
): AnnotatedString = buildAnnotatedString {
    val spans = parseInlineRichSpans(text)
    spans.forEach { span ->
        if (span.text.isEmpty()) return@forEach
        val st = span.style
        val decorations = buildList {
            if (st.underline) add(TextDecoration.Underline)
            if (st.lineThrough) add(TextDecoration.LineThrough)
        }
        val baseStyle = SpanStyle(
            color = when {
                st.colorArgb != null -> Color(st.colorArgb)
                st.monospace -> codeFg
                else -> Color.Unspecified
            },
            background = when {
                st.backgroundArgb != null -> Color(st.backgroundArgb)
                st.monospace -> codeBg
                else -> Color.Unspecified
            },
            fontWeight = if (st.bold) FontWeight.Bold else null,
            fontStyle = if (st.italic) FontStyle.Italic else null,
            textDecoration = when {
                decorations.isEmpty() -> null
                decorations.size == 1 -> decorations[0]
                else -> TextDecoration.combine(decorations)
            },
            fontFamily = if (st.monospace) FontFamily.Monospace else null,
        )
        val style = if (st.fontSizeScale != 1f) baseStyle.copy(fontSize = (14f * st.fontSizeScale).sp) else baseStyle
        val ruby = span.rubyText
        if (!ruby.isNullOrEmpty()) {
            withStyle(style) { append(span.text) }
            withStyle(style.copy(fontSize = (10f * st.fontSizeScale).sp)) { append("(" + ruby + ")") }
        } else {
            withStyle(style) { append(span.text) }
        }
    }
}

@Composable
internal fun EditorialMarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    collapseAllCodeBlocks: Boolean = false,
) {
    val palette = StminiThemeTokens.palette
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val voice = StminiThemeTokens.voiceStyle
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Details -> {
                    var expanded by remember(block.summary, block.body, block.open) { mutableStateOf(block.open) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Medium)
                            .background(palette.surfaceSunk.copy(alpha = 0.55f))
                            .border(1.dp, palette.hairline, StminiShapes.Medium),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expanded = !expanded }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (expanded) "▾" else "▸",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.secondary,
                            )
                            Text(
                                buildInlineMarkdown(block.summary.ifBlank { "详情" }, palette.surfaceSunk, palette.ink),
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontFamily = voice.fontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = palette.ink,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (expanded) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (block.body.isNotBlank()) {
                                    EditorialMarkdownText(
                                        markdown = block.body,
                                        collapseAllCodeBlocks = collapseAllCodeBlocks,
                                    )
                                } else {
                                    Text(
                                        "（无内容）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.tertiary,
                                    )
                                }
                            }
                        }
                    }
                }
                is MdBlock.Centered -> {
                    Text(
                        buildInlineMarkdown(block.text, palette.surfaceSunk, palette.ink),
                        modifier = Modifier.fillMaxWidth(),
                        style = voice,
                        color = palette.ink,
                        textAlign = TextAlign.Center,
                    )
                }
                is MdBlock.Divider -> {
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                    }
                }
                is MdBlock.Heading -> {
                    val headingStyle = when (block.level) {
                        1, 2 -> MaterialTheme.typography.headlineSmall
                        else -> MaterialTheme.typography.titleMedium
                    }
                    Text(
                        buildInlineMarkdown(block.text, palette.surfaceSunk, palette.ink),
                        style = headingStyle.copy(fontFamily = voice.fontFamily, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
                }
                is MdBlock.Table -> {
                    val colCount = block.headers.size.coerceAtLeast(1)
                    val colWidths = remember(block.headers, block.rows) {
                        List(colCount) { col ->
                            val maxLen = maxOf(
                                block.headers.getOrNull(col)?.length ?: 0,
                                block.rows.maxOfOrNull { it.getOrNull(col)?.length ?: 0 } ?: 0,
                            )
                            (maxLen * 14 + 24).coerceIn(72, 240).dp
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Medium)
                            .background(palette.surface)
                            .border(1.dp, palette.hairline, StminiShapes.Medium)
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        Column(modifier = Modifier.width(IntrinsicSize.Max)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min)
                                    .background(palette.surfaceSunk),
                            ) {
                                block.headers.forEachIndexed { colIdx, header ->
                                    Box(
                                        modifier = Modifier
                                            .width(colWidths[colIdx])
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        contentAlignment = Alignment.CenterStart,
                                    ) {
                                        Text(
                                            buildInlineMarkdown(header, palette.canvas, palette.ink),
                                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                        )
                                    }
                                    if (colIdx < block.headers.lastIndex) {
                                        Box(
                                            Modifier
                                                .width(1.dp)
                                                .fillMaxHeight()
                                                .background(palette.hairline),
                                        )
                                    }
                                }
                            }
                            block.rows.forEachIndexed { rowIdx, rowCells ->
                                Box(Modifier.fillMaxWidth().height(1.dp).background(palette.hairline))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min)
                                        .background(if (rowIdx % 2 == 1) palette.surfaceSunk.copy(alpha = 0.4f) else palette.surface),
                                ) {
                                    rowCells.forEachIndexed { colIdx, cell ->
                                        Box(
                                            modifier = Modifier
                                                .width(colWidths.getOrElse(colIdx) { 96.dp })
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            Text(
                                                buildInlineMarkdown(cell, palette.surfaceSunk, palette.ink),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = palette.ink,
                                            )
                                        }
                                        if (colIdx < rowCells.lastIndex) {
                                            Box(
                                                Modifier
                                                    .width(1.dp)
                                                    .fillMaxHeight()
                                                    .background(palette.hairline),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                is MdBlock.Paragraph -> {
                    Text(
                        buildInlineMarkdown(block.text, palette.surfaceSunk, palette.ink),
                        style = voice,
                        color = palette.ink,
                    )
                }
                is MdBlock.Quote -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .width(2.dp)
                                .heightIn(min = 24.dp)
                                .background(palette.hairline),
                        )
                        Text(
                            buildInlineMarkdown(block.text, palette.surfaceSunk, palette.ink),
                            style = voice.copy(fontStyle = FontStyle.Italic),
                            color = palette.secondary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is MdBlock.CodeBlock -> {
                    var expanded by remember(block.code.hashCode(), collapseAllCodeBlocks) {
                        mutableStateOf(!collapseAllCodeBlocks)
                    }
                    if (!expanded) {
                        Box(
                            modifier = Modifier
                                .clip(StminiShapes.Pill)
                                .background(palette.surfaceSunk)
                                .border(1.dp, palette.hairline, StminiShapes.Pill)
                                .clickable { expanded = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                "展开代码块${if (block.lang.isNotBlank()) " · ${block.lang}" else ""}（${block.code.lines().size} 行）",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.secondary,
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(StminiShapes.Small)
                                .background(palette.surfaceSunk)
                                .border(1.dp, palette.hairline, StminiShapes.Small)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(block.lang.ifBlank { "代码" }, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                                if (collapseAllCodeBlocks) {
                                    Text(
                                        "收起",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.secondary,
                                        modifier = Modifier.clickable { expanded = false },
                                    )
                                }
                            }
                            Text(
                                block.code,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = palette.ink,
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                            )
                        }
                    }
                }
            }
        }
    }
}
