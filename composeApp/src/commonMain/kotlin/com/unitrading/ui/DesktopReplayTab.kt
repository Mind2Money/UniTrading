package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.unitrading.app.WindowBounds
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.broker.BrokerPlugin

// This transient page never participates in chart ordering or workspace persistence.
internal const val REPLAY_TAB = "replay"

internal class DesktopReplayTab(
    val input: ReplayInput,
    val ready: ReplayPrepared,
    val feed: BrokerPlugin,
    val guide: Boolean,
) {
    var active by mutableStateOf(true)
    var detached by mutableStateOf(false)
        private set
    var bounds: WindowBounds? = null
    fun moveToWindow(value: Boolean) {
        detached = value
        active = true
    }
    var symbol by mutableStateOf(input.instrument.symbol)
    var closeRequested by mutableStateOf(false)
    var exitApplication by mutableStateOf<(() -> Unit)?>(null)

    fun requestClose(exit: (() -> Unit)? = null) {
        if (exit != null) moveToWindow(false) else active = true
        exitApplication = exit
        closeRequested = true
    }
}

internal class ReplayExitGuard {
    var tab: DesktopReplayTab? = null
}
internal val LocalReplayExitGuard = staticCompositionLocalOf<ReplayExitGuard?> { null }

// Preserve charts, simulation and draft orders. An unplaced page cannot receive pointer hits.
@Composable
internal fun WorkspacePage(active: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().then(if (active) Modifier else Modifier
        .clearAndSetSemantics { }
        .onPreviewKeyEvent { true }
        .layout { measurable, constraints ->
            val page = measurable.measure(constraints)
            layout(page.width, page.height) { }
        })) { content() }
}

@Composable
internal fun ReplayHost(tab: DesktopReplayTab?, content: @Composable () -> Unit) {
    if (tab != null) content()
    else Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnBackPress = false, dismissOnClickOutside = false), content = content)
}

// Keep the clock, ledger and replay jobs in the parent composition. Only the view moves.
@Composable
internal fun ReplayWindow(tab: DesktopReplayTab?, fullscreen: Boolean, content: @Composable () -> Unit) {
    val host = LocalPanelWindowHost.current
    if (tab == null || !tab.detached || host == null) {
        ChartFullscreenEffect(tab?.active != false && fullscreen)
        content()
        return
    }
    fun dock() = tab.moveToWindow(false)
    host.ChartWindow(REPLAY_TAB, "UniTrading · " + LocalLanguage.current.render("回放") + " · " + tab.symbol,
        tab.bounds, DpSize(1280.dp, 860.dp), { tab.bounds = it }, ::dock, header = { modifier ->
            Row(modifier.height(40.dp).testTag("drag-workspace-replay")
                .pointerInput(host) {
                    detectDragGestures(onDragEnd = { if (host.canDockAtPointer()) dock() }) { change, _ -> change.consume() }
                }.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LocalizedIcon(AppIcons.DragIndicator, null, Modifier.size(16.dp), tint = TradingColors.Muted)
                ReplayBadge()
                LocalizedText(tab.symbol, style = MaterialTheme.typography.labelLarge, maxLines = 1, color = TradingColors.Ink)
                ActionIcon(AppIcons.OpenInNew, "收回标签", "dock-workspace-replay", onClick = ::dock)
                ActionIcon(AppIcons.Close, "关闭回放", "close-detached-replay") { tab.requestClose() }
            }
        }) {
        ChartFullscreenEffect(fullscreen)
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, content = content)
    }
}
