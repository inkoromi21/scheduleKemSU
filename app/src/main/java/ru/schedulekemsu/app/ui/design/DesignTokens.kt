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
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.schedulekemsu.app.R

@Immutable
internal data class LessonColors(val accent: Color, val container: Color, val content: Color)

private fun lessonColors(tag: Color, content: Color = tag, background: Color = tag) = LessonColors(
    accent = tag.copy(alpha = 0.72f),
    container = background.copy(alpha = 0.14f),
    content = content
)

@Immutable
internal data class KemsuColors(
    val background: Color,
    val card: Color,
    val header: Color,
    val action: Color,
    val ink: Color,
    val sub: Color,
    val fill: Color,
    val edge: Color,
    val roomContainer: Color,
    val link: Color,
    val todayContainer: Color,
    val logoutContainer: Color,
    val logoutContent: Color,
    val practice: LessonColors,
    val lecture: LessonColors,
    val lessonProgress: Color,
    val coursework: LessonColors,
    val logo: Color,
    val warning: Color,
    val selectorContainer: Color,
    val selectorOutline: Color,
    val selectedDate: Color = action,
    val lab: LessonColors = practice,
    val otherLesson: LessonColors = lessonColors(sub)
) {
    val menuShadow = Color(0x33000000)
    val disabledActionAlpha = 0.63f
    val disabledIconAlpha = 0.38f
    val headerContent = Color.White
    val headerSubtitle = Color.White
    val headerControl = Color(0x20FFFFFF)
    val roomContent = ink
    val todayContent = ink
    val listDivider = sub.copy(alpha = 0.22f)
    val profileDivider = sub.copy(alpha = 0.25f)
}

internal val KemsuLightColors = KemsuColors(
    background = Color(0xFFF9F7F8),
    card = Color(0xFFFFFFFF),
    header = Color(0xFF4073AB),
    action = Color(0xFF4073AB),
    ink = Color(0xFF19334C),
    sub = Color(0xFF53677B),
    fill = Color(0xFFECF1F8),
    edge = Color(0xFFCFDCED),
    roomContainer = Color(0xFFDBE4EF),
    link = Color(0xFF346699),
    todayContainer = Color(0xFFBBD5EF),
    logoutContainer = Color(0xFFFBE6E4),
    logoutContent = Color(0xFFA32621),
    practice = lessonColors(Color(0xFF126779)),
    lecture = lessonColors(Color(0xFF69538A)),
    lessonProgress = Color(0xFFDCEBFA),
    coursework = lessonColors(Color(0xFFA3C73B), content = Color(0xFF6C4912), background = Color(0xFFF9ECD2)),
    logo = Color(0xFF123256),
    warning = Color(0xFF6C4912),
    selectorContainer = Color(0xFFECF1F8),
    selectorOutline = Color(0xFFCFDCED)
)

internal val KemsuDarkColors = KemsuColors(
    background = Color(0xFF191B1F),
    card = Color(0xFF25282D),
    header = Color(0xFF304461),
    action = Color(0xFF486C98),
    ink = Color(0xFFE6E6E9),
    sub = Color(0xFFACADB5),
    fill = Color(0xFF25282D),
    edge = Color(0x00FFFFFF),
    roomContainer = Color(0xFF304461),
    link = Color(0xFFA3BFE4),
    todayContainer = Color(0xFF374656),
    logoutContainer = Color(0xFF432C30),
    logoutContent = Color(0xFFFFACA5),
    practice = lessonColors(Color(0xFF83C2BA)),
    lecture = lessonColors(Color(0xFFBAABD6)),
    lessonProgress = Color(0xFF303B49),
    coursework = lessonColors(Color(0xFFA3C73B), content = Color(0xFFFFDB99), background = Color(0xFF42321C)),
    logo = Color(0xFFE6E6E6),
    warning = Color(0xFFFFDB99),
    selectorContainer = Color(0xFF30343B),
    selectorOutline = Color(0xFF49515C)
)

// Material text actions and focus use link. Filled actions use secondary.
internal val KemsuLightScheme = with(KemsuLightColors) {
    lightColorScheme(
        primary = link, onPrimary = Color.White,
        primaryContainer = roomContainer, onPrimaryContainer = link,
        secondary = action, onSecondary = Color.White,
        secondaryContainer = action, onSecondaryContainer = Color.White,
        tertiary = Color(0xFF51691D), onTertiary = Color.White,
        tertiaryContainer = roomContainer, onTertiaryContainer = ink,
        background = background, onBackground = ink,
        surface = card, onSurface = ink,
        surfaceVariant = fill, onSurfaceVariant = sub,
        surfaceContainerLowest = card, surfaceContainerLow = fill,
        surfaceContainer = fill, surfaceContainerHigh = roomContainer,
        surfaceContainerHighest = Color(0xFFCDDFF0),
        outline = sub, outlineVariant = edge,
        inverseSurface = ink, inverseOnSurface = fill, inversePrimary = KemsuDarkColors.link,
        surfaceTint = action, scrim = Color(0xFF0A1017),
        error = Color(0xFFB3261E), onError = Color.White,
        errorContainer = Color(0xFFFCE6E4), onErrorContainer = Color(0xFF81201C)
    )
}

internal val KemsuDarkScheme = with(KemsuDarkColors) {
    darkColorScheme(
        primary = link, onPrimary = background,
        primaryContainer = roomContainer, onPrimaryContainer = link,
        secondary = action, onSecondary = Color.White,
        secondaryContainer = action, onSecondaryContainer = Color.White,
        tertiary = Color(0xFFC7E57D), onTertiary = Color(0xFF263509),
        tertiaryContainer = roomContainer, onTertiaryContainer = ink,
        background = background, onBackground = ink,
        surface = card, onSurface = ink,
        surfaceVariant = fill, onSurfaceVariant = sub,
        surfaceContainerLowest = background, surfaceContainerLow = fill,
        surfaceContainer = card, surfaceContainerHigh = roomContainer,
        surfaceContainerHighest = Color(0xFF435A78),
        outline = sub, outlineVariant = edge,
        inverseSurface = ink, inverseOnSurface = card, inversePrimary = KemsuLightColors.link,
        surfaceTint = action, scrim = Color(0xFF060A10),
        error = Color(0xFFFFB4AB), onError = Color(0xFF601410),
        errorContainer = Color(0xFF53221E), onErrorContainer = Color(0xFFFFDAD6)
    )
}

internal val LocalKemsuColors = staticCompositionLocalOf { KemsuLightColors }

internal object KemsuDimensions {
    val ScreenInset = 16.dp
    val FormInset = 18.dp
    val AuthContentWidth = 440.dp
    val AuthLogoWidth = 174.dp
    val AuthLogoTop = 52.dp
    val AuthLogoBottom = 28.dp
    val AuthTitleGap = 21.dp
    val AuthFieldGap = 10.dp
    val AuthHintGap = 2.dp
    val RecoveryWidth = 360.dp
    val AuthFieldHeight = 44.dp
    val SearchFieldHeight = 51.dp
    val SearchFilterGap = 7.dp
    val SearchResultsGap = 10.dp
    val DirectoryHeight = 50.dp
    val DirectoryInset = 10.dp
    val InstituteHeight = 44.dp
    val InstituteVertical = 5.dp
    val InstituteGap = 7.dp
    val GroupStart = 14.dp
    val GroupEnd = 5.dp
    val FieldInset = 11.dp
    val FieldGap = 14.dp
    val LabelGap = 5.dp
    val ButtonHeight = 43.dp
    val ButtonHorizontal = 13.dp
    val ButtonVertical = 12.dp
    val ButtonProgress = 16.dp
    val ChoiceHeight = 44.dp
    val MenuInset = 6.dp
    val MenuItemVertical = 14.dp
    val MenuItemHorizontal = 10.dp
    val MenuMaxHeight = 360.dp
    val MenuShadowOffset = 3.dp
    val MenuShadowBlur = 8.dp
    val MenuShadowSpace = MenuShadowBlur + MenuShadowOffset
    val CardRadius = 12.dp
    val SmallGap = 4.dp
    val DateGap = 5.dp
    val DateHeight = 44.dp
    val DatePadding = 6.dp
    val DateHeadingTop = 8.dp
    val DateHeadingBottom = 5.dp
    val WeekLabelGap = 4.dp
    val SourceHeight = 44.dp
    val SourceStart = 10.dp
    val SourceGap = 10.dp
    val SourceClose = 34.dp
    val SourceCloseHeight = 33.dp
    val FreeHeight = 48.dp
    val FreeInset = 9.dp
    val FreeVerticalInset = 4.dp
    val ScheduleVerticalInset = 3.dp
    val AgendaCardMinHeight = 104.dp
    val AgendaCardGap = 8.dp
    val LoadingSkeletonPrimaryHeight = 18.dp
    val LoadingSkeletonSecondaryHeight = 12.dp
    val AgendaSkeletonTypeBadgeWidth = 34.dp
    val AgendaSkeletonRoomBadgeWidth = 60.dp
    val EmptyArtWidth = 176.dp
    val EmptyArtGap = 14.dp
    val Gap = 6.dp
    val RowGap = 8.dp
    val ContentInset = 11.dp
    val SectionGap = 12.dp
    val CardInset = 12.dp
    val Border = 1.dp
    val TouchTarget = 48.dp
    // CSS measures the 12 dp gap from the painted edge, inside the Material touch target.
    private val buttonMargin = (TouchTarget - ButtonHeight) / 2
    val AuthActionGap = SectionGap - buttonMargin
    val AuthButtonGap = SectionGap - buttonMargin * 2
    val Icon = 18.dp
    val ChevronIcon = 15.dp
    val LessonIcon = 13.dp
    val AvatarIcon = 26.dp
    val HeaderHeight = 66.dp
    val HeaderControl = 35.dp
    val NavIndicatorWidth = 48.dp
    val NavIndicatorHeight = 31.dp
    val NavIconInset = 4.dp
    val NavIcon = NavIndicatorHeight - NavIconInset * 2
    val NavLabelGap = 3.dp
    val BottomBarHeight = 63.dp
    val AgendaTimeWidth = 43.dp
    val AgendaTimeGap = 2.dp
    val AgendaInset = 11.dp
    val AgendaInfoInset = 9.dp
    val AgendaTitleGap = 5.dp
    val AgendaMetaGap = 2.dp
    val AgendaBadgeHorizontal = 8.dp
    val AgendaBadgeVertical = 4.dp
    val AgendaBadgeGap = 8.dp
    val AgendaBadgeRowMinWidth = 150.dp
    val GridTimeWidth = 48.dp
    val GridCellWidth = 87.dp
    val GridCellHeight = 69.dp
    val ProfileTop = ContentInset + 3.dp
    val ProfileCardInset = CardInset + Border
    val ProfileAvatar = 58.dp
    val ProfileTextGap = 2.dp
    val ProfileDividerGap = 11.dp
    // Clickable Material surfaces reserve space around the visible 44 dp selector.
    private val choiceMargin = (TouchTarget - ChoiceHeight) / 2
    val ProfileChoiceGap = 7.dp - choiceMargin
    val ThemeVerticalInset = ProfileCardInset - choiceMargin
    val LogoutGap = SectionGap - buttonMargin
    val AccentWidth = 3.dp
}

internal fun agendaTimeColumnWidth(fontScale: Float) =
    KemsuDimensions.AgendaTimeWidth * fontScale.coerceAtLeast(1f)

internal object KemsuShape {
    val SmallPlaceholder = RoundedCornerShape(4.dp)
    val Segment = RoundedCornerShape(9.dp)
    val Compact = RoundedCornerShape(10.dp)
    val Field = RoundedCornerShape(11.dp)
    val Card = RoundedCornerShape(KemsuDimensions.CardRadius)
    val Button = Field
    val Date = Segment
    val Badge = Segment
    val Indicator = Card
    val Panel = RoundedCornerShape(15.dp)
    val Dialog = RoundedCornerShape(24.dp)
}

internal val KemsuShapes = Shapes(
    extraSmall = KemsuShape.Segment, small = KemsuShape.Compact,
    medium = KemsuShape.Card, large = KemsuShape.Panel, extraLarge = KemsuShape.Dialog
)

private val MediumWeight = FontWeight(550)
private val NunitoSans = FontFamily(
    Font(R.font.nunito_sans_400, FontWeight.Normal),
    Font(R.font.nunito_sans_550, MediumWeight),
    Font(R.font.nunito_sans_700, FontWeight.Bold)
)

private fun textStyle(
    size: Int,
    weight: FontWeight = FontWeight.Normal,
    line: Float = size * 1.28f,
    tracking: Float = 0f
) = TextStyle(
    fontFamily = NunitoSans,
    fontSynthesis = FontSynthesis.None,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    letterSpacing = tracking.sp
)

internal object KemsuText {
    val Header = textStyle(24)
    val Brand = textStyle(25)
    val EmptyDay = textStyle(26, MediumWeight)
    val DayHeading = textStyle(17, MediumWeight, tracking = -0.25f)
    val ProfileHeading = textStyle(15, MediumWeight, tracking = -0.3f)
    val AgendaTitle = textStyle(15, FontWeight.Bold, line = 19f, tracking = -0.25f)
    val AgendaTime = textStyle(16)
    val DayNumber = textStyle(15)
    val FreeTime = DayNumber
    val Body = textStyle(13)
    val Meta = textStyle(12)
    val ChoiceLabel = textStyle(11, MediumWeight)
    val AgendaBadge = textStyle(11)
    val Weekday = textStyle(10)
    val GroupDetail = Weekday
    val NavLabel = AgendaBadge
    val SegmentLabel = Meta
    val AgendaMeta = Meta
    val LessonTitle = AgendaTitle
    val Room = AgendaBadge
    val Badge = AgendaBadge
    val BrandSubtitle = Body
    val DetailTitle = Header
    val CalendarTitle = textStyle(20, MediumWeight)
    val GridTitle = textStyle(11, FontWeight.Bold)
    val GridLabel = textStyle(9, FontWeight.Bold)
}

internal val KemsuTypography = with(KemsuText) {
    Typography(
        displayLarge = Brand,
        displayMedium = textStyle(32),
        displaySmall = textStyle(28),
        headlineLarge = Brand,
        headlineMedium = Header,
        headlineSmall = DetailTitle,
        titleLarge = CalendarTitle,
        titleMedium = ProfileHeading,
        titleSmall = LessonTitle,
        bodyLarge = Body,
        bodyMedium = Body,
        bodySmall = Meta,
        labelLarge = Body,
        labelMedium = ChoiceLabel,
        labelSmall = Badge
    )
}

internal fun KemsuColors.forLesson(type: String?): LessonColors = when (type?.trim()?.trimEnd('.')?.lowercase()) {
    "лекция", "лек" -> lecture
    "практика", "пр" -> practice
    "лабораторная работа", "лаб" -> lab
    "курсовая работа" -> coursework
    else -> otherLesson
}