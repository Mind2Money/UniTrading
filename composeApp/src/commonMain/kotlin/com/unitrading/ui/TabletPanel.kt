package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt

internal const val TabletPanelScale = .70f
internal const val TabletLargeScale = .80f
internal val LocalTabletPanelScale = staticCompositionLocalOf { TabletPanelScale }

// Store the original metrics, not a boolean. Android Popup and Dialog can install
// a fresh LocalDensity even when they inherit our other composition locals.
private val LocalPanelHost = staticCompositionLocalOf<Density?> { null }

@Composable
internal fun tabletPanelHost(): Density = LocalPanelHost.current ?: LocalDensity.current

/** Always install inside the actual window. Derive from the original density so a
 * second window (e.g. Pine inputs) gets exactly one scale, even after an IME resize. */
@Composable
internal fun TabletPanelDensity(
    enabled: Boolean = LocalTabletWorkspace.current,
    host: Density = tabletPanelHost(),
    content: @Composable () -> Unit,
) {
    if (!enabled) return content()
    val config = LocalViewConfiguration.current
    val scale = LocalTabletPanelScale.current
    val density = remember(host, scale) { Density(host.density * scale, host.fontScale) }
    val gestures = remember(config, scale) {
        object : ViewConfiguration by config {
            override val minimumTouchTargetSize = DpSize(
                maxOf(config.minimumTouchTargetSize.width, 48.dp / scale),
                maxOf(config.minimumTouchTargetSize.height, 48.dp / scale),
            )
        }
    }
    CompositionLocalProvider(LocalPanelHost provides host, LocalDensity provides density,
        LocalViewConfiguration provides gestures, content = content)
}

/** Convert to device pixels once. The outside limit also holds for fillMaxSize
 * and for children which override LocalDensity. Don't shrink a short IME viewport. */
internal fun tabletPanelLimit(availablePx: Int, designPx: Int, shortHeight: Boolean, scale: Float = TabletPanelScale): Int {
    val design = (designPx * scale).roundToInt()
    val available = if (shortHeight) availablePx else (availablePx * scale).roundToInt()
    return minOf(design, available).coerceAtLeast(0)
}

@Composable
internal fun TabletPanelContent(
    tablet: Boolean = LocalTabletWorkspace.current,
    width: Dp = 960.dp, height: Dp = 864.dp,
    host: Density = tabletPanelHost(),
    content: @Composable () -> Unit,
) {
    if (!tablet) return content()
    val scale = LocalTabletPanelScale.current
    CompositionLocalProvider(LocalDensity provides host, LocalTabletWorkspace provides true) {
        Box(Modifier.safeDrawingPadding().imePadding().wrapContentSize().layout { measurable, limits ->
            val w = tabletPanelLimit(limits.maxWidth, width.roundToPx(), false, scale)
            val h = tabletPanelLimit(limits.maxHeight, height.roundToPx(), limits.maxHeight < 480.dp.roundToPx(), scale)
            val panel = measurable.measure(limits.copy(minWidth = 0, minHeight = 0, maxWidth = w, maxHeight = h))
            layout(panel.width, panel.height) { panel.placeRelative(0, 0) }
        }, contentAlignment = Alignment.Center) {
            TabletPanelDensity(true, host, content)
        }
    }
}

@Composable
internal fun TabletPanelDialog(
    onDismissRequest: () -> Unit, properties: DialogProperties,
    tablet: Boolean = LocalTabletWorkspace.current, width: Dp = 960.dp, height: Dp = 864.dp,
    content: @Composable () -> Unit,
) {
    val host = tabletPanelHost()
    Dialog(onDismissRequest, properties) {
        TabletPanelContent(tablet, width, height, host, content)
    }
}

// Layout management, replay setup and preferences use a larger reading size.
// The chart itself and unrelated dialogs keep their own density.
@Composable
internal fun TabletLargeContent(
    tablet: Boolean, width: Dp, height: Dp, content: @Composable () -> Unit,
) {
    if (!tablet) return content()
    CompositionLocalProvider(LocalTabletPanelScale provides TabletLargeScale) {
        TabletPanelContent(true, width, height, content = content)
    }
}

@Composable
internal fun TabletLargeDialog(
    onDismissRequest: () -> Unit, properties: DialogProperties,
    tablet: Boolean = LocalTabletWorkspace.current, width: Dp = 960.dp, height: Dp = 864.dp,
    content: @Composable () -> Unit,
) {
    val host = tabletPanelHost()
    Dialog(onDismissRequest, properties) {
        CompositionLocalProvider(LocalDensity provides host) {
            TabletLargeContent(tablet, width, height, content)
        }
    }
}

@Composable
internal fun PanelViewport(tablet: Boolean, modifier: Modifier, width: Dp = 960.dp, content: @Composable BoxWithConstraintsScope.() -> Unit) {
    TabletPanelContent(tablet, width + 24.dp) {
        BoxWithConstraints(modifier, contentAlignment = Alignment.Center, content = content)
    }
}
