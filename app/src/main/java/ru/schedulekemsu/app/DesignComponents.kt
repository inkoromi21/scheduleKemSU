package ru.schedulekemsu.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

@Composable
internal fun KemsuButton(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    secondary: Boolean = false,
    emphasizeDisabled: Boolean = false,
    destructive: Boolean = false
) {
    val palette = MaterialTheme.colorScheme
    val containerColor = when {
        destructive && secondary -> palette.errorContainer
        destructive -> palette.error
        secondary -> palette.primaryContainer
        else -> palette.primary
    }
    val contentColor = when {
        destructive && secondary -> palette.onErrorContainer
        destructive -> palette.onError
        secondary -> palette.onPrimaryContainer
        else -> palette.onPrimary
    }
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = KemsuDimensions.TouchTarget),
        enabled = enabled,
        shape = KemsuShape.Card,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = if (emphasizeDisabled) containerColor.copy(alpha = 0.78f) else Color.Unspecified,
            disabledContentColor = if (emphasizeDisabled) contentColor else Color.Unspecified
        )
    ) {
        Text(title, style = if (secondary) KemsuText.BrandSubtitle else MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun KemsuTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false
) {
    val palette = MaterialTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        textStyle = MaterialTheme.typography.bodyMedium,
        label = label,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        supportingText = supportingText,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        shape = KemsuShape.Field,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = palette.surfaceContainerLow,
            unfocusedContainerColor = palette.surfaceContainerLow,
            disabledContainerColor = palette.surfaceContainerLow,
            errorContainerColor = palette.surfaceContainerLow,
            unfocusedBorderColor = palette.outlineVariant,
            unfocusedLabelColor = palette.onSurfaceVariant
        )
    )
}

@Composable
internal fun <T> KemsuChoiceMenu(
    label: String,
    value: T,
    options: List<T>,
    optionLabel: (T) -> String,
    enabled: Boolean = true,
    valueLabel: String? = optionLabel(value),
    highlighted: Boolean = valueLabel != null,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val palette = MaterialTheme.colorScheme
    val container = if (highlighted && enabled) palette.primaryContainer else palette.surfaceContainerLow
    val tint = when {
        !enabled -> palette.onSurfaceVariant.copy(alpha = 0.65f)
        highlighted -> palette.onPrimaryContainer
        else -> palette.onSurface
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth
        Surface(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            shape = KemsuShape.Field,
            color = container,
            contentColor = tint,
            border = BorderStroke(
                KemsuDimensions.Border,
                if (highlighted && enabled) palette.primaryContainer else palette.outlineVariant
            )
        ) {
            Row(
                Modifier.heightIn(min = KemsuDimensions.TouchTarget).padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    if (valueLabel != null) Text(valueLabel, style = MaterialTheme.typography.bodyMedium)
                }
                KemsuLineIcon(KemsuIcon.Down, Modifier.size(16.dp))
            }
        }
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
            modifier = Modifier.width(width).heightIn(max = 360.dp),
            shape = KemsuShape.Card,
            containerColor = palette.surface,
            tonalElevation = 0.dp,
            border = BorderStroke(KemsuDimensions.Border, palette.outlineVariant)
        ) {
            for (option in options) {
                val active = option == value
                DropdownMenuItem(
                    text = {
                        Text(
                            optionLabel(option),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (active) palette.onPrimaryContainer else palette.onSurface
                        )
                    },
                    modifier = Modifier.semantics { selected = active }
                        .then(if (active) Modifier.background(palette.primaryContainer) else Modifier),
                    onClick = {
                        expanded = false
                        onSelect(option)
                    }
                )
            }
        }
    }
}

@Composable
internal fun KemsuCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    shape: Shape = KemsuShape.Card,
    contentPadding: PaddingValues = PaddingValues(KemsuDimensions.CardInset),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier,
        shape = shape,
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(KemsuDimensions.Border, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(Modifier.padding(contentPadding), verticalArrangement = verticalArrangement, content = content)
    }
}

@Composable
internal fun KemsuLessonBadge(type: String, compact: Boolean = false) {
    val colors = LocalKemsuColors.current.forLesson(type)
    val label = if (compact) when (type.trim().trimEnd('.').lowercase()) {
        "лекция", "лек" -> "Лек"
        "практика", "пр" -> "Пр"
        "лабораторная работа", "лаб" -> "Лаб"
        "курсовая работа" -> "Курс"
        else -> type
    } else type
    KemsuBadge(label, colors.container, colors.content)
}

