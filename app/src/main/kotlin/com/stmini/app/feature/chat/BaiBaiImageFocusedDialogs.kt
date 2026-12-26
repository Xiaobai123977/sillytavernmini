package com.stmini.app.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.di.StminiAppContainer
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.EditorialCard
import com.stmini.app.ui.EditorialSwitchRow
import com.stmini.app.ui.EditorialTextField
import com.stmini.app.ui.HairlineDivider
import com.stmini.app.ui.SecondaryOutlineButton
import com.stmini.app.ui.SunkenChip
import com.stmini.core.engine.image.BaiBaiImageParityHelpers
import com.stmini.core.model.ChatId
import com.stmini.core.model.ComicItem
import com.stmini.core.model.ComicLayout
import com.stmini.core.model.DomainResult
import com.stmini.core.model.FloorImageRecord
import com.stmini.core.model.MessageId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Host bridge for mounting BaiBai focused-excerpt / MOSS dialogs from ChatScreen in one line:
 * `BaiBaiImageDialogsHost(container)` inside the chat root and
 * `BaiBaiImageHost.openFocusedExcerpt(chatId, message.id, message.text)` to open.
 */
object BaiBaiImageHost {
    private val _focusedRequest = MutableStateFlow<FocusedExcerptRequest?>(null)
    val focusedRequest: StateFlow<FocusedExcerptRequest?> = _focusedRequest

    private val _comicRecordId = MutableStateFlow<String?>(null)
    val comicRecordId: StateFlow<String?> = _comicRecordId

    fun openFocusedExcerpt(
        chatId: ChatId,
        messageId: MessageId,
        messageText: String,
        initialExcerpt: String = "",
    ) {
        _focusedRequest.value = FocusedExcerptRequest(chatId, messageId, messageText, initialExcerpt)
    }

    fun openComicEditor(recordId: String) {
        _comicRecordId.value = recordId
    }

    fun dismissFocused() { _focusedRequest.value = null }
    fun dismissComic() { _comicRecordId.value = null }
}

data class FocusedExcerptRequest(
    val chatId: ChatId,
    val messageId: MessageId,
    val messageText: String,
    val initialExcerpt: String = "",
)

@Composable
fun BaiBaiImageDialogsHost(
    container: StminiAppContainer,
    onMessage: (String, Boolean) -> Unit = { _, _ -> },
) {
    val focused by BaiBaiImageHost.focusedRequest.collectAsState()
    val comicRecordId by BaiBaiImageHost.comicRecordId.collectAsState()
    val floorImages by container.imageGenFacade.floorImages.collectAsState()

    focused?.let { req ->
        FocusedExcerptImageDialog(
            container = container,
            chatId = req.chatId,
            messageId = req.messageId,
            messageText = req.messageText,
            initialExcerpt = req.initialExcerpt,
            onDismiss = { BaiBaiImageHost.dismissFocused() },
            onMessage = onMessage,
        )
    }
    comicRecordId?.let { recordId ->
        val record = floorImages.values.flatten().firstOrNull { it.id == recordId }
        if (record != null) {
            MossComicLayoutDialog(
                container = container,
                record = record,
                onDismiss = { BaiBaiImageHost.dismissComic() },
                onMessage = onMessage,
            )
        } else {
            BaiBaiImageHost.dismissComic()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FocusedExcerptImageDialog(
    container: StminiAppContainer,
    chatId: ChatId,
    messageId: MessageId,
    messageText: String,
    initialExcerpt: String = "",
    onDismiss: () -> Unit,
    onMessage: (String, Boolean) -> Unit = { _, _ -> },
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val paragraphs = remember(messageText) {
        messageText.split(Regex("[\\r\\n]{2,}")).map { it.trim() }.filter(String::isNotEmpty).take(12)
    }
    val fallbackInitial = remember(messageText, initialExcerpt) {
        initialExcerpt.ifBlank {
            val first = paragraphs.firstOrNull().orEmpty()
            if (first.isNotBlank()) first else messageText.take(400)
        }
    }
    var excerpt by remember(chatId, messageId) { mutableStateOf(fallbackInitial) }
    var styleNote by remember(chatId, messageId) { mutableStateOf("") }
    var useMoss by remember(chatId, messageId) { mutableStateOf(false) }
    var mossRows by remember { mutableIntStateOf(2) }
    var mossCols by remember { mutableIntStateOf(2) }
    var planning by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!planning) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("片段精准配图", style = MaterialTheme.typography.titleLarge, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("点击段落填入专注片段，或直接编辑下方文本；AI 只画该片段并参考前后剧情。", style = MaterialTheme.typography.bodySmall, color = palette.secondary)
                if (paragraphs.size > 1) {
                    Text("快速选择段落：", style = MaterialTheme.typography.labelMedium, color = palette.tertiary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        paragraphs.take(8).forEachIndexed { idx, text ->
                            SunkenChip("段落${idx + 1}", selected = false, onClick = { excerpt = text })
                        }
                    }
                }
                EditorialTextField(
                    value = excerpt,
                    onValueChange = { excerpt = it.take(4000) },
                    label = "专注片段（选文/摘录）",
                    singleLine = false,
                    minLines = 3,
                    maxLines = 7,
                )
                EditorialTextField(
                    value = styleNote,
                    onValueChange = { styleNote = it.take(300) },
                    label = "画风 / 构图补充（可选）",
                    placeholder = "例如：电影感侧逆光、水彩质感、俯视镜头",
                    singleLine = false,
                    minLines = 1,
                    maxLines = 3,
                )
                EditorialSwitchRow("启用 MOSS 漫画分镜网格", useMoss, { useMoss = it })
                if (useMoss) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("网格：", style = MaterialTheme.typography.labelMedium, color = palette.secondary)
                        listOf(1 to 1, 1 to 2, 2 to 2, 2 to 3, 3 to 3).forEach { (r, c) ->
                            SunkenChip(
                                text = "${r}×${c}",
                                selected = mossRows == r && mossCols == c,
                                onClick = { mossRows = r; mossCols = c },
                            )
                        }
                    }
                    MossComicPreviewGrid(
                        layout = mossPreviewLayout(excerpt, mossRows, mossCols),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !planning && (excerpt.isNotBlank() || messageText.isNotBlank()),
                onClick = {
                    planning = true
                    scope.launch {
                        try {
                            val extra = buildString {
                                append(styleNote)
                                if (useMoss) {
                                    if (isNotEmpty()) append(" · ")
                                    append("请输出 MOSS comic 分镜（comic 字段含 summary 与 ${mossRows * mossCols} 个 items，label 用 panel，bbox 按 0-1000 yxyx）")
                                }
                            }
                            val planned = container.imageGenFacade.planFocusedExcerpt(
                                chatId = chatId,
                                messageId = messageId,
                                fullMessageText = messageText,
                                selectedExcerpt = excerpt.trim(),
                                extraHint = extra,
                            )
                            when (planned) {
                                is DomainResult.Err -> onMessage("片段规划失败：" + planned.error.message, true)
                                is DomainResult.Ok -> {
                                    val records = planned.value
                                    if (records.isEmpty()) onMessage("未规划出画面，可换一段更具体的描写", true)
                                    else {
                                        onMessage("已生成 ${records.size} 条配图计划，开始绘制", false)
                                        records.forEach { rec -> container.imageGenFacade.generate(rec.id) }
                                    }
                                    onDismiss()
                                }
                            }
                        } finally {
                            planning = false
                        }
                    }
                },
            ) { Text(if (planning) "规划中…" else "规划并出图", color = palette.ink) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !planning) { Text("取消", color = palette.secondary) }
        },
    )
}

