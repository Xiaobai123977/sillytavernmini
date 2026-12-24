package com.stmini.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stmini.app.theme.BuiltInSerifFontFamily
import com.stmini.app.theme.StminiShapes
import com.stmini.app.theme.StminiThemeTokens
import com.stmini.core.model.*
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Minimal 1.5dp hairline vector glyphs aligned with the warm ivory paper aesthetic.
 * Zero external icon-pack dependency, zero third-party brand marks.
 */
object StminiIcons {
    private fun strokeIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .apply(block)
            .build()

    private fun ImageVector.Builder.line(
        vararg cmds: Pair<Float, Float>,
        close: Boolean = false,
        width: Float = 1.6f,
    ) {
        if (cmds.isEmpty()) return
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(cmds[0].first, cmds[0].second)
            for (i in 1 until cmds.size) lineTo(cmds[i].first, cmds[i].second)
            if (close) close()
        }
    }

    val Chat: ImageVector by lazy {
        strokeIcon("st_chat") {
            line(4f to 6f, 20f to 6f, 20f to 16f, 10f to 16f, 6f to 20f, 6f to 16f, 4f to 16f, close = true)
            line(8f to 10f, 16f to 10f)
            line(8f to 13f, 13f to 13f)
        }
    }

    val Characters: ImageVector by lazy {
        strokeIcon("st_characters") {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round) {
                moveTo(12f, 4.5f)
                arcTo(3.5f, 3.5f, 0f, false, true, 12f, 11.5f)
                arcTo(3.5f, 3.5f, 0f, false, true, 12f, 4.5f)
            }
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(5f, 19.5f)
                curveTo(5f, 15.5f, 8f, 13.5f, 12f, 13.5f)
                curveTo(16f, 13.5f, 19f, 15.5f, 19f, 19.5f)
            }
        }
    }

    val Resources: ImageVector by lazy {
        strokeIcon("st_resources") {
            line(4f to 7f, 12f to 3.5f, 20f to 7f, 12f to 10.5f, close = true)
            line(4f to 12f, 12f to 15.5f, 20f to 12f)
            line(4f to 17f, 12f to 20.5f, 20f to 17f)
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("st_settings") {
            line(4f to 7f, 20f to 7f)
            line(4f to 12f, 20f to 12f)
            line(4f to 17f, 20f to 17f)
            path(fill = SolidColor(Color.Black)) {
                moveTo(9f, 5.2f); arcTo(1.8f, 1.8f, 0f, true, true, 8.99f, 5.2f)
                moveTo(15f, 10.2f); arcTo(1.8f, 1.8f, 0f, true, true, 14.99f, 10.2f)
                moveTo(10f, 15.2f); arcTo(1.8f, 1.8f, 0f, true, true, 9.99f, 15.2f)
            }
        }
    }

    val Back: ImageVector by lazy {
        strokeIcon("st_back") {
            line(14.5f to 6f, 8.5f to 12f, 14.5f to 18f)
        }
    }

    val Plus: ImageVector by lazy {
        strokeIcon("st_plus") {
            line(12f to 5f, 12f to 19f)
            line(5f to 12f, 19f to 12f)
        }
    }

    val Send: ImageVector by lazy {
        strokeIcon("st_send") {
            line(12f to 19f, 12f to 6f, width = 2f)
            line(7f to 11f, 12f to 6f, 17f to 11f, width = 2f)
        }
    }

    val Stop: ImageVector by lazy {
        strokeIcon("st_stop") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7.5f, 7.5f); lineTo(16.5f, 7.5f); lineTo(16.5f, 16.5f); lineTo(7.5f, 16.5f); close()
            }
        }
    }

    val More: ImageVector by lazy {
        strokeIcon("st_more") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 5f); arcTo(1.4f, 1.4f, 0f, true, true, 11.99f, 5f)
                moveTo(12f, 10.6f); arcTo(1.4f, 1.4f, 0f, true, true, 11.99f, 10.6f)
                moveTo(12f, 16.2f); arcTo(1.4f, 1.4f, 0f, true, true, 11.99f, 16.2f)
            }
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("st_close") {
            line(6.5f to 6.5f, 17.5f to 17.5f)
            line(17.5f to 6.5f, 6.5f to 17.5f)
        }
    }

    val Search: ImageVector by lazy {
        strokeIcon("st_search") {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f) {
                moveTo(11f, 4.5f)
                arcTo(6.5f, 6.5f, 0f, true, true, 10.99f, 4.5f)
            }
            line(16f to 16f, 20f to 20f)
        }
    }

    val ChevronRight: ImageVector by lazy {
        strokeIcon("st_chevron_right") {
            line(9.5f to 6.5f, 15f to 12f, 9.5f to 17.5f)
        }
    }

    val ChevronLeft: ImageVector by lazy {
        strokeIcon("st_chevron_left") {
            line(14.5f to 6.5f, 9f to 12f, 14.5f to 17.5f)
        }
    }

    val ChevronUp: ImageVector by lazy {
        strokeIcon("st_chevron_up") {
            line(6.5f to 14.5f, 12f to 9f, 17.5f to 14.5f)
        }
    }

    val ChevronDown: ImageVector by lazy {
        strokeIcon("st_chevron_down") {
            line(6.5f to 9.5f, 12f to 15f, 17.5f to 9.5f)
        }
    }

    val ArrowDown: ImageVector by lazy {
        strokeIcon("st_arrow_down") {
            line(12f to 5f, 12f to 18f, width = 1.8f)
            line(7f to 13f, 12f to 18f, 17f to 13f, width = 1.8f)
        }
    }

    val Menu: ImageVector by lazy {
        strokeIcon("st_menu") {
            line(4.5f to 7f, 19.5f to 7f)
            line(4.5f to 12f, 16.5f to 12f)
            line(4.5f to 17f, 19.5f to 17f)
        }
    }

    val Copy: ImageVector by lazy {
        strokeIcon("st_copy") {
            line(9f to 8f, 19f to 8f, 19f to 19f, 9f to 19f, close = true)
            line(15f to 8f, 15f to 5f, 5f to 5f, 5f to 16f, 9f to 16f)
        }
    }

    val Edit: ImageVector by lazy {
        strokeIcon("st_edit") {
            line(4f to 20f, 8.5f to 19f, 19f to 8.5f, 15.5f to 5f, 5f to 15.5f, close = true)
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("st_refresh") {
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) {
                moveTo(19f, 12f)
                arcTo(7f, 7f, 0f, true, true, 17f, 7.1f)
            }
            line(17f to 4f, 17f to 7.5f, 13.5f to 7.5f)
        }
    }

    val Trash: ImageVector by lazy {
        strokeIcon("st_trash") {
            line(4f to 7f, 20f to 7f)
            line(9f to 7f, 9f to 4.5f, 15f to 4.5f, 15f to 7f)
            line(6.5f to 7f, 7.5f to 19.5f, 16.5f to 19.5f, 17.5f to 7f)
        }
    }

    val Image: ImageVector by lazy {
        strokeIcon("st_image") {
            line(4f to 5f, 20f to 5f, 20f to 19f, 4f to 19f, close = true)
            line(4f to 15.5f, 9f to 11f, 13.5f to 15f, 16.5f to 12.5f, 20f to 15.5f)
            path(fill = SolidColor(Color.Black)) {
                moveTo(8.5f, 8.2f); arcTo(1.1f, 1.1f, 0f, true, true, 8.49f, 8.2f)
            }
        }
    }

    val Branch: ImageVector by lazy {
        strokeIcon("st_branch") {
            line(7f to 5f, 7f to 19f)
            line(7f to 14f, 12f to 12f, 16f to 10f, 16f to 6f)
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f) {
                moveTo(7f, 3.5f); arcTo(1.5f, 1.5f, 0f, true, true, 6.99f, 3.5f)
                moveTo(16f, 4.5f); arcTo(1.5f, 1.5f, 0f, true, true, 15.99f, 4.5f)
                moveTo(7f, 17.5f); arcTo(1.5f, 1.5f, 0f, true, true, 6.99f, 17.5f)
            }
        }
    }

    val Volume: ImageVector by lazy {
        strokeIcon("st_volume") {
            line(4f to 9.5f, 8f to 9.5f, 13f to 5.5f, 13f to 18.5f, 8f to 14.5f, 4f to 14.5f, close = true)
            path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f, strokeLineCap = StrokeCap.Round) {
                moveTo(16.2f, 9f); curveTo(17.5f, 10.6f, 17.5f, 13.4f, 16.2f, 15f)
                moveTo(18.8f, 6.8f); curveTo(21f, 9.6f, 21f, 14.4f, 18.8f, 17.2f)
            }
        }
    }
}

