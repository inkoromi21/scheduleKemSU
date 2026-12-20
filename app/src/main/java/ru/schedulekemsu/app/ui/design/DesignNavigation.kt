package ru.schedulekemsu.app.ui.design

import androidx.compose.foundation.Canvas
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

internal enum class KemsuIcon {
    Calendar, Groups, Teachers, Profile, Institute, Location, Back, Previous, Next, Down, List, Grid, Close, Search, Filter, Lock, Eye, EyeOff, Clock, Settings
}

@Composable
internal fun KemsuLineIcon(
    icon: KemsuIcon,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current
) {
    Canvas(modifier.size(KemsuDimensions.Icon)) {
        val path = Path()
        fun trace(vararg points: Int) {
            path.moveTo(points[0].toFloat(), points[1].toFloat())
            for (index in 2 until points.size step 2) {
                path.lineTo(points[index].toFloat(), points[index + 1].toFloat())
            }
        }
        when (icon) {
            KemsuIcon.Calendar -> {
                trace(2, 5, 18, 5, 18, 18, 2, 18, 2, 5)
                trace(2, 9, 18, 9)
                trace(6, 2, 6, 7)
                trace(14, 2, 14, 7)
            }
            KemsuIcon.Profile -> {
                trace(10, 9, 6, 7, 6, 4, 10, 2, 14, 4, 14, 7, 10, 9)
                trace(3, 18, 3, 15, 7, 12, 13, 12, 17, 15, 17, 18)
            }
            KemsuIcon.Location -> {
                path.moveTo(10f, 18f)
                path.cubicTo(8f, 15f, 4f, 11f, 4f, 8f)
                path.cubicTo(4f, 0f, 16f, 0f, 16f, 8f)
                path.cubicTo(16f, 11f, 12f, 15f, 10f, 18f)
                path.close()
                path.addOval(Rect(8f, 6f, 12f, 10f))
            }
            KemsuIcon.Groups -> {
                path.addOval(Rect(5f, 3f, 11f, 9f))
                trace(2, 17, 2, 15, 5, 12, 11, 12, 14, 15, 14, 17)
                trace(13, 3, 16, 4, 17, 6, 16, 8, 14, 9)
                trace(15, 12, 18, 14, 19, 17)
            }
            KemsuIcon.Institute -> {
                trace(2, 7, 10, 2, 18, 7, 2, 7)
                trace(2, 18, 18, 18)
                trace(5, 7, 5, 18)
                trace(10, 7, 10, 18)
                trace(15, 7, 15, 18)
            }
            KemsuIcon.Teachers -> {
                trace(2, 3, 18, 3, 18, 14, 2, 14, 2, 3)
                trace(10, 14, 10, 18)
                trace(6, 18, 14, 18)
                trace(5, 10, 9, 7, 12, 9, 15, 6)
            }
            KemsuIcon.Back -> {
                trace(10, 3, 3, 10, 10, 17)
                trace(3, 10, 16, 10)
            }
            KemsuIcon.Previous -> trace(13, 4, 7, 10, 13, 16)
            KemsuIcon.Next -> trace(7, 4, 13, 10, 7, 16)
            KemsuIcon.Down -> trace(4, 7, 10, 13, 16, 7)
            KemsuIcon.List -> {
                trace(3, 4, 17, 4)
                trace(3, 10, 17, 10)
                trace(3, 16, 17, 16)
            }
            KemsuIcon.Grid -> {
                trace(2, 2, 18, 2, 18, 18, 2, 18, 2, 2)
                trace(2, 10, 18, 10)
                trace(10, 2, 10, 18)
            }
            KemsuIcon.Close -> {
                trace(5, 5, 15, 15)
                trace(15, 5, 5, 15)
            }
            KemsuIcon.Clock -> {
                path.addOval(Rect(2f, 2f, 18f, 18f))
                trace(10, 5, 10, 10, 13, 12)
            }
            KemsuIcon.Settings -> {
                trace(
                    8, 2, 12, 2, 13, 5, 16, 5, 18, 8, 16, 10,
                    18, 12, 16, 15, 13, 15, 12, 18, 8, 18, 7, 15,
                    4, 15, 2, 12, 4, 10, 2, 8, 4, 5, 7, 5, 8, 2
                )
                path.close()
                path.addOval(Rect(7f, 7f, 13f, 13f))
            }
            KemsuIcon.Filter -> {
                trace(3, 5, 17, 5)
                trace(5, 10, 15, 10)
                trace(8, 15, 12, 15)
            }
            KemsuIcon.Search -> {
                path.addOval(Rect(3f, 3f, 14f, 14f))
                trace(12, 12, 18, 18)
            }
            KemsuIcon.Lock -> {
                trace(4, 9, 16, 9, 16, 18, 4, 18, 4, 9)
                path.moveTo(6f, 9f)
                path.lineTo(6f, 6f)
                path.cubicTo(6f, 1f, 14f, 1f, 14f, 6f)
                path.lineTo(14f, 9f)
            }
            KemsuIcon.Eye, KemsuIcon.EyeOff -> {
                path.moveTo(2f, 10f)
                path.cubicTo(6f, 3f, 14f, 3f, 18f, 10f)
                path.cubicTo(14f, 17f, 6f, 17f, 2f, 10f)
                path.addOval(Rect(8f, 8f, 12f, 12f))
                if (icon == KemsuIcon.EyeOff) trace(3, 3, 17, 17)
            }
        }
        scale(size.width / 20f, size.height / 20f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(width = 1.5f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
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
    val visualWidth = if (compact) 34.dp else 38.dp
    val visualHeight = if (compact) 33.dp else 38.dp
    val target = if (compact) Modifier.size(visualWidth, visualHeight) else Modifier.size(KemsuDimensions.TouchTarget)
    IconButton(
        onClick = onClick,
        modifier = modifier.then(target).semantics { contentDescription = description },
        enabled = enabled
    ) {
        Box(
            Modifier.size(visualWidth, visualHeight)
                .background(container, if (compact) KemsuShape.Compact else KemsuShape.Card),
            contentAlignment = Alignment.Center
        ) {
            KemsuLineIcon(icon, tint = tint.copy(alpha = if (enabled) 1f else 0.38f))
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
    Row(
        modifier.fillMaxWidth().background(colors.header)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .heightIn(min = KemsuDimensions.HeaderHeight)
            .padding(horizontal = KemsuDimensions.ScreenInset, vertical = KemsuDimensions.SmallGap),
        horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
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
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), content = content)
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
    val labelColor = if (enabled) tint else tint.copy(alpha = 0.38f)
    Column(
        modifier.heightIn(min = KemsuDimensions.BottomBarHeight)
            .selectable(selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(start = KemsuDimensions.SmallGap, end = KemsuDimensions.SmallGap, top = 7.dp, bottom = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            Modifier.size(KemsuDimensions.NavIndicatorWidth, KemsuDimensions.NavIndicatorHeight)
                .clip(KemsuShape.Indicator)
                .background(if (selected) palette.primaryContainer else Color.Transparent),
            contentAlignment = Alignment.Center
        ) {
            KemsuLineIcon(icon, Modifier.size(KemsuDimensions.NavIcon), tint = labelColor)
        }
        Text(
            title,
            color = labelColor,
            style = KemsuText.NavLabel,
            textAlign = TextAlign.Center,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
        )
    }
}