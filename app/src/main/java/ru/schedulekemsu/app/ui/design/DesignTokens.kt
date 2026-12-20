package ru.schedulekemsu.app.ui.design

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

private val Accent = Color(0xFF3F72AF)
private val Ink = Color(0xFF112D4E)
private val Muted = Color(0xFF536881)
private val PaleBlue = Color(0xFFDBE2EF)
private val TintedWhite = Color(0xFFEDF1F7)
private val PaleBorder = Color(0xFFD3DDEA)
private val DarkSurface = Color(0xFF121D28)
private val DarkRaised = Color(0xFF182735)
private val DarkBlue = Color(0xFF103452)
private val DarkBorder = Color(0xFF375062)
private val DarkInk = Color(0xFFF2F9FF)
private val DarkMuted = Color(0xFFB1C7D4)
private val DarkLink = Color(0xFFBBE1FA)

internal val KemsuLightScheme = lightColorScheme(
    primary = Accent, onPrimary = Color.White,
    primaryContainer = PaleBlue, onPrimaryContainer = Accent,
    secondary = Accent, onSecondary = Color.White,
    secondaryContainer = Accent, onSecondaryContainer = Color.White,
    tertiary = Color(0xFF51691D), onTertiary = Color.White,
    tertiaryContainer = PaleBlue, onTertiaryContainer = Ink,
    background = Color(0xFFF9F7F7), onBackground = Ink,
    surface = Color.White, onSurface = Ink,
    surfaceVariant = TintedWhite, onSurfaceVariant = Muted,
    surfaceContainerLowest = Color.White, surfaceContainerLow = TintedWhite,
    surfaceContainer = TintedWhite, surfaceContainerHigh = PaleBlue,
    surfaceContainerHighest = Color(0xFFCDDFF0),
    outline = Color(0xFF698299), outlineVariant = PaleBorder,
    inverseSurface = Ink, inverseOnSurface = TintedWhite, inversePrimary = DarkLink,
    surfaceTint = Accent, scrim = Color(0xFF0A1017),
    error = Color(0xFFB3261E), onError = Color.White,
    errorContainer = Color(0xFFFCE6E4), onErrorContainer = Color(0xFF81201C)
)

internal val KemsuDarkScheme = darkColorScheme(
    primary = DarkLink, onPrimary = DarkBlue,
    primaryContainer = DarkBlue, onPrimaryContainer = DarkLink,
    secondary = PaleBlue, onSecondary = DarkBlue,
    secondaryContainer = Color(0xFF20699C), onSecondaryContainer = Color.White,
    tertiary = Color(0xFFC7E57D), onTertiary = Color(0xFF263509),
    tertiaryContainer = DarkBlue, onTertiaryContainer = DarkLink,
    background = Color(0xFF0A1017), onBackground = DarkInk,
    surface = DarkSurface, onSurface = DarkInk,
    surfaceVariant = DarkRaised, onSurfaceVariant = DarkMuted,
    surfaceContainerLowest = Color(0xFF080E14), surfaceContainerLow = DarkRaised,
    surfaceContainer = DarkRaised, surfaceContainerHigh = DarkBlue,
    surfaceContainerHighest = Color(0xFF25425A),
    outline = Color(0xFF859FB2), outlineVariant = DarkBorder,
    inverseSurface = DarkInk, inverseOnSurface = DarkSurface, inversePrimary = Accent,
    surfaceTint = DarkLink, scrim = Color(0xFF060A10),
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
    val roomContainer: Color,
    val roomContent: Color,
    val lessonProgress: Color,
    val todayContainer: Color,
    val todayContent: Color,
    val lecture: LessonColors,
    val practice: LessonColors,
    val lab: LessonColors = practice,
    val coursework: LessonColors,
    val otherLesson: LessonColors
)

internal val KemsuLightColors = KemsuColors(
    header = Accent,
    headerContent = Color.White,
    headerSubtitle = Color.White,
    headerControl = Color(0xFF5486C1),
    roomContainer = PaleBlue,
    roomContent = Ink,
    lessonProgress = Color(0xFFDCEBFA),
    todayContainer = Color(0xFFB9D2ED),
    todayContent = Ink,
    lecture = LessonColors(Color(0xFF8377B8), Color(0xFFEDE8FA), Color(0xFF51417E)),
    practice = LessonColors(Color(0xFF1396AE), Color(0xFFD8F4F8), Color(0xFF075669)),
    coursework = LessonColors(Color(0xFFA3C73B), Color(0xFFF9ECD2), Color(0xFF6C4912)),
    otherLesson = LessonColors(Muted, TintedWhite, Muted)
)

internal val KemsuDarkColors = KemsuColors(
    header = Color(0xFF0C2942),
    headerContent = KemsuLightColors.headerContent,
    headerSubtitle = KemsuLightColors.headerSubtitle,
    headerControl = Color(0xFF194668),
    roomContainer = DarkBlue,
    roomContent = DarkLink,
    lessonProgress = DarkBlue,
    todayContainer = PaleBlue,
    todayContent = Ink,
    lecture = LessonColors(Color(0xFFA6A0D1), Color(0xFF342C4C), Color(0xFFE0D5FF)),
    practice = LessonColors(Color(0xFF29BDD6), Color(0xFF143741), Color(0xFFA2EBF5)),
    coursework = LessonColors(Color(0xFFA3C73B), Color(0xFF42321C), Color(0xFFFFDB99)),
    otherLesson = LessonColors(DarkMuted, DarkRaised, DarkMuted)
)

internal val LocalKemsuColors = staticCompositionLocalOf { KemsuLightColors }

internal object KemsuDimensions {
    val ScreenInset = 18.dp
    val FormInset = 20.dp
    val AuthContentWidth = 440.dp
    val AuthFieldHeight = 43.dp
    val SmallGap = 4.dp
    val Gap = 6.dp
    val SectionGap = 12.dp
    val CardInset = 14.dp
    val Border = 1.dp
    val TouchTarget = 48.dp
    val Icon = 20.dp
    val NavIndicatorWidth = 52.dp
    val NavIndicatorHeight = 34.dp
    val HeaderHeight = 73.dp
    val NavIcon = 25.dp
    val BottomBarHeight = 65.dp
    val AgendaTimeWidth = 63.dp
    val GridTimeWidth = 48.dp
    val GridCellWidth = 87.dp
    val GridCellHeight = 69.dp
    val ProfileAvatar = 64.dp
    val AccentWidth = 3.dp
    val AgendaBadgeHeight = 25.dp
    val AgendaMinHeight = 94.dp
    val AgendaInset = 10.dp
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
    val NavLabel = textStyle(12, 15)
    val AgendaTitle = LessonTitle.copy(fontSize = 16.5.sp, lineHeight = 21.sp)
    val AgendaMeta = textStyle(13, 19)
    val AgendaBadge = textStyle(12, 16, bold = true)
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