@Composable
fun HairlineDivider(
    modifier: Modifier = Modifier,
    insetStart: Dp = 0.dp,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = insetStart),
        thickness = 1.dp,
        color = StminiThemeTokens.palette.hairline,
    )
}

@Composable
fun EditorialHeader(
    title: String,
    modifier: Modifier = Modifier,
    kicker: String? = null,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    useDisplayStyle: Boolean = true,
    leading: @Composable RowScope.() -> Unit = {},
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val palette = StminiThemeTokens.palette
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!kicker.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(palette.clay))
                Text(kicker, style = StminiThemeTokens.kickerStyle, color = palette.tertiary)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onBack != null) {
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceSunk)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(StminiIcons.Back, contentDescription = "返回", tint = palette.ink, modifier = Modifier.size(18.dp))
                }
            }
            leading()
            Text(
                text = title,
                style = if (useDisplayStyle) MaterialTheme.typography.displayLarge else MaterialTheme.typography.headlineSmall,
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            trailing()
        }
        if (!subtitle.isNullOrBlank()) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
        }
    }
}

@Composable
fun EditorialCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    backgroundColor: Color = StminiThemeTokens.palette.surface,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = StminiThemeTokens.palette
    val shape = StminiShapes.Large
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clip(shape).clickable(onClick = onClick) else Modifier),
        shape = shape,
        color = backgroundColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

