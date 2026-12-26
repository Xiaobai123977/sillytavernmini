package com.stmini.app.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.model.MessageTranslationEntry
import com.stmini.core.model.TranslateCaptionCodec

/** 消息上的紧凑翻译操作胶囊：未翻译 -> “翻译”，翻译中 -> “译文中…”，已翻译 -> “看原文 / 看译文”。 */
@Composable
fun MessageTranslateActionButton(
    isTranslating: Boolean,
    hasTranslation: Boolean,
    showingTranslation: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val label = when {
        isTranslating -> "译文中…"
        hasTranslation && showingTranslation -> "看原文"
        hasTranslation -> "看译文"
        else -> "翻译"
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = if (isTranslating) palette.secondary else palette.tertiary,
        modifier = modifier
            .background(palette.surface, RoundedCornerShape(50))
            .border(1.dp, palette.hairline, RoundedCornerShape(50))
            .clickable(enabled = !isTranslating, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** 非破坏性译文卡片：只展示缓存中的译文，绝不改动原文。 */
@Composable
fun MessageTranslationCard(
    entry: MessageTranslationEntry,
    showBilingual: Boolean,
    onRetranslate: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.canvas, StminiShapes.Medium)
            .border(1.dp, palette.hairline.copy(alpha = 0.6f), StminiShapes.Medium)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "译文 · " + TranslateCaptionCodec.languageLabel(entry.targetLanguage),
                style = MaterialTheme.typography.labelSmall,
                color = palette.tertiary,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetranslate, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text("重译", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
            }
            TextButton(onClick = onHide, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text("隐藏", style = MaterialTheme.typography.labelSmall, color = palette.secondary)
            }
        }
        Text(
            text = entry.translatedText,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.ink,
        )
        if (showBilingual) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = "（双语对照模式：原文保留在上方气泡中）",
                style = MaterialTheme.typography.labelSmall,
                color = palette.secondary,
            )
        }
    }
}
