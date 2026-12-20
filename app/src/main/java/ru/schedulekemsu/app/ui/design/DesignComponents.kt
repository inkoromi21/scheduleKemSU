package ru.schedulekemsu.app.ui.design

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun KemsuButton(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    secondary: Boolean = false,
    emphasizeDisabled: Boolean = false,
    destructive: Boolean = false,
    loading: Boolean = false
) {
    val palette = MaterialTheme.colorScheme
    val colors = LocalKemsuColors.current
    val containerColor = when {
        destructive && secondary -> colors.logoutContainer
        destructive -> palette.error
        secondary -> palette.primaryContainer
        else -> palette.secondary
    }
    val contentColor = when {
        destructive && secondary -> colors.logoutContent
        destructive -> palette.onError
        secondary -> palette.onPrimaryContainer
        else -> palette.onSecondary
    }
    val dimAction = !enabled && !loading && (emphasizeDisabled || (!secondary && !destructive))
    Button(
        onClick = onClick,
        modifier = modifier.then(if (dimAction) Modifier.alpha(colors.disabledActionAlpha) else Modifier),
        enabled = enabled && !loading,
        shape = KemsuShape.Button,
        contentPadding = PaddingValues(
            horizontal = KemsuDimensions.ButtonHorizontal,
            vertical = KemsuDimensions.ButtonVertical
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = if (dimAction || loading) containerColor else Color.Unspecified,
            disabledContentColor = if (dimAction || loading) contentColor else Color.Unspecified
        )
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.padding(end = KemsuDimensions.RowGap).size(KemsuDimensions.ButtonProgress),
                color = contentColor,
                strokeWidth = 2.dp
            )
        }
        // Material Surface reserves a 48 dp touch target outside the visible button.
        Box(
            Modifier.weight(1f, fill = false).heightIn(
                min = KemsuDimensions.ButtonHeight - KemsuDimensions.ButtonVertical * 2
            ),
            contentAlignment = Alignment.Center
        ) {
            Text(title, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun KemsuTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    interactionSource: MutableInteractionSource? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    minHeight: Dp = KemsuDimensions.SearchFieldHeight
) {
    val palette = MaterialTheme.colorScheme
    val interaction = interactionSource ?: remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val outline = when {
        isError -> palette.error
        enabled && focused -> palette.primary
        else -> palette.outlineVariant
    }
    val inputStyle = KemsuText.Body.copy(color = if (enabled) palette.onSurface else palette.onSurfaceVariant)
    Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.LabelGap)) {
        label?.invoke()
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier.semantics {
                if (isError) this.error("Ошибка ввода")
            },
            enabled = enabled,
            textStyle = inputStyle,
            singleLine = singleLine,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            interactionSource = interaction,
            cursorBrush = SolidColor(if (isError) palette.error else palette.primary),
            decorationBox = { input ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = minHeight)
                        .background(palette.surfaceContainerLow, KemsuShape.Field)
                        .border(KemsuDimensions.Border, outline, KemsuShape.Field)
                        .padding(
                            start = KemsuDimensions.FieldInset,
                            end = if (trailingIcon == null) KemsuDimensions.FieldInset else 0.dp
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompositionLocalProvider(LocalContentColor provides palette.onSurfaceVariant) {
                        if (leadingIcon != null) {
                            Box(Modifier.padding(end = KemsuDimensions.FieldGap)) { leadingIcon() }
                        }
                        Box(
                            Modifier.weight(1f).padding(vertical = KemsuDimensions.RowGap),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (value.isEmpty()) placeholder?.invoke()
                            input()
                        }
                        trailingIcon?.invoke()
                    }
                }
            }
        )
        supportingText?.invoke()
    }
}