@Composable
fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = StminiThemeTokens.palette
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!title.isNullOrBlank()) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = palette.tertiary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
        EditorialCard(contentPadding = PaddingValues(0.dp)) {
            content()
        }
    }
}

@Composable
fun SettingsGroupRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leadingIcon: ImageVector? = null,
    showDivider: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val palette = StminiThemeTokens.palette
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(18.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = palette.ink)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MaterialTheme.typography.labelMedium, color = palette.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (trailing != null) {
                trailing()
            } else if (onClick != null) {
                Icon(StminiIcons.ChevronRight, contentDescription = null, tint = palette.tertiary, modifier = Modifier.size(18.dp))
            }
        }
        if (showDivider) {
            HairlineDivider(insetStart = 16.dp)
        }
    }
}

@Composable
fun HairlineListRow(
    title: String,
    modifier: Modifier = Modifier,
    badgeText: String? = null,
    subtitle: String? = null,
    meta: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val palette = StminiThemeTokens.palette
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val badgeLabel = (badgeText?.takeIf(String::isNotBlank) ?: title).take(1).uppercase()
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(StminiShapes.Small)
                    .background(palette.surface)
                    .border(1.dp, palette.hairline, StminiShapes.Small),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    badgeLabel,
                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = BuiltInSerifFontFamily),
                    color = palette.ink,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (!meta.isNullOrBlank()) {
                    Text(meta, style = MaterialTheme.typography.labelMedium, color = palette.tertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                trailing()
            }
        }
        HairlineDivider()
    }
}

@Composable
fun SunkenSegmentedBar(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items.forEachIndexed { index, label ->
            SunkenChip(
                text = label,
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
            )
        }
    }
}

@Composable
fun SunkenChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = StminiThemeTokens.palette
    val bg = if (selected) palette.surfaceSunk else Color.Transparent
    val fg = if (selected) palette.ink else palette.tertiary
    Box(
        modifier = modifier
            .clip(StminiShapes.Pill)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
fun PrimaryCtaButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = StminiThemeTokens.palette
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 46.dp),
        shape = StminiShapes.Pill,
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.cta,
            contentColor = palette.ctaInk,
            disabledContainerColor = palette.surfaceSunk,
            disabledContentColor = palette.tertiary,
        ),
        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold))
    }
}

@Composable
fun SecondaryOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val palette = StminiThemeTokens.palette
    val fg = if (destructive) palette.danger else palette.ink
    val borderColor = if (destructive) palette.danger.copy(alpha = 0.45f) else palette.hairline
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 40.dp),
        shape = StminiShapes.Pill,
        border = BorderStroke(1.dp, borderColor),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = palette.surface,
            contentColor = fg,
            disabledContentColor = palette.tertiary,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
