package com.stmini.app.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenChip
import com.stmini.core.engine.tools.BaiBaiPenService
import com.stmini.core.model.DomainResult
import com.stmini.core.model.PenDiffKind
import com.stmini.core.model.PenDiffSegment
import com.stmini.core.model.PenPresetInstruction
import com.stmini.core.model.PenRewriteRequest
import com.stmini.core.model.PenSelectionRange
import kotlinx.coroutines.launch

/**
 * 柏宝砚：AI 局部批注改写对话框。
 * 轻量宿主 [BaiBaiPenHost] 供 ChatScreen 挂载；penService 由容器组装后传入。
 */
class BaiBaiPenHost {
    var pending by mutableStateOf<PendingPenRequest?>(null)
        private set

    fun open(chatId: String, messageId: String, fullText: String) {
        pending = PendingPenRequest(chatId, messageId, fullText)
    }

    fun close() {
        pending = null
    }
}

data class PendingPenRequest(
    val chatId: String,
    val messageId: String,
    val fullText: String,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BaiBaiPenDialog(
    chatId: String,
    messageId: String,
    fullText: String,
    penService: BaiBaiPenService,
    customPresets: List<PenPresetInstruction> = emptyList(),
    onApplyNewText: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()

    var selectionStart by remember(fullText) { mutableStateOf(0) }
    var selectionEnd by remember(fullText) { mutableStateOf(fullText.length) }
    var customInstruction by remember { mutableStateOf("") }
    var activePreset by remember { mutableStateOf<PenPresetInstruction?>(null) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var diffSegments by remember { mutableStateOf<List<PenDiffSegment>?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }

    val validSelection = selectionStart >= 0 && selectionEnd > selectionStart && selectionEnd <= fullText.length

    fun effectiveInstruction(): String =
        customInstruction.trim().ifEmpty { activePreset?.instruction.orEmpty() }

    fun runRewrite() {
        if (!validSelection || running) return
        val instruction = effectiveInstruction()
        if (instruction.isEmpty()) {
            statusText = "请先选择一个快捷批注或输入自定义指令"
            return
        }
        running = true
        statusText = null
        scope.launch {
            val request = PenRewriteRequest(
                chatId = chatId,
                messageId = messageId,
                fullText = fullText,
                selection = PenSelectionRange(selectionStart, selectionEnd),
                instruction = instruction,
            )
            when (val r = penService.rewrite(request)) {
                is DomainResult.Err -> {
                    statusText = r.error.message
                    running = false
                }
                is DomainResult.Ok -> {
                    resultText = r.value.updatedFullText.substring(
                        r.value.rewrittenSelection.startIndex,
                        r.value.rewrittenSelection.endIndex,
                    )
                    diffSegments = r.value.diffSegments
                    running = false
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("柏宝砚 · 局部批注改写", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                statusText?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = palette.danger) }

                // 选区控制：起止滑块 + 段落快选
                Text("选择改写范围", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    EditorialTextField(
                        selectionStart.toString(),
                        { v -> v.toIntOrNull()?.let { selectionStart = it.coerceIn(0, fullText.length) } },
                        label = "起始",
                        modifier = Modifier.weight(1f),
                    )
                    EditorialTextField(
                        selectionEnd.toString(),
                        { v -> v.toIntOrNull()?.let { selectionEnd = it.coerceIn(selectionStart + 1, fullText.length) } },
                        label = "结束",
                        modifier = Modifier.weight(1f),
                    )
                }

                // 段落快选 chips
                val paragraphs = remember(fullText) { paragraphSpans(fullText) }
                if (paragraphs.isNotEmpty()) {
                    Text("按段落快选", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                    androidx.compose.foundation.layout.FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        paragraphs.forEachIndexed { idx, span ->
                            val selected = selectionStart == span.first && selectionEnd == span.second
                            SunkenChip(
                                text = "第${idx + 1}段",
                                selected = selected,
                                onClick = { selectionStart = span.first; selectionEnd = span.second },
                            )
                        }
                    }
                }

                // 当前选区预览
                Text(
                    "当前选区：" + fullText.substring(
                        selectionStart.coerceIn(0, fullText.length),
                        selectionEnd.coerceIn(selectionStart.coerceAtMost(fullText.length), fullText.length),
                    ).take(80) + if (selectionEnd - selectionStart > 80) "…" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.tertiary,
                )

                // 快捷批注 chips
                Text("快捷批注", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    (PenPresetInstruction.DEFAULTS + customPresets).forEach { preset ->
                        SunkenChip(
                            text = preset.label,
                            selected = activePreset?.id == preset.id,
                            onClick = {
                                activePreset = if (activePreset?.id == preset.id) null else preset
                            },
                        )
                    }
                }

                EditorialTextField(
                    customInstruction,
                    { customInstruction = it },
                    label = "自定义批注（可选，优先于快捷批注）",
                    placeholder = "例如：把心理描写改成动作描写",
                    singleLine = false,
                    minLines = 2,
                    maxLines = 4,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryOutlineButton("生成改写", onClick = ::runRewrite, enabled = validSelection && !running)
                    if (diffSegments != null) {
                        SecondaryOutlineButton("重试", onClick = ::runRewrite, enabled = !running)
                    }
                }

                // Diff 预览
                diffSegments?.let { segments ->
                    Text("改写预览", style = MaterialTheme.typography.titleSmall, color = palette.ink)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surfaceSunk)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        segments.forEach { seg ->
                            when (seg.kind) {
                                PenDiffKind.UNCHANGED -> Text(
                                    seg.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.secondary,
                                )
                                PenDiffKind.REMOVED -> Text(
                                    seg.text,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        color = palette.danger,
                                        textDecoration = TextDecoration.LineThrough,
                                    ),
                                )
                                PenDiffKind.ADDED -> Text(
                                    seg.text,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        color = palette.success,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    resultText?.let { newText ->
                        // 一步应用：将改写后的选区替换回全文。
                        val before = fullText.substring(0, selectionStart)
                        val after = fullText.substring(selectionEnd.coerceIn(selectionStart, fullText.length))
                        onApplyNewText(before + newText + after)
                    }
                },
                enabled = resultText != null,
            ) { Text("应用替换", color = if (resultText != null) palette.ink else palette.tertiary, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = {
            TextButton(onClick = { if (!running) onDismiss() }) { Text("取消", color = palette.secondary) }
        },
    )
}

/** 段落 span 列表（非空段落），用于一键选取。 */
private fun paragraphSpans(text: String): List<Pair<Int, Int>> {
    val spans = mutableListOf<Pair<Int, Int>>()
    var start = 0
    while (start < text.length) {
        var end = text.indexOf('\n', start)
        if (end < 0) end = text.length
        if (end > start) spans += start to end
        start = end + 1
    }
    return spans
}
