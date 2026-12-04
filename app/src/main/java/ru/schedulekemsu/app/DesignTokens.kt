package ru.schedulekemsu.app

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Brand = Color(0xFFBCD6EC)
private val Today = Color(0xFFBAA9D7)
private val Accent = Color(0xFF365472)
private val Ink = Color(0xFF23223B)
private val Muted = Color(0xFF5D6172)
private val PaleBlue = Color(0xFFDCEBF7)
private val TintedWhite = Color(0xFFF8F8FC)
private val PaleBorder = Color(0xFFE2E2ED)
private val DarkSurface = Color(0xFF191828)
private val DarkRaised = Color(0xFF222137)
private val DarkBlue = Color(0xFF2C4157)
private val DarkBorder = Color(0xFF44415A)
private val DarkInk = Color(0xFFF2F0FF)
private val DarkMuted = Color(0xFFC1BED5)
private val DarkLink = Color(0xFFBCD6EC)

internal val KemsuLightScheme = lightColorScheme(
    primary = Accent, onPrimary = Color.White,
    primaryContainer = PaleBlue, onPrimaryContainer = Accent,
    secondary = Accent, onSecondary = Color.White,
    secondaryContainer = Brand, onSecondaryContainer = Ink,
    tertiary = Color(0xFF51691D), onTertiary = Color.White,
    tertiaryContainer = Today, onTertiaryContainer = Ink,
    background = Color.White, onBackground = Ink,
    surface = Color.White, onSurface = Ink,
    surfaceVariant = TintedWhite, onSurfaceVariant = Muted,
    surfaceContainerLowest = Color.White, surfaceContainerLow = TintedWhite,
    surfaceContainer = TintedWhite, surfaceContainerHigh = PaleBlue,
    surfaceContainerHighest = Color(0xFFCDDFF0),
    outline = Color(0xFF78768C), outlineVariant = PaleBorder,
    inverseSurface = Ink, inverseOnSurface = TintedWhite, inversePrimary = DarkLink,
    surfaceTint = Accent, scrim = Color(0xFF18152C),
    error = Color(0xFFB3261E), onError = Color.White,
    errorContainer = Color(0xFFFCE6E4), onErrorContainer = Color(0xFF81201C)
)

internal val KemsuDarkScheme = darkColorScheme(
    primary = DarkLink, onPrimary = DarkBlue,
    primaryContainer = DarkBlue, onPrimaryContainer = DarkLink,
    secondary = PaleBlue, onSecondary = DarkBlue,
    secondaryContainer = Brand, onSecondaryContainer = Ink,
    tertiary = Color(0xFFC7E57D), onTertiary = Color(0xFF263509),
    tertiaryContainer = Today, onTertiaryContainer = Ink,
    background = DarkSurface, onBackground = DarkInk,
    surface = DarkSurface, onSurface = DarkInk,
    surfaceVariant = DarkRaised, onSurfaceVariant = DarkMuted,
    surfaceContainerLowest = Color(0xFF131221), surfaceContainerLow = DarkRaised,
    surfaceContainer = DarkRaised, surfaceContainerHigh = DarkBlue,
    surfaceContainerHighest = Color(0xFF374E65),
    outline = Color(0xFF928EA9), outlineVariant = DarkBorder,
    inverseSurface = DarkInk, inverseOnSurface = DarkSurface, inversePrimary = Accent,
    surfaceTint = DarkLink, scrim = Color(0xFF0B0A15),
    error = Color(0xFFFFB4AB), onError = Color(0xFF601410),
    errorContainer = Color(0xFF53221E), onErrorContainer = Color(0xFFFFDAD6)
)

@Immutable
internal data class LessonColors(val accent: Color, val container: Color, val content: Color)

@Immutable
internal data class KemsuColors(
    val header: Color,
    val headerContent: Color,
    val headerSubtitle: Color,
    val headerControl: Color,
    val brandMuted: Color,
    val brandLime: Color,
    val onBrandLime: Color,
    val brandCyan: Color,
    val lecture: LessonColors,
    val practice: LessonColors,
    val lab: LessonColors,
    val coursework: LessonColors,
    val otherLesson: LessonColors
)

internal val KemsuLightColors = KemsuColors(
    header = Brand,
    headerContent = Ink,
    headerSubtitle = Ink,
    headerControl = Color(0xFFA4BED8),
    brandMuted = Color(0xFF8C86B7),
    brandLime = Color(0xFFA3C73B),
    onBrandLime = Color(0xFF344615),
    brandCyan = Color(0xFF29BDD6),
    lecture = LessonColors(Color(0xFFA3C73B), Color(0xFFEAF3D4), Color(0xFF344615)),
    practice = LessonColors(Color(0xFF29BDD6), Color(0xFFDEF7FB), Color(0xFF155567)),
    lab = LessonColors(Color(0xFF8C86B7), Color(0xFFF0EDF9), Color(0xFF49406B)),
    coursework = LessonColors(Color(0xFFA3C73B), Color(0xFFF9ECD2), Color(0xFF6C4912)),
    otherLesson = LessonColors(Muted, TintedWhite, Muted)
)

