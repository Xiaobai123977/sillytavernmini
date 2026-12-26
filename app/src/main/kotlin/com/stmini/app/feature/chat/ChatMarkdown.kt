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
import androidx.compose.ui.text.AnnotatedString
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
)

private val htmlTagInBlockRegex = Regex("""<\s*(?:!doctype|html|head|body|style|script|div|details|iframe|canvas|svg)\b""", RegexOption.IGNORE_CASE)
private val bareHtmlDocumentRegex = Regex("""<!doctype\s+html\b[\s\S]*?</html>|<html\b[\s\S]*?</html>""", RegexOption.IGNORE_CASE)
private val standaloneHtmlBlockRegex = Regex("""^\s*(?:<!doctype\s+html\b[\s\S]*?</html>|<(?:body|details|style|script|iframe|canvas|div)\b[\s\S]*?</(?:body|details|style|script|iframe|canvas|div)>)\s*$""", RegexOption.IGNORE_CASE)
private val openingFenceRegex = Regex("""^[ \t]*(`{3,})(.*)$""")
private val excessiveBlankLinesRegex = Regex("""\n{3,}""")

internal fun extractHtmlCardBlocks(body: String): ExtractedHtmlContent {
    if (body.isBlank()) return ExtractedHtmlContent("", emptyList())
    val normalized = body.replace("\r\n", "\n").replace("\r", "\n")
    val lines = normalized.split('\n')
    val htmlBlocks = mutableListOf<String>()
    val visibleParts = mutableListOf<String>()
    val proseBuffer = mutableListOf<String>()

    fun flushProseSegment() {
        if (proseBuffer.isEmpty()) return
        val segment = proseBuffer.joinToString("\n")
        proseBuffer.clear()
        val stripped = bareHtmlDocumentRegex.replace(segment) { match ->
            val rawHtml = match.value.trim()
            if (rawHtml.isNotEmpty()) htmlBlocks += rawHtml
            ""
        }
        if (stripped.trim().isNotEmpty() && standaloneHtmlBlockRegex.matches(stripped.trim())) {
            htmlBlocks += stripped.trim()
            visibleParts += ""
        } else {
            visibleParts += stripped
        }
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val openMatch = openingFenceRegex.matchEntire(line)
        if (openMatch == null) {
            proseBuffer += line
            i++
            continue
        }
        val fenceChars = openMatch.groupValues[1]
        val infoString = openMatch.groupValues[2].trim()
        val lang = infoString.substringBefore(' ').substringBefore('\t').lowercase()
        val closeRegex = Regex("""^[ \t]*`{${fenceChars.length},}[ \t]*$""")

        val codeLines = mutableListOf<String>()
        var j = i + 1
        var closed = false
        while (j < lines.size) {
            if (closeRegex.matches(lines[j])) {
                closed = true
                break
            }
            codeLines += lines[j]
            j++
        }

        val code = codeLines.joinToString("\n")
        val isHtmlFence = lang == "html" || lang == "htm" ||
            (lang.isEmpty() && htmlTagInBlockRegex.containsMatchIn(code))

        if (isHtmlFence && (closed || lang == "html" || lang == "htm")) {
            flushProseSegment()
            val cleanHtml = code.trim()
            if (cleanHtml.isNotEmpty()) htmlBlocks += cleanHtml
        } else {
            // Preserve non-HTML fenced code blocks untouched without running bare-HTML stripping inside them.
            flushProseSegment()
            val endIndex = if (closed) j else lines.lastIndex
            visibleParts += lines.subList(i, endIndex + 1).joinToString("\n")
        }
        i = if (closed) j + 1 else lines.size
    }
    flushProseSegment()

    val visibleMarkdown = visibleParts
        .joinToString("\n")
        .let { excessiveBlankLinesRegex.replace(it, "\n\n") }
        .trim()
    return ExtractedHtmlContent(visibleMarkdown = visibleMarkdown, htmlBlocks = htmlBlocks)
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

internal fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    if (raw.isBlank()) return emptyList()
    val lines = raw.lines()
    val blocks = mutableListOf<MdBlock>()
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
            line.isBlank() -> flushPara()
            else -> para += line
        }
        i++
    }
    flushPara()
    return blocks
}

private fun buildInlineMarkdown(
    text: String,
    codeBg: androidx.compose.ui.graphics.Color,
    codeFg: androidx.compose.ui.graphics.Color,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(text.substring(i + 2, end))
                    }
                    i = end + 2
                } else {
                    append(text[i]); i++
                }
            }
            text[i] == '*' && !text.startsWith("**", i) -> {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(text.substring(i + 1, end))
                    }
                    i = end + 1
                } else {
                    append(text[i]); i++
                }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBg,
                            color = codeFg,
                        ),
                    ) {
                        append(" ${text.substring(i + 1, end)} ")
                    }
                    i = end + 1
                } else {
                    append(text[i]); i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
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