// A cached software shadow keeps the CSS offset and blur on API 24–27 as well.
private fun Modifier.menuShadow(shadowColor: Color) = drawWithCache {
    val inset = KemsuDimensions.MenuShadowSpace.toPx()
    val radius = KemsuDimensions.CardRadius.toPx()
    val bitmap = Bitmap.createBitmap(
        size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888
    )
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        setShadowLayer(
            KemsuDimensions.MenuShadowBlur.toPx(), 0f, KemsuDimensions.MenuShadowOffset.toPx(), shadowColor.toArgb()
        )
    }
    Canvas(bitmap).drawRoundRect(inset, inset, size.width - inset, size.height - inset, radius, radius, paint)
    val image = bitmap.asImageBitmap()
    onDrawBehind { drawImage(image) }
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
    var expanded by remember(enabled) { mutableStateOf(false) }
    val palette = MaterialTheme.colorScheme
    val colors = LocalKemsuColors.current
    val container = if (highlighted && enabled) palette.primaryContainer else colors.selectorContainer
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
            modifier = Modifier.fillMaxWidth().semantics {
                stateDescription = if (expanded) "Список раскрыт" else "Список свёрнут"
            },
            shape = KemsuShape.Field,
            color = container,
            contentColor = tint,
            border = BorderStroke(KemsuDimensions.Border, colors.selectorOutline)
        ) {
            Row(
                Modifier.heightIn(min = KemsuDimensions.ChoiceHeight)
                    .padding(horizontal = KemsuDimensions.FieldInset, vertical = KemsuDimensions.SmallGap),
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.FieldGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    if (valueLabel != null) Text(valueLabel, style = KemsuText.Meta)
                }
                KemsuLineIcon(KemsuIcon.Down, Modifier.size(KemsuDimensions.ChevronIcon))
            }
        }
        val anchorInset = (KemsuDimensions.TouchTarget - KemsuDimensions.ChoiceHeight) / 2
        val shadowSpace = KemsuDimensions.MenuShadowSpace
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
            offset = DpOffset(-shadowSpace, -shadowSpace - anchorInset),
            modifier = Modifier.width(width + shadowSpace * 2)
                .pointerInput(shadowSpace) {
                    val margin = shadowSpace.toPx()
                    awaitEachGesture {
                        val point = awaitFirstDown(requireUnconsumed = false).position
                        if (point.x < margin || point.x > size.width - margin ||
                            point.y < margin || point.y > size.height - margin
                        ) expanded = false
                    }
                }
                .menuShadow(LocalKemsuColors.current.menuShadow)
                .padding(shadowSpace)
                .heightIn(max = KemsuDimensions.MenuMaxHeight)
                .clip(KemsuShape.Card)
                .background(palette.surface)
                .border(KemsuDimensions.Border, palette.outlineVariant, KemsuShape.Card)
                .layout { measurable, constraints ->
                    // Material 3 1.3.2 adds 8 dp above and below its scrollable column.
                    val trim = (8.dp - KemsuDimensions.MenuInset).roundToPx()
                    val child = measurable.measure(constraints.copy(
                        minHeight = 0, maxHeight = constraints.maxHeight + 2 * trim
                    ))
                    layout(child.width, (child.height - 2 * trim).coerceAtLeast(constraints.minHeight)) {
                        child.placeRelative(0, -trim)
                    }
                },
            shape = RectangleShape,
            containerColor = Color.Transparent,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            for (option in options) {
                val active = option == value
                Text(
                    optionLabel(option),
                    modifier = Modifier.fillMaxWidth()
                        .background(if (active) palette.primaryContainer else Color.Transparent)
                        .semantics { selected = active }
                        .clickable(enabled = enabled, role = Role.Button) {
                            expanded = false
                            onSelect(option)
                        }
                        .padding(
                            horizontal = KemsuDimensions.MenuItemHorizontal,
                            vertical = KemsuDimensions.MenuItemVertical
                        ),
                    style = KemsuText.Meta,
                    color = if (active) palette.onPrimaryContainer else palette.onSurface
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
internal fun AgendaBadgeRow(
    type: (@Composable () -> Unit)?,
    room: (@Composable () -> Unit)?
) {
    if (type == null && room == null) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < KemsuDimensions.AgendaBadgeRowMinWidth * LocalDensity.current.fontScale
        when {
            type == null -> Box(Modifier.align(Alignment.TopEnd)) { room?.invoke() }
            room == null -> type()
            narrow -> Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap)
            ) {
                type()
                Box(Modifier.align(Alignment.End)) { room() }
            }
            else -> {
                val typeLimit = maxWidth * 0.4f
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.widthIn(max = typeLimit).padding(end = KemsuDimensions.AgendaBadgeGap)) { type() }
                    Box(Modifier.weight(1f, fill = false)) { room() }
                }
            }
        }
    }
}

@Composable
internal fun KemsuLessonBadge(type: String) {
    val colors = LocalKemsuColors.current.forLesson(type)
    val label = when (type.trim().trimEnd('.').lowercase()) {
        "лекция", "лек" -> "Лек"
        "практика", "пр" -> "Пр"
        "лабораторная работа", "лаб" -> "Лаб"
        "курсовая работа" -> "Курс"
        else -> type
    }
    KemsuBadge(label, colors.container, colors.content)
}