internal val KemsuDarkColors = KemsuColors(
    header = KemsuLightColors.header,
    headerContent = KemsuLightColors.headerContent,
    headerSubtitle = KemsuLightColors.headerSubtitle,
    headerControl = KemsuLightColors.headerControl,
    brandMuted = Color(0xFF8C86B7),
    brandLime = Color(0xFFA3C73B),
    onBrandLime = Color(0xFF344615),
    brandCyan = Color(0xFF29BDD6),
    lecture = LessonColors(Color(0xFFA3C73B), Color(0xFF2C391C), Color(0xFFD4EEA7)),
    practice = LessonColors(Color(0xFF29BDD6), Color(0xFF143741), Color(0xFFA2EBF5)),
    lab = LessonColors(Color(0xFFA6A0D1), Color(0xFF342C4C), Color(0xFFE0D5FF)),
    coursework = LessonColors(Color(0xFFA3C73B), Color(0xFF42321C), Color(0xFFFFDB99)),
    otherLesson = LessonColors(DarkMuted, DarkRaised, DarkMuted)
)

internal val LocalKemsuColors = staticCompositionLocalOf { KemsuLightColors }

internal object KemsuDimensions {
    val ScreenInset = 18.dp
    val FormInset = 20.dp
    val AuthContentWidth = 440.dp
    val AuthHeaderHeight = 202.dp
    val AuthFieldHeight = 43.dp
    val SmallGap = 4.dp
    val Gap = 6.dp
    val SectionGap = 12.dp
    val CardInset = 14.dp
    val Border = 1.dp
    val TouchTarget = 48.dp
    val Icon = 20.dp
    val NavIndicatorWidth = 42.dp
    val NavIndicatorHeight = 27.dp
    val HeaderHeight = 73.dp
    val BottomBarHeight = 55.dp
    val AgendaTimeWidth = 51.dp
    val GridTimeWidth = 48.dp
    val GridCellWidth = 87.dp
    val GridCellHeight = 69.dp
    val ProfileAvatar = 64.dp
    val AccentWidth = 3.dp
    val BadgeHeight = 21.dp
}

internal object KemsuShape {
    val SmallPlaceholder = RoundedCornerShape(4.dp)
    val Segment = RoundedCornerShape(9.dp)
    val Compact = RoundedCornerShape(10.dp)
    val Field = RoundedCornerShape(11.dp)
    val Card = RoundedCornerShape(12.dp)
    val Indicator = RoundedCornerShape(13.dp)
    val Panel = RoundedCornerShape(15.dp)
    val Dialog = RoundedCornerShape(24.dp)
    val Sheet = RoundedCornerShape(topStart = 25.dp, topEnd = 25.dp)
}

internal val KemsuShapes = Shapes(
    extraSmall = KemsuShape.Segment, small = KemsuShape.Compact,
    medium = KemsuShape.Card, large = KemsuShape.Panel, extraLarge = KemsuShape.Dialog
)

private fun textStyle(size: Int, line: Int, bold: Boolean = false) = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
    letterSpacing = 0.sp
)

internal object KemsuText {
    val Header = textStyle(27, 32, bold = true)
    val Brand = textStyle(41, 43, bold = true)
    val BrandSubtitle = textStyle(13, 18, bold = true)
    val DetailTitle = textStyle(24, 28, bold = true)
    val CalendarTitle = textStyle(20, 24, bold = true)
    val DayHeading = textStyle(17, 20, bold = true)
    val LessonTitle = textStyle(14, 18, bold = true)
    val Room = textStyle(11, 16, bold = true)
    val Meta = textStyle(11, 16)
    val GridTitle = textStyle(11, 13, bold = true)
    val GridLabel = textStyle(9, 12, bold = true)
    val Badge = textStyle(10, 13, bold = true)
    val SegmentLabel = textStyle(12, 16)
    val NavLabel = textStyle(10, 12)
}

internal val KemsuTypography = Typography(
    displayLarge = KemsuText.Brand,
    displayMedium = textStyle(32, 38, bold = true),
    displaySmall = textStyle(28, 34, bold = true),
    headlineLarge = textStyle(28, 34, bold = true),
    headlineMedium = KemsuText.Header,
    headlineSmall = KemsuText.DetailTitle,
    titleLarge = KemsuText.CalendarTitle,
    titleMedium = KemsuText.DayHeading,
    titleSmall = KemsuText.LessonTitle,
    bodyLarge = textStyle(14, 19),
    bodyMedium = textStyle(13, 18),
    bodySmall = KemsuText.Meta,
    labelLarge = textStyle(14, 18, bold = true),
    labelMedium = textStyle(12, 16, bold = true),
    labelSmall = KemsuText.Badge
)

internal fun KemsuColors.forLesson(type: String?): LessonColors = when (type?.trim()?.trimEnd('.')?.lowercase()) {
    "лекция", "лек" -> lecture
    "практика", "пр" -> practice
    "лабораторная работа", "лаб" -> lab
    "курсовая работа" -> coursework
    else -> otherLesson
}
