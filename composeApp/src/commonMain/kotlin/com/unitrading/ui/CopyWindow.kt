package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal const val COPY_WINDOW = "copy-window"

// Native windows have separate compositions. Carry only what the user is viewing, never a
// pending confirmation, an order callback or a broker snapshot. A closed tab forgets it all.
internal class CopyNavigation {
    var group: String? = null
    val focusGroup = mutableStateOf<String?>(null)
    val search = mutableStateOf("")
    var page: CopyGroupPage? = null
}

internal class CopyGroupPage(val id: String) {
    val section = mutableIntStateOf(0)
    val symbol = mutableStateOf<String?>(null)
    val filter = mutableIntStateOf(0)
    val logFilter = mutableIntStateOf(0)
    val logAccount = mutableStateOf<Pair<String, String>?>(null)
    val expanded = mutableStateOf(false)
}

@Composable
internal fun DetachedCopyWindow(dock: CopyDock, host: PanelWindowHost, layout: DesktopLayoutController,
                               scope: CoroutineScope, onDock: () -> Unit) {
    val preferences by layout.preferences.collectAsState()
    val dockNow by rememberUpdatedState(onDock)
    val title = reviewText("复制", "Copy")
    host.ChartWindow(COPY_WINDOW, "UniTrading · $title", preferences.windows[COPY_WINDOW], DpSize(1380.dp, 920.dp),
        onBounds = { bounds ->
            layout.setWindowBounds(COPY_WINDOW, bounds)
            scope.launch { layout.save() }
        },
        onClose = { dockNow() },
        header = { modifier ->
            val c = TradingColors
            Row(modifier.heightIn(min = 40.dp)
                .clip(RoundedCornerShape(topStart = 7.dp, topEnd = 7.dp))
                .background(c.Surface).testTag("drag-workspace-copy")
                .pointerInput(host) {
                    detectDragGestures(onDragEnd = {
                        if (host.canDockAtPointer()) dockNow()
                    }) { change, _ -> change.consume() }
                }.padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(AppIcons.DragIndicator, null, Modifier.size(18.dp), c.Muted)
                Icon(AppIcons.CopyTrading, null, Modifier.size(17.dp), c.Accent)
                Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = c.Accent)
                if (dock.status != 0) StatusDot(if (dock.status < 0) c.Loss else c.UpText, size = 7.dp)
                ActionIcon(AppIcons.OpenInNew, reviewText("收回复制标签页", "Dock Copy tab"), "dock-workspace-copy",
                    Modifier.size(30.dp), iconSize = 16.dp) { dockNow() }
            }
        }) {
        Box(Modifier.fillMaxSize().testTag("detached-copy")) { dock.panel { dockNow() } }
    }
}