private fun mossPreviewLayout(excerpt: String, rows: Int, cols: Int): ComicLayout {
    val clean = excerpt.trim()
    val parts = if (clean.isBlank()) emptyList() else clean.split(Regex("[。！？!?.\n]+")).map { it.trim() }.filter(String::isNotBlank)
    return BaiBaiImageParityHelpers.buildMossGridLayout(
        summary = clean.take(80),
        rows = rows,
        cols = cols,
        panelPrompts = (0 until rows * cols).map { parts.getOrNull(it).orEmpty() },
    )
}

/** Lightweight MOSS grid preview (pure Compose boxes; never decodes large bitmaps). */
@Composable
fun MossComicPreviewGrid(
    layout: ComicLayout,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val cols = layout.cols.takeIf { it > 0 } ?: 2
    val rows = layout.rows.takeIf { it > 0 } ?: ((layout.items.size + cols - 1) / cols).coerceAtLeast(1)
    val panels = layout.items
    Column(
        modifier.clip(StminiShapes.Medium).background(palette.surfaceSunk).border(1.dp, palette.hairline, StminiShapes.Medium).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        repeat(rows) { r ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(cols) { c ->
                    val item = panels.getOrNull(r * cols + c)
                    Box(
                        Modifier.weight(1f).heightIn(min = 56.dp, max = 140.dp).clip(StminiShapes.Small).background(palette.surface).padding(4.dp),
                    ) {
                        Column {
                            Text("格${r * cols + c + 1}", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            Text(
                                text = item?.prompt?.ifBlank { item.caption } ?: "（空白格）",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.ink,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Editor card for MOSS comic summary, grid dimensions and per-panel prompt/caption/weight. */
@Composable
fun MossComicEditorCard(
    layout: ComicLayout,
    onLayoutChange: (ComicLayout) -> Unit,
    modifier: Modifier = Modifier,
    title: String = "MOSS 漫画分镜编辑",
    actions: (@Composable () -> Unit)? = null,
) {
    val palette = StminiThemeTokens.palette
    val rows = layout.rows.coerceIn(1, 8)
    val cols = layout.cols.coerceIn(1, 8)
    val panelCount = rows * cols
    var selectedPanel by remember(rows, cols) { mutableIntStateOf(0) }
    val safeIndex = selectedPanel.coerceIn(0, (panelCount - 1).coerceAtLeast(0))
    val currentItem = layout.items.getOrNull(safeIndex)

    fun updateGrid(newRows: Int, newCols: Int) {
        val r = newRows.coerceIn(1, 8)
        val c = newCols.coerceIn(1, 8)
        val nextItems = (0 until r * c).map { idx ->
            val row = idx / c
            val col = idx % c
            val prev = layout.items.getOrNull(idx)
            ComicItem(
                label = prev?.label ?: "panel",
                caption = prev?.caption.orEmpty(),
                bbox = listOf(row * 1000 / r, col * 1000 / c, (row + 1) * 1000 / r, (col + 1) * 1000 / c),
                text = prev?.text.orEmpty(),
                name = prev?.name.orEmpty(),
                weight = prev?.weight ?: 1.0,
                prompt = prev?.prompt ?: prev?.caption.orEmpty(),
            )
        }
        onLayoutChange(layout.copy(items = nextItems, rows = r, cols = c))
    }

    EditorialCard(modifier = modifier, contentPadding = PaddingValues(14.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = palette.ink)
        Spacer(Modifier.height(6.dp))
        EditorialTextField(
            value = layout.summary,
            onValueChange = { onLayoutChange(layout.copy(summary = it)) },
            label = "漫画整页概述 (summary)",
            singleLine = false, minLines = 1, maxLines = 3,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("网格", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
            listOf(1 to 1, 1 to 2, 2 to 2, 2 to 3, 3 to 2, 3 to 3).forEach { (r, c) ->
                SunkenChip("${r}×${c}", selected = rows == r && cols == c, onClick = { updateGrid(r, c) })
            }
        }
        Spacer(Modifier.height(8.dp))
        MossComicPreviewGrid(layout, Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            repeat(panelCount) { idx ->
                SunkenChip("格${idx + 1}", selected = idx == safeIndex, onClick = { selectedPanel = idx })
            }
        }
        Spacer(Modifier.height(6.dp))
        EditorialTextField(
            value = currentItem?.prompt ?: "",
            onValueChange = { value ->
                val next = layout.items.toMutableList()
                while (next.size < panelCount) next.add(ComicItem("panel", "", emptyList()))
                next[safeIndex] = next[safeIndex].copy(prompt = value, caption = if (next[safeIndex].caption.isBlank()) value else next[safeIndex].caption)
                onLayoutChange(layout.copy(items = next))
            },
            label = "第 ${safeIndex + 1} 格画面提示词 (prompt)",
            singleLine = false, minLines = 2, maxLines = 4,
        )
        Spacer(Modifier.height(6.dp))
        EditorialTextField(
            value = currentItem?.caption ?: "",
            onValueChange = { value ->
                val next = layout.items.toMutableList()
                while (next.size < panelCount) next.add(ComicItem("panel", "", emptyList()))
                next[safeIndex] = next[safeIndex].copy(caption = value)
                onLayoutChange(layout.copy(items = next))
            },
            label = "第 ${safeIndex + 1} 格镜头/说明 (caption)",
            singleLine = false, minLines = 1, maxLines = 3,
        )
        if (actions != null) {
            Spacer(Modifier.height(10.dp))
            HairlineDivider()
            Spacer(Modifier.height(8.dp))
            actions()
        }
    }
}

@Composable
fun MossComicLayoutDialog(
    container: StminiAppContainer,
    record: FloorImageRecord,
    onDismiss: () -> Unit,
    onMessage: (String, Boolean) -> Unit = { _, _ -> },
) {
    val palette = StminiThemeTokens.palette
    val scope = rememberCoroutineScope()
    val initial = remember(record.id) {
        record.comicLayout ?: BaiBaiImageParityHelpers.buildMossGridLayout(record.prompt, 2, 2, listOf(record.prompt))
    }
    var draft by remember(record.id) { mutableStateOf(initial) }
    var busy by remember(record.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("MOSS 分镜预览与编辑", style = MaterialTheme.typography.titleLarge, color = palette.ink) },
        text = {
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                MossComicEditorCard(
                    layout = draft,
                    onLayoutChange = { draft = it },
                    actions = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryOutlineButton(
                                "保存分镜",
                                onClick = {
                                    scope.launch {
                                        container.imageGenFacade.saveComicLayout(record.id, draft)
                                        onMessage("MOSS 分镜已保存", false)
                                    }
                                },
                            )
                            SecondaryOutlineButton(
                                if (busy) "重绘中…" else "应用并重绘",
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        try {
                                            container.imageGenFacade.saveComicLayout(record.id, draft)
                                            val r = container.imageGenFacade.regenerate(record.id)
                                            if (r is DomainResult.Err) onMessage(r.error.message, true)
                                            else onMessage("已按新分镜重绘完成", false)
                                        } finally { busy = false }
                                    }
                                },
                            )
                        }
                    },
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink) } },
    )
}