fun EditorialTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 10,
    enabled: Boolean = true,
    supportingText: String? = null,
) {
    val palette = StminiThemeTokens.palette
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!label.isNullOrBlank()) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = palette.secondary)
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.ink),
            placeholder = placeholder?.let { { Text(it, style = MaterialTheme.typography.bodyMedium, color = palette.tertiary) } },
            shape = StminiShapes.Medium,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = palette.surface,
                unfocusedContainerColor = palette.surface,
                disabledContainerColor = palette.surfaceSunk,
                focusedBorderColor = palette.ink.copy(alpha = 0.45f),
                unfocusedBorderColor = palette.hairline,
                disabledBorderColor = palette.hairline,
                cursorColor = palette.ink,
                focusedTextColor = palette.ink,
                unfocusedTextColor = palette.ink,
            ),
        )
        if (!supportingText.isNullOrBlank()) {
            Text(supportingText, style = MaterialTheme.typography.labelSmall, color = palette.tertiary)
        }
    }
}

@Composable
fun EditorialSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    val palette = StminiThemeTokens.palette
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = if (enabled) palette.ink else palette.tertiary)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.labelMedium, color = palette.secondary)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = palette.ctaInk,
                checkedTrackColor = palette.cta,
                uncheckedThumbColor = palette.tertiary,
                uncheckedTrackColor = palette.surfaceSunk,
                uncheckedBorderColor = palette.hairline,
            ),
        )
    }
}

@Composable
fun StatusBanner(
    message: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    onDismiss: (() -> Unit)? = null,
) {
    val palette = StminiThemeTokens.palette
    val accent = if (isError) palette.danger else palette.success
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(StminiShapes.Medium)
            .background(accent.copy(alpha = 0.08f))
            .border(1.dp, accent.copy(alpha = 0.25f), StminiShapes.Medium)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(accent))
        Text(message, style = MaterialTheme.typography.bodySmall, color = accent, modifier = Modifier.weight(1f))
        if (onDismiss != null) {
            Icon(
                StminiIcons.Close,
                contentDescription = "关闭",
                tint = accent,
                modifier = Modifier.size(16.dp).clickable(onClick = onDismiss),
            )
        }
    }
}

@Composable
fun ConfirmDeleteDialog(
    title: String,
    message: String,
    confirmText: String = "确认删除",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = StminiThemeTokens.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        shape = StminiShapes.Large,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall, color = palette.ink) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium, color = palette.secondary) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmText, color = palette.danger, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = palette.secondary)
            }
        },
    )
}

@Composable
fun EmptyStateCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
) {
    val palette = StminiThemeTokens.palette
    EditorialCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 28.dp),
        backgroundColor = palette.surface,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = palette.ink)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
            }
        }
    }
}

/**
 * Strictly for asset RawJsonDocument FieldPatch construction.
 * Never use for ScopedVariableRepository, ScriptTreeRepository, or ImageGenRepository.
 */
object JsonPatchHelper {
    fun getAt(document: RawJsonDocument, path: List<String>): JsonElement? {
        var node: JsonElement? = document.root
        for (segment in path) {
            node = (node as? JsonObject)?.get(segment) ?: return null
        }
        return node
    }

    fun buildPatch(
        document: RawJsonDocument,
        revision: Long,
        updates: List<Pair<List<String>, JsonElement?>>,
    ): FieldPatch? {
        val ops = mutableListOf<FieldPatchOp>()
        for ((path, next) in updates) {
            if (path.isEmpty()) continue
            val current = getAt(document, path)
            val unchanged = when {
                current == null && next == null -> true
                current != null && next != null -> RawJsonDocument.of(current).canonicalEquals(RawJsonDocument.of(next))
                else -> false
            }
            if (unchanged) continue
            val expected = if (current != null) {
                PatchExpected.Present.of(current)
            } else {
                PatchExpected.Absent(parentMustExist = false)
            }
            val value = if (next != null) PatchValue.Set.of(next) else PatchValue.Remove
            ops += FieldPatchOp.of(path, expected, value)
        }
        if (ops.isEmpty()) return null
        return FieldPatch.of(revision, ops)
    }
}