@Composable
internal fun KemsuBadge(
    label: String,
    background: Color,
    foreground: Color,
    modifier: Modifier = Modifier,
    icon: KemsuIcon? = null
) {
    Surface(modifier, shape = KemsuShape.Badge, color = background, contentColor = foreground) {
        Row(
            Modifier.padding(
                horizontal = KemsuDimensions.AgendaBadgeHorizontal,
                vertical = KemsuDimensions.AgendaBadgeVertical
            ),
            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap),
            verticalAlignment = Alignment.CenterVertically
        ) {
            icon?.let { KemsuLineIcon(it, Modifier.size(KemsuDimensions.LessonIcon)) }
            Text(label, style = KemsuText.AgendaBadge)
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
    val timeWidth = agendaTimeColumnWidth(LocalDensity.current.fontScale)
    val inset = KemsuDimensions.Border + KemsuDimensions.AgendaInset
    KemsuCard(
        modifier = modifier.heightIn(min = KemsuDimensions.AgendaCardMinHeight),
        contentPadding = PaddingValues(0.dp)
    ) {
        Box(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = KemsuDimensions.AgendaCardMinHeight)
                    .drawBehind {
                        if (progress != null) {
                            drawRect(colors.lessonProgress, size = Size(size.width * progress, size.height))
                        }
                    }
                    .padding(inset),
                horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.width(timeWidth), contentAlignment = Alignment.Center) { time() }
                Column(
                    Modifier.weight(1f).padding(start = KemsuDimensions.AccentWidth + KemsuDimensions.AgendaInfoInset),
                    content = content
                )
            }
            // Stretch the stripe over the final inner height of the card, including adaptive growth.
            Box(
                Modifier.matchParentSize().drawBehind {
                    val top = inset.toPx()
                    val height = (size.height - top * 2).coerceAtLeast(0f)
                    drawRect(
                        color = accent,
                        topLeft = Offset(inset.toPx() + timeWidth.toPx() + KemsuDimensions.Gap.toPx(), top),
                        size = Size(KemsuDimensions.AccentWidth.toPx(), height)
                    )
                }
            )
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
    val colors = LocalKemsuColors.current
    val container = when {
        selected -> colors.selectedDate
        today -> colors.todayContainer
        else -> palette.surfaceContainerLow
    }
    val content = when {
        selected -> palette.onSecondaryContainer
        today -> colors.todayContent
        else -> palette.onSurface
    }
    val selectedOutline = if (selected && today) Modifier.border(2.dp, content, KemsuShape.Date)
        else Modifier
    Column(
        modifier.heightIn(min = KemsuDimensions.DateHeight).clip(KemsuShape.Date)
            .background(container).then(selectedOutline).selectable(selected, role = Role.Button, onClick = onClick)
            .padding(vertical = KemsuDimensions.DatePadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(weekday, color = content, style = KemsuText.Weekday)
        Text(day, color = content, style = KemsuText.DayNumber)
    }
}

@Composable
internal fun KemsuSegmentedControl(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap),
        content = content
    )
}

@Composable
internal fun RowScope.KemsuSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    icon: KemsuIcon? = null
) {
    val palette = MaterialTheme.colorScheme
    val contentColor = if (selected) palette.onSecondaryContainer else palette.onSurface
    Row(
        Modifier.weight(1f).fillMaxHeight()
            .selectable(selected, role = Role.Tab, onClick = onClick)
            // Include the existing search margins in the target without enlarging the fill.
            .padding(top = KemsuDimensions.SearchFilterGap, bottom = KemsuDimensions.SearchResultsGap)
            .clip(KemsuShape.Segment)
            .background(if (selected) palette.secondaryContainer else palette.surfaceContainerLow)
            .padding(vertical = KemsuDimensions.RowGap),
        horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon?.let { KemsuLineIcon(it, tint = contentColor) }
        Text(label, color = contentColor, style = KemsuText.SegmentLabel, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun DirectoryRow(
    institute: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    val row: @Composable () -> Unit = {
        val border = if (institute) KemsuDimensions.Border else 0.dp
        Row(
            modifier.fillMaxWidth()
                .heightIn(min = if (institute) KemsuDimensions.InstituteHeight
                    else KemsuDimensions.DirectoryHeight - KemsuDimensions.Border)
                .padding(
                    horizontal = KemsuDimensions.DirectoryInset + border,
                    vertical = if (institute) KemsuDimensions.InstituteVertical + border else KemsuDimensions.SmallGap
                ),
            horizontalArrangement = Arrangement.spacedBy(
                if (institute) KemsuDimensions.InstituteGap else KemsuDimensions.RowGap
            ),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
    if (institute) {
        KemsuCard(
            Modifier.fillMaxWidth().padding(bottom = KemsuDimensions.Gap),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = KemsuShape.Field,
            contentPadding = PaddingValues(0.dp)
        ) { row() }
    } else {
        Column(Modifier.fillMaxWidth()) {
            row()
            HorizontalDivider(thickness = KemsuDimensions.Border, color = LocalKemsuColors.current.listDivider)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KemsuDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
    centerActions: Boolean = false
) {
    val palette = MaterialTheme.colorScheme
    val dismiss = dismissButton
    val actions: @Composable () -> Unit = if (centerActions && dismiss != null) {
        {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(
                    KemsuDimensions.RowGap, Alignment.CenterHorizontally
                ),
                verticalArrangement = Arrangement.spacedBy(KemsuDimensions.RowGap)
            ) {
                dismiss()
                confirmButton()
            }
        }
    } else confirmButton
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = actions,
        dismissButton = if (centerActions) null else dismissButton,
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
