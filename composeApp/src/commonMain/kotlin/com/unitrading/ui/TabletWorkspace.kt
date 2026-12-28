package com.unitrading.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutPreferences

/** The workspace decides once, using the unobscured window. Dialogs must not reclassify the device. */
internal val LocalTabletWorkspace = staticCompositionLocalOf { false }

/** The host knows the size before IME padding. A raised keyboard is not a rotation. */
internal data class TabletPresentation(val portrait: Boolean, val floating: Boolean)
internal val LocalTabletPresentation = compositionLocalOf<TabletPresentation?> { null }

internal enum class TabletTier { DRAWER, SINGLE, DUAL }

// Reserve the rail, both splitters and readable panel widths before offering two docks.
// Portrait is always handled by the bottom drawer in TradingScreen.
internal fun tabletTier(width: Dp) = tabletTier(width, PANEL_RAIL.dp)

internal fun tabletTier(width: Dp, rail: Dp) = when {
    width - rail - (2 * PANEL_DIVIDER).dp - 280.dp - 272.dp >= 544.dp -> TabletTier.DUAL
    width >= 950.dp -> TabletTier.SINGLE
    else -> TabletTier.DRAWER
}

internal enum class TabletPane { ORDER, MARKET, ANALYSIS }

/** Narrow layouts have one transient slot. Never persist an orientation change as a dock preference. */
internal class TabletSlot(val tier: TabletTier, saved: DesktopLayoutPreferences, floating: Boolean) {
    var pane by mutableStateOf(when {
        tier != TabletTier.SINGLE -> null
        !floating && saved.orderOpen -> TabletPane.ORDER
        saved.marketOpen -> TabletPane.MARKET
        else -> null
    })
    val drawer get() = tier == TabletTier.DRAWER
    fun toggle(value: TabletPane) { pane = value.takeUnless { pane == it } }
    fun dismiss() { pane = null }
}

@Composable
internal fun TabletDrawer(
    slot: TabletSlot, railWidth: Dp,
    market: @Composable (Modifier, () -> Unit) -> Unit,
    order: @Composable (Modifier, () -> Unit) -> Unit,
    analytics: (@Composable (Modifier, () -> Unit) -> Unit)?,
) {
    val active = slot.pane ?: return
    val bottom = active == TabletPane.ORDER && LocalTabletPresentation.current?.portrait == true
    BoxWithConstraints(Modifier.fillMaxSize().padding(end = railWidth)) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = .18f))
            .testTag("tablet-drawer-scrim").clickable(onClickLabel = reviewText("收起面板", "Close panel")) { slot.dismiss() })
        val width = if (active == TabletPane.ANALYSIS) 460.dp else 328.dp
        if (bottom) {
            TabletBottomOrder(Modifier.align(Alignment.BottomCenter)) {
                order(Modifier.fillMaxSize().testTag("desktop-order"), slot::dismiss)
            }
            return@BoxWithConstraints
        }
        Box(Modifier.align(Alignment.CenterEnd).width(minOf(width, maxWidth - 48.dp)).fillMaxHeight()
            .background(TradingColors.Surface).pointerInput(Unit) { /* Block touches through panel gaps. */ }
            .testTag("tablet-drawer")) {
            val fill = Modifier.fillMaxSize()
            when (active) {
                TabletPane.ORDER -> order(fill.testTag("desktop-order"), slot::dismiss)
                TabletPane.MARKET -> Box(fill.testTag("desktop-sidebar")) {
                    market(fill.testTag("desktop-market"), slot::dismiss)
                }
                TabletPane.ANALYSIS -> analytics?.invoke(fill.testTag("desktop-analytics"), slot::dismiss)
            }
        }
    }
}

/** Shared by live trading and replay. Keep the chart visible above a portrait ticket. */
@Composable
internal fun TabletBottomOrder(modifier: Modifier, content: @Composable () -> Unit) {
    val slide = remember { Animatable(1f) }
    LaunchedEffect(Unit) { slide.animateTo(0f, tween(165)) }
    BoxWithConstraints(modifier.imePadding().widthIn(max = 356.dp).fillMaxWidth()) {
        val available = if (maxHeight < 540.dp) maxHeight else minOf(680.dp, maxHeight * .62f)
        Surface(
            Modifier.fillMaxWidth().height(available).offset { IntOffset(0, (available.toPx() * slide.value).toInt()) }
                .testTag("tablet-bottom-order"),
            shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            color = TradingColors.Surface, shadowElevation = 10.dp, content = content)
    }
}

/** Anchor menus remeasure on rotation, split view, or software keyboard changes. */
@Composable
internal fun tabletMenuHeight(): Dp {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val size = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
    val safe = WindowInsets.safeDrawing.union(WindowInsets.ime)
    val free = with(density) {
        (size.height - safe.getTop(this) - safe.getBottom(this)).coerceAtLeast(1).toDp()
    }
    return minOf(640.dp, free * .84f)
}

