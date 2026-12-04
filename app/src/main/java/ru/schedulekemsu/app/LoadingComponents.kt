package ru.schedulekemsu.app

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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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

@Composable
internal fun LoadingHint(text: String) {
    Text(
        text, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
    )
}

@Composable
internal fun ScheduleAgendaSkeleton() {
    KemsuShimmer {
        Column(verticalArrangement = Arrangement.spacedBy(11.dp)) {
            KemsuCard(
                Modifier.fillMaxWidth(), containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = KemsuShape.Compact,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = KemsuDimensions.Gap)
            ) {
                LoadingHint("Загружаем расписание…")
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                KemsuSkeleton(Modifier.width(136.dp).height(20.dp))
                KemsuSkeleton(Modifier.width(44.dp).height(13.dp))
            }
            repeat(3) {
                Row(Modifier.fillMaxWidth()) {
                    SkeletonSlotTime()
                    KemsuCard(
                        Modifier.weight(1f).heightIn(min = 85.dp),
                        contentPadding = PaddingValues(KemsuDimensions.CardInset, 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        KemsuSkeleton(Modifier.width(65.dp).height(KemsuDimensions.BadgeHeight), KemsuShape.Compact)
                        KemsuSkeleton(Modifier.fillMaxWidth(0.82f).height(18.dp))
                        KemsuSkeleton(Modifier.fillMaxWidth(0.52f).height(12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SkeletonSlotTime() {
    Column(
        Modifier.width(KemsuDimensions.AgendaTimeWidth).padding(top = 8.dp, end = 5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        KemsuSkeleton(Modifier.fillMaxWidth(0.77f).height(12.dp))
        KemsuSkeleton(Modifier.fillMaxWidth(0.66f).height(11.dp))
    }
}

@Composable
internal fun DirectoryEntrySkeleton() {
    KemsuCard(
        Modifier.fillMaxWidth().heightIn(min = 58.dp),
        contentPadding = PaddingValues(start = KemsuDimensions.CardInset, end = 5.dp, top = 5.dp, bottom = 5.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                KemsuSkeleton(Modifier.fillMaxWidth(0.7f).height(18.dp))
                KemsuSkeleton(Modifier.fillMaxWidth(0.91f).height(12.dp))
            }
            KemsuSkeleton(Modifier.size(16.dp), CircleShape)
            Box(Modifier.size(KemsuDimensions.TouchTarget), contentAlignment = Alignment.Center) {
                KemsuSkeleton(Modifier.size(38.dp), KemsuShape.Card)
            }
        }
    }
}
