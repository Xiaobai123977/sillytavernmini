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
import androidx.compose.ui.unit.sp
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.model.ChatMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class ParsedVoiceMessage(
    val thinking: String,
    val body: String,
)

private val thinkTagRegex = Regex("""<think>([\s\S]*?)</think>""", RegexOption.IGNORE_CASE)
private val openThinkTagRegex = Regex("""<think>([\s\S]*)$""", RegexOption.IGNORE_CASE)
private val htmlCardRegex = Regex("""<\s*(html|script|style|div|iframe|!doctype)\b""", RegexOption.IGNORE_CASE)

internal fun containsCommunityHtmlCard(text: String): Boolean = htmlCardRegex.containsMatchIn(text)

internal fun extractThinkingAndBody(message: ChatMessage): ParsedVoiceMessage {
    val extraObj = message.extra.root as? JsonObject
    val extraThinking = (extraObj?.get("thinking") as? JsonPrimitive)?.contentOrNull
        ?.ifBlank { null }
        ?: (extraObj?.get("reasoning") as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
    val extracted = mutableListOf<String>()
    var cleaned = message.text
    thinkTagRegex.findAll(cleaned).forEach { m ->
        m.groupValues.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)?.let { extracted += it }
    }
    cleaned = thinkTagRegex.replace(cleaned, "")
    val openMatch = openThinkTagRegex.find(cleaned)
    if (openMatch != null) {
        openMatch.groupValues.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)?.let { extracted += it }
        cleaned = cleaned.substring(0, openMatch.range.first)
    }
    val combinedThinking = buildList {
        if (!extraThinking.isNullOrBlank()) add(extraThinking.trim())
        extracted.forEach { if (it !in this) add(it) }
    }.joinToString("\n\n")
    return ParsedVoiceMessage(combinedThinking, cleaned.trim())
}

@Composable
internal fun CollapsibleThinkingBlock(
    thinking: String,
    defaultExpanded: Boolean = false,
) {
    if (thinking.isBlank()) return
    val palette = StminiThemeTokens.palette
    var expanded by remember(thinking.hashCode()) { mutableStateOf(defaultExpanded) }
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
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
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surfaceSunk.copy(alpha = 0.7f))
                    .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
                    .padding(12.dp),
            ) {
                Text(
                    thinking,
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                    color = palette.secondary,
                )
            }
        }
    }
}

private sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class CodeBlock(val lang: String, val code: String) : MdBlock
}

private fun parseMarkdownBlocks(raw: String): List<MdBlock> {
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
                            fontSize = 14.sp,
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
) {
    val palette = StminiThemeTokens.palette
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val voice = StminiThemeTokens.voiceStyle
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val size = when (block.level) {
                        1 -> 22.sp
                        2 -> 20.sp
                        else -> 18.sp
                    }
                    Text(
                        buildInlineMarkdown(block.text, palette.surfaceSunk, palette.ink),
                        style = voice.copy(fontSize = size, lineHeight = (size.value * 1.4f).sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                    )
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
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.surfaceSunk)
                            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (block.lang.isNotBlank()) {
                            Text(block.lang, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                        }
                        Text(
                            block.code,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 19.sp,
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