@Composable
internal fun KemsuBadge(
    label: String,
    background: Color,
    foreground: Color,
    modifier: Modifier = Modifier,
    icon: KemsuIcon? = null,
    maxLines: Int = 1
) {
    Surface(modifier, shape = KemsuShape.Compact, color = background, contentColor = foreground) {
        Row(
            Modifier.heightIn(min = KemsuDimensions.BadgeHeight).padding(horizontal = 9.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            icon?.let { KemsuLineIcon(it, Modifier.size(13.dp)) }
            Text(label, style = KemsuText.Badge, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun KemsuLessonCard(
    type: String?,
    progress: Float?,
    time: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalKemsuColors.current
    val accent = colors.forLesson(type).accent
    KemsuCard(modifier = modifier, contentPadding = PaddingValues(0.dp)) {
        Box(Modifier.fillMaxWidth().drawBehind {
            if (progress != null) drawRect(colors.lessonProgress, size = Size(size.width * progress, size.height))
        }) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(KemsuDimensions.AgendaTimeWidth).padding(horizontal = 8.dp)) { time() }
                Column(
                    Modifier.weight(1f).padding(start = KemsuDimensions.AccentWidth + 8.dp, end = 8.dp)
                        .padding(vertical = 8.dp),
                    content = content
                )
            }
            Box(Modifier.matchParentSize().padding(start = KemsuDimensions.AgendaTimeWidth, top = 8.dp, bottom = 8.dp)) {
                Box(Modifier.width(KemsuDimensions.AccentWidth).fillMaxHeight().background(accent, KemsuShape.Compact))
            }
        }
    }
}

@Composable
internal fun KemsuGridCell(
    type: String?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val container = LocalKemsuColors.current.forLesson(type).container
    KemsuCard(
        modifier = modifier,
        containerColor = container,
        shape = KemsuShape.Compact,
        contentPadding = PaddingValues(7.dp),
        content = content
    )
}

@Composable
internal fun KemsuDayTile(
    weekday: String,
    day: String,
    selected: Boolean,
    today: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = MaterialTheme.colorScheme
    val container = when {
        today -> palette.tertiaryContainer
        selected -> palette.secondaryContainer
        else -> palette.surfaceContainerLow
    }
    val content = when {
        today -> palette.onTertiaryContainer
        selected -> palette.onSecondaryContainer
        else -> palette.onSurface
    }
    val selectedOutline = if (selected) Modifier.border(2.dp, content, KemsuShape.Compact)
        else Modifier
    Column(
        modifier.heightIn(min = KemsuDimensions.TouchTarget).clip(KemsuShape.Compact)
            .background(container).then(selectedOutline).selectable(selected, role = Role.Button, onClick = onClick)
            .padding(vertical = KemsuDimensions.SmallGap),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(weekday, color = content, style = KemsuText.Badge)
        Text(day, color = content, style = KemsuText.DayHeading)
    }
}

@Composable
internal fun KemsuSegmentedControl(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, KemsuShape.Field)
            .padding(3.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        content = content
    )
}

@Composable
internal fun RowScope.KemsuSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: KemsuIcon
) {
    val palette = MaterialTheme.colorScheme
    val contentColor = if (selected) palette.primary else palette.onPrimaryContainer
    Row(
        Modifier.weight(1f).heightIn(min = 31.dp)
            .clip(KemsuShape.Segment)
            .background(if (selected) palette.surface else Color.Transparent)
            .selectable(selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        KemsuLineIcon(icon, Modifier.size(16.dp), tint = contentColor)
        Text(
            label,
            color = contentColor,
            style = if (selected) MaterialTheme.typography.labelMedium else KemsuText.SegmentLabel
        )
    }
}

@Composable
internal fun KemsuDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    properties: DialogProperties = DialogProperties()
) {
    val palette = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        title = title,
        text = text,
        shape = KemsuShape.Dialog,
        containerColor = palette.surface,
        titleContentColor = palette.onSurface,
        textContentColor = palette.onSurfaceVariant,
        tonalElevation = 0.dp,
        properties = properties
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KemsuBottomSheet(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = KemsuShape.Sheet,
        containerColor = palette.surface,
        contentColor = palette.onSurface,
        tonalElevation = 0.dp,
        scrimColor = palette.scrim.copy(alpha = 0.53f),
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                width = 38.dp,
                height = 4.dp,
                color = palette.outlineVariant
            )
        }
    ) {
        val view = LocalView.current
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = KemsuDimensions.FormInset)
                .padding(bottom = KemsuDimensions.SectionGap),
            content = content
        )
    }
}
