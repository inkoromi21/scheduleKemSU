package ru.schedulekemsu.app.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.schedulekemsu.app.R

internal enum class KemsuIcon(val drawable: Int) {
    Calendar(R.drawable.ic_kemsu_cal),
    Groups(R.drawable.ic_kemsu_group),
    Teachers(R.drawable.ic_kemsu_teachers),
    Profile(R.drawable.ic_kemsu_user),
    Institute(R.drawable.ic_kemsu_uni),
    Location(R.drawable.ic_kemsu_pin),
    Back(R.drawable.ic_kemsu_back),
    Previous(R.drawable.ic_kemsu_previous),
    Next(R.drawable.ic_kemsu_next),
    Down(R.drawable.ic_kemsu_down),
    List(R.drawable.ic_kemsu_list),
    Grid(R.drawable.ic_kemsu_grid),
    Close(R.drawable.ic_kemsu_x),
    Search(R.drawable.ic_kemsu_find),
    Filter(R.drawable.ic_kemsu_filter),
    Lock(R.drawable.ic_kemsu_lock),
    Eye(R.drawable.ic_kemsu_eye),
    EyeOff(R.drawable.ic_kemsu_eye_off),
    Clock(R.drawable.ic_kemsu_clock),
    Settings(R.drawable.ic_kemsu_gear),
    Mail(R.drawable.ic_kemsu_mail),
    Ok(R.drawable.ic_kemsu_ok)
}

@Composable
internal fun KemsuLineIcon(
    icon: KemsuIcon,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current
) {
    Icon(
        painter = painterResource(icon.drawable),
        contentDescription = null, // The enclosing action or tab supplies the accessible name.
        modifier = modifier.size(KemsuDimensions.Icon),
        tint = tint
    )
}

@Composable
internal fun KemsuIconButton(
    icon: KemsuIcon,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onHeader: Boolean = false,
    compact: Boolean = false
) {
    val colors = LocalKemsuColors.current
    val palette = MaterialTheme.colorScheme
    val container = if (onHeader) colors.headerControl else palette.primaryContainer
    val tint = if (onHeader) colors.headerContent else palette.onPrimaryContainer
    val visual = when {
        onHeader -> Modifier.size(KemsuDimensions.HeaderControl).background(container, KemsuShape.Button)
        compact -> Modifier.size(KemsuDimensions.SourceClose, KemsuDimensions.SourceCloseHeight).background(container, KemsuShape.Compact)
        else -> Modifier.size(38.dp).background(container, KemsuShape.Card)
    }
    IconButton(
        onClick = onClick,
        modifier = modifier.size(KemsuDimensions.TouchTarget).semantics { contentDescription = description },
        enabled = enabled
    ) {
        Box(visual, contentAlignment = Alignment.Center) {
            KemsuLineIcon(icon, tint = tint.copy(alpha = if (enabled) 1f else colors.disabledIconAlpha))
        }
    }
}

@Composable
internal fun KemsuTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    action: (@Composable () -> Unit)? = null
) {
    val colors = LocalKemsuColors.current
    // Measure the 16 dp inset and 8 dp gap from the visible button, not its wider touch target.
    val extra = (KemsuDimensions.TouchTarget - KemsuDimensions.HeaderControl) / 2
    Row(
        modifier.fillMaxWidth().background(colors.header)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = KemsuDimensions.HeaderHeight)
            .padding(
                start = if (leading == null) KemsuDimensions.ScreenInset else KemsuDimensions.ScreenInset - extra,
                end = if (action == null) KemsuDimensions.ScreenInset else KemsuDimensions.ScreenInset - extra
            ),
        horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap - extra),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = KemsuText.Header, color = colors.headerContent)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.labelMedium, color = colors.headerSubtitle)
            }
        }
        action?.invoke()
    }
}

@Composable
internal fun KemsuBottomBar(content: @Composable RowScope.() -> Unit) {
    val palette = MaterialTheme.colorScheme
    Column(
        Modifier.background(palette.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
    ) {
        HorizontalDivider(thickness = KemsuDimensions.Border, color = palette.outlineVariant)
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap),
            content = content
        )
    }
}

@Composable
internal fun KemsuBottomTab(
    title: String,
    icon: KemsuIcon,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = MaterialTheme.colorScheme
    val tint = if (selected) palette.onPrimaryContainer else palette.onSurfaceVariant
    val labelColor = if (enabled) tint else tint.copy(alpha = LocalKemsuColors.current.disabledIconAlpha)
    Column(
        modifier.heightIn(min = KemsuDimensions.BottomBarHeight - KemsuDimensions.Border)
            .selectable(selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(vertical = KemsuDimensions.SmallGap),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.NavLabelGap, Alignment.CenterVertically)
    ) {
        Box(
            Modifier.size(KemsuDimensions.NavIndicatorWidth, KemsuDimensions.NavIndicatorHeight)
                .clip(KemsuShape.Indicator)
                .background(if (selected) palette.primaryContainer else Color.Transparent)
                .padding(KemsuDimensions.NavIconInset),
            contentAlignment = Alignment.Center
        ) {
            KemsuLineIcon(icon, Modifier.size(KemsuDimensions.NavIcon), tint = labelColor)
        }
        Text(
            title,
            color = labelColor,
            style = KemsuText.NavLabel,
            textAlign = TextAlign.Center
        )
    }
}