package ru.schedulekemsu.app.ui.design

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

private val LocalShimmerProgress = staticCompositionLocalOf<State<Float>?> { null }

@Composable
internal fun KemsuShimmer(active: Boolean = true, content: @Composable () -> Unit) {
    val progress = if (active) {
        val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
        if (lifecycle.isAtLeast(Lifecycle.State.RESUMED) && rememberShimmerEnabled()) {
            rememberInfiniteTransition(label = "Skeleton").animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(durationMillis = 1350, easing = LinearEasing)),
                label = "Shimmer"
            )
        } else null
    } else null
    CompositionLocalProvider(LocalShimmerProgress provides progress, content = content)
}

@Composable
private fun rememberShimmerEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    val setting = Settings.Global.ANIMATOR_DURATION_SCALE
    fun enabled() = Settings.Global.getFloat(resolver, setting, 1f) > 0f

    var allowed by remember(resolver) { mutableStateOf(enabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { allowed = enabled() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(setting), false, observer)
        allowed = enabled()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return allowed
}

@Composable
internal fun KemsuSkeleton(modifier: Modifier, shape: Shape = KemsuShape.SmallPlaceholder) {
    val progress = LocalShimmerProgress.current
    val palette = MaterialTheme.colorScheme
    val base = palette.surfaceContainerHigh
    val highlight = palette.surfaceContainerHighest
    Box(
        modifier.clip(shape).drawWithCache {
            onDrawBehind {
                val phase = progress?.value
                if (phase == null || size.width == 0f) {
                    drawRect(base)
                } else {
                    val band = size.width * 0.6f
                    val offset = (size.width + 2 * band) * phase - band
                    drawRect(
                        Brush.linearGradient(
                            colors = listOf(base, highlight, base),
                            start = Offset(offset - band, 0f),
                            end = Offset(offset + band, size.height * 0.25f)
                        )
                    )
                }
            }
        }.clearAndSetSemantics {}
    )
}

@Composable
internal fun rememberLoadingReveal(loading: Boolean): Modifier {
    val alpha = animateFloatAsState(
        targetValue = if (loading) 0f else 1f,
        animationSpec = tween(160),
        label = "Loaded content"
    )
    return Modifier.graphicsLayer { this.alpha = alpha.value }
}

internal fun Modifier.loadingSemantics(active: Boolean, description: String): Modifier =
    if (!active) this else semantics {
        stateDescription = description
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }

@Composable
internal fun KemsuLoadingSkeleton(modifier: Modifier = Modifier) {
    KemsuShimmer {
        Column(
            modifier.fillMaxWidth().loadingSemantics(true, "Загрузка"),
            verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
        ) {
            KemsuSkeleton(Modifier.fillMaxWidth(0.75f).height(KemsuDimensions.LoadingSkeletonPrimaryHeight))
            KemsuSkeleton(Modifier.fillMaxWidth(0.5f).height(KemsuDimensions.LoadingSkeletonSecondaryHeight))
        }
    }
}

@Composable
internal fun ScheduleAgendaSkeleton(showGroup: Boolean = false) {
    val density = LocalDensity.current
    val dateHeight = with(density) { KemsuText.DayHeading.lineHeight.toDp() }
    val badgeHeight = with(density) { KemsuText.AgendaBadge.lineHeight.toDp() } +
        KemsuDimensions.AgendaBadgeVertical * 2
    val titleHeight = with(density) { KemsuText.AgendaTitle.lineHeight.toDp() }
    val metaHeight = with(density) { KemsuText.AgendaMeta.lineHeight.toDp() }
    KemsuShimmer {
        Column(Modifier.fillMaxWidth().loadingSemantics(true, "Загрузка расписания")) {
            KemsuSkeleton(
                Modifier.padding(
                    top = KemsuDimensions.DateHeadingTop, bottom = KemsuDimensions.DateHeadingBottom
                ).fillMaxWidth(0.52f).height(dateHeight)
            )
            Column(verticalArrangement = Arrangement.spacedBy(KemsuDimensions.AgendaCardGap)) {
                repeat(3) { index ->
                    KemsuLessonCard(
                        type = null, progress = null, time = { SkeletonSlotTime() }, modifier = Modifier.fillMaxWidth()
                    ) {
                        AgendaBadgeRow(
                            type = {
                                KemsuSkeleton(
                                    Modifier.width(KemsuDimensions.AgendaSkeletonTypeBadgeWidth).height(badgeHeight),
                                    KemsuShape.Badge
                                )
                            },
                            room = {
                                KemsuSkeleton(
                                    Modifier.width(KemsuDimensions.AgendaSkeletonRoomBadgeWidth).height(badgeHeight),
                                    KemsuShape.Badge
                                )
                            }
                        )
                        Column(Modifier.padding(vertical = KemsuDimensions.AgendaTitleGap)) {
                            val lines = if (index == 1) 2 else 1
                            repeat(lines) { line ->
                                KemsuSkeleton(
                                    Modifier.fillMaxWidth(if (line == 0) 0.82f else 0.56f).height(titleHeight)
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(KemsuDimensions.SmallGap),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            KemsuSkeleton(Modifier.size(KemsuDimensions.LessonIcon), CircleShape)
                            KemsuSkeleton(Modifier.fillMaxWidth(0.52f).height(metaHeight))
                        }
                        if (showGroup) {
                            KemsuSkeleton(
                                Modifier.padding(top = KemsuDimensions.AgendaMetaGap)
                                    .fillMaxWidth(0.36f).height(metaHeight)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkeletonSlotTime() {
    val density = LocalDensity.current
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(KemsuDimensions.AgendaTimeGap)
    ) {
        KemsuSkeleton(Modifier.fillMaxWidth(0.9f).height(with(density) { KemsuText.AgendaTime.lineHeight.toDp() }))
        KemsuSkeleton(Modifier.fillMaxWidth(0.78f).height(with(density) { KemsuText.AgendaMeta.lineHeight.toDp() }))
    }
}

@Composable
internal fun DirectoryEntrySkeleton(institute: Boolean) {
    val lineHeight = with(LocalDensity.current) { KemsuText.Body.lineHeight.toDp() }
    DirectoryRow(institute = institute) {
        KemsuSkeleton(Modifier.size(KemsuDimensions.Icon), if (institute) KemsuShape.SmallPlaceholder else CircleShape)
        Column(Modifier.weight(1f)) {
            KemsuSkeleton(Modifier.fillMaxWidth(if (institute) 0.9f else 0.7f).height(lineHeight))
        }
        KemsuSkeleton(Modifier.size(KemsuDimensions.ChevronIcon))
    }
}
