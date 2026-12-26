package com.stmini.app.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.app.ui.*
import com.stmini.core.engine.chat.ChatBookmark
import com.stmini.core.engine.chat.ChatProductivityHelpers
import com.stmini.core.engine.chat.ChatStatistics
import com.stmini.core.engine.chat.FloorDirectoryEntry
import com.stmini.core.engine.chat.FloorRoleFilter
import com.stmini.core.model.ChatMessage
import com.stmini.core.model.ChatSessionSnapshot
import com.stmini.core.model.MessageId

@Composable
fun SwipePickerDialog(
    message: ChatMessage,
    onSelect: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("候选回复（共 ${message.swipes.size} 条）", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(message.swipes.size, key = { it }) { index ->
                    val text = message.swipes[index]
                    val active = index == message.activeSwipeIndex
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(StminiShapes.Medium)
                            .background(if (active) palette.clay.copy(alpha = 0.10f) else palette.surfaceSunk)
                            .border(1.dp, if (active) palette.clay.copy(alpha = 0.45f) else palette.hairline, StminiShapes.Medium)
                            .clickable { onSelect(index) }
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "#${index + 1} · ${text.length} 字",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.ink,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (active) {
                                    Box(
                                        Modifier.clip(StminiShapes.Pill).background(palette.clay.copy(alpha = 0.16f))
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text("当前", style = MaterialTheme.typography.labelSmall, color = palette.clay)
                                    }
                                }
                                if (message.swipes.size > 1) {
                                    Text(
                                        "删除",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.danger,
                                        modifier = Modifier.clickable { onDelete(index) }.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text(
                            text.replace(Regex("\\s+"), " ").trim().take(220).ifBlank { "（空回复）" },
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.secondary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink) }
        },
    )
}

@Composable
fun FloorDirectoryDialog(
    snapshot: ChatSessionSnapshot,
    onJumpToFloor: (messageIndex: Int) -> Unit,
    onBranchFromFloor: (MessageId) -> Unit,
    onToggleBookmark: (MessageId) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    var keyword by remember { mutableStateOf("") }
    var bookmarkedOnly by remember { mutableStateOf(false) }
    var roleFilter by remember { mutableStateOf(FloorRoleFilter.ALL) }
    val entries = remember(snapshot, keyword, bookmarkedOnly, roleFilter) {
        ChatProductivityHelpers.floorDirectory(snapshot, keyword, roleFilter, bookmarkedOnly)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("楼层目录（${snapshot.messages.size} 楼）", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                EditorialTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    placeholder = "搜索楼层号、说话人或正文…",
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SunkenChip("全部", roleFilter == FloorRoleFilter.ALL && !bookmarkedOnly, onClick = { roleFilter = FloorRoleFilter.ALL; bookmarkedOnly = false })
                    SunkenChip("用户", roleFilter == FloorRoleFilter.USER, onClick = { roleFilter = FloorRoleFilter.USER })
                    SunkenChip("角色", roleFilter == FloorRoleFilter.ASSISTANT, onClick = { roleFilter = FloorRoleFilter.ASSISTANT })
                    SunkenChip("系统", roleFilter == FloorRoleFilter.SYSTEM, onClick = { roleFilter = FloorRoleFilter.SYSTEM })
                    Spacer(Modifier.weight(1f))
                    SunkenChip("仅书签", bookmarkedOnly, onClick = { bookmarkedOnly = !bookmarkedOnly })
                }
                if (entries.isEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                        Text("没有符合条件的楼层", style = MaterialTheme.typography.bodyMedium, color = palette.tertiary)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 380.dp).fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(entries, key = { it.messageId }) { entry ->
                            FloorDirectoryRow(
                                entry = entry,
                                onJump = { onJumpToFloor(entry.messageIndex) },
                                onBranch = {
                                    val id = snapshot.messages.getOrNull(entry.messageIndex)?.id
                                    if (id != null) onBranchFromFloor(id)
                                },
                                onToggleBookmark = {
                                    val id = snapshot.messages.getOrNull(entry.messageIndex)?.id
                                    if (id != null) onToggleBookmark(id)
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink) }
        },
    )
}

@Composable
private fun FloorDirectoryRow(
    entry: FloorDirectoryEntry,
    onJump: () -> Unit,
    onBranch: () -> Unit,
    onToggleBookmark: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Column(
        Modifier
            .fillMaxWidth()
            .clip(StminiShapes.Medium)
            .background(palette.surfaceSunk)
            .clickable(onClick = onJump)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("#${entry.floorNumber}", style = MaterialTheme.typography.labelMedium, color = palette.clay, fontWeight = FontWeight.SemiBold)
            Text(entry.speakerName.ifBlank { entry.role }, style = MaterialTheme.typography.labelMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (entry.hasHtmlCard) Text("卡片", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            Text(
                if (entry.isBookmarked) "★" else "☆",
                style = MaterialTheme.typography.titleMedium,
                color = if (entry.isBookmarked) palette.clay else palette.tertiary,
                modifier = Modifier.clickable(onClick = onToggleBookmark).padding(horizontal = 4.dp),
            )
        }
        Text(entry.previewText.ifBlank { "（空消息）" }, style = MaterialTheme.typography.bodySmall, color = palette.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            Text("跳转", style = MaterialTheme.typography.labelSmall, color = palette.ink, modifier = Modifier.clickable(onClick = onJump).padding(horizontal = 8.dp, vertical = 4.dp))
            Text("从此楼分支", style = MaterialTheme.typography.labelSmall, color = palette.clay, modifier = Modifier.clickable(onClick = onBranch).padding(horizontal = 8.dp, vertical = 4.dp))
        }
    }
}

@Composable
fun ChatStatsAndBookmarksDialog(
    snapshot: ChatSessionSnapshot,
    bookmarks: List<ChatBookmark>,
    onJumpToFloor: (messageIndex: Int) -> Unit,
    onBranchFromMessage: (MessageId) -> Unit,
    onRemoveBookmark: (bookmarkId: String) -> Unit,
    onAddBookmark: (messageId: MessageId, title: String, note: String) -> Unit,
    onCreateFromTemplate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val stats: ChatStatistics = remember(snapshot) { ChatProductivityHelpers.statistics(snapshot) }
    var addTargetIndex by remember(snapshot.messages.size) { mutableStateOf((snapshot.messages.lastIndex).coerceAtLeast(0)) }
    var bookmarkTitle by remember { mutableStateOf("") }
    var bookmarkNote by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text("会话统计与书签", style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile("消息数", stats.totalMessages.toString(), Modifier.weight(1f))
                        StatTile("总字数", stats.totalCharacters.toString(), Modifier.weight(1f))
                        StatTile("估算 Token", stats.estimatedTokens.toString(), Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatTile("Swipe 数", stats.totalSwipes.toString(), Modifier.weight(1f))
                        StatTile("书签数", stats.bookmarkedCount.toString(), Modifier.weight(1f))
                        StatTile("均角色字数", stats.avgAssistantChars.toString(), Modifier.weight(1f))
                    }
                    Text(
                        "用户 ${stats.userMessages} 条 · 角色 ${stats.assistantMessages} 条 · 系统 ${stats.systemMessages} 条",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.tertiary,
                    )
                }

                HairlineDivider()
                Text("命名书签（${bookmarks.size}）", style = MaterialTheme.typography.titleSmall, color = palette.ink, fontWeight = FontWeight.SemiBold)
                if (bookmarks.isEmpty()) {
                    Text("还没有命名书签。可在下方为某一层添加标题书签，或在楼层目录点亮星标。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                } else {
                    bookmarks.forEach { bookmark ->
                        val index = snapshot.messages.indexOfFirst { it.id.value == bookmark.messageId }
                        Column(
                            Modifier.fillMaxWidth().clip(StminiShapes.Medium).background(palette.surfaceSunk).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(bookmark.title.ifBlank { "书签" }, style = MaterialTheme.typography.bodyMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(if (index >= 0) "第 ${index + 1} 楼" else "已失效", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
                            }
                            if (bookmark.note.isNotBlank()) {
                                Text(bookmark.note, style = MaterialTheme.typography.labelSmall, color = palette.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                Text("跳转", style = MaterialTheme.typography.labelSmall, color = palette.ink, modifier = Modifier.clickable(enabled = index >= 0) { onJumpToFloor(index) }.padding(horizontal = 8.dp, vertical = 4.dp))
                                Text("分支", style = MaterialTheme.typography.labelSmall, color = palette.clay, modifier = Modifier.clickable(enabled = index >= 0) {
                                    val mid = snapshot.messages.getOrNull(index)?.id
                                    if (mid != null) onBranchFromMessage(mid)
                                }.padding(horizontal = 8.dp, vertical = 4.dp))
                                Text("删除", style = MaterialTheme.typography.labelSmall, color = palette.danger, modifier = Modifier.clickable { onRemoveBookmark(bookmark.id) }.padding(horizontal = 8.dp, vertical = 4.dp))
                            }
                        }
                    }
                }

                HairlineDivider()
                Text("新增命名书签", style = MaterialTheme.typography.titleSmall, color = palette.ink, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(
                        (snapshot.messages.lastIndex).coerceAtLeast(0) to "最新楼",
                        snapshot.messages.indexOfLast { it.role.equals("assistant", true) }.takeIf { it >= 0 }?.let { it to "末条角色" } ?: (0 to "首楼"),
                    ).forEach { (idx, label) ->
                        SunkenChip("$label (#${idx + 1})", addTargetIndex == idx, onClick = { addTargetIndex = idx })
                    }
                }
                EditorialTextField(bookmarkTitle, { bookmarkTitle = it }, label = "书签标题", placeholder = "例如：关键转折")
                EditorialTextField(bookmarkNote, { bookmarkNote = it }, label = "备注（可选）")
                SecondaryOutlineButton(
                    text = "保存书签",
                    onClick = {
                        val target = snapshot.messages.getOrNull(addTargetIndex) ?: snapshot.messages.lastOrNull()
                        if (target != null) {
                            onAddBookmark(target.id, bookmarkTitle, bookmarkNote)
                            bookmarkTitle = ""
                            bookmarkNote = ""
                        }
                    },
                    enabled = snapshot.messages.isNotEmpty(),
                )

                HairlineDivider()
                SecondaryOutlineButton(text = "以此为模板新建会话", onClick = onCreateFromTemplate)
                Text("新会话保留角色/群聊绑定、人设、世界书与作者备注，不带入中途历史消息。", style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = palette.ink) }
        },
    )
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    val palette = StminiThemeTokens.palette
    Column(
        modifier
            .clip(StminiShapes.Medium)
            .background(palette.surfaceSunk)
            .border(BorderStroke(1.dp, palette.hairline), StminiShapes.Medium)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        Text(value, style = MaterialTheme.typography.titleMedium, color = palette.ink, fontWeight = FontWeight.SemiBold)
    }
}
