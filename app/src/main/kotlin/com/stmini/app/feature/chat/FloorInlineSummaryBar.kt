package com.stmini.app.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.model.FloorInlineSummary
import com.stmini.core.model.MemoryEntityCategory

/** Collapsed entity category label in Chinese. */
fun entityCategoryLabelZh(category: MemoryEntityCategory): String = when (category) {
    MemoryEntityCategory.TIME -> "时间"
    MemoryEntityCategory.ITEM -> "物品"
    MemoryEntityCategory.SCENE -> "场景"
    MemoryEntityCategory.NPC_RELATION -> "NPC 关系"
}

/** Collapsed one-line chip text for a floor summary. */
fun floorSummaryChipText(summary: FloorInlineSummary): String {
    val preview = summary.summaryText.replace('\n', ' ').trim().take(24)
    return if (preview.isEmpty()) "记忆摘要" else "记忆摘要 · $preview"
}

/**
 * Minimal collapsible Chinese inline summary bar for one chat floor. Collapsed by default as a
 * compact subtle one-line chip; expands smoothly to reveal the summary text, entity badges and a
 * "重摘本楼" action.
 */
@Composable
fun FloorInlineSummaryBar(
    summary: FloorInlineSummary,
    onReDistillFloor: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(summary.messageId, summary.updatedAtEpochMs) { mutableStateOf(false) }
    val palette = StminiThemeTokens.palette

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                floorSummaryChipText(summary),
                style = MaterialTheme.typography.labelSmall,
                color = palette.secondary,
                fontStyle = FontStyle.Italic,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelSmall,
                color = palette.tertiary,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 6.dp)) {
                if (summary.summaryText.isNotBlank()) {
                    Text(
                        summary.summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.ink,
                    )
                }
                if (summary.entities.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        summary.entities.take(4).forEach { entity ->
                            Text(
                                "${entityCategoryLabelZh(entity.category)}:${entity.name}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.secondary,
                                modifier = Modifier
                                    .background(palette.surfaceSunk, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (onReDistillFloor != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "重摘本楼",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.clay,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { onReDistillFloor() },
                    )
                }
            }
        }
    }
}
