package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.window.WindowDraggableArea
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowScope
import androidx.compose.ui.window.WindowState
import java.awt.Frame
import java.awt.Insets
import java.awt.event.MouseEvent
import java.awt.Rectangle

/** Windows' own frame is replaced so chart tabs can occupy the same title row. */
@Composable
internal fun WindowScope.WindowsTitleBar(slot: DesktopTitleBarSlot, state: WindowState, title: String, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(40.dp).background(colors.surfaceContainerHigh).testTag("desktop-title-toolbar"),
        verticalAlignment = Alignment.CenterVertically) {
        TitleDragArea(state) {
            Row(Modifier.height(40.dp).padding(start = 7.dp, end = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                AppLogo(20.dp)
                Spacer(Modifier.width(6.dp))
                Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, color = colors.onSurface, maxLines = 1)
            }
        }
        val tabs = slot.tabs
        if (tabs == null) TitleDragArea(state, Modifier.weight(1f).fillMaxHeight().testTag("window-title-drag-area")) { }
        else Box(Modifier.weight(1f).fillMaxHeight()) {
            // The scrolling tab strip wraps its content, leaving the empty title row to the native window drag handler.
            TitleDragArea(state, Modifier.fillMaxSize().testTag("window-title-drag-area")) { }
            WorkspaceTabStrip(tabs.tabs, tabs.selected, slot::select, slot::detach, slot::close, slot::reorder,
                Modifier.align(Alignment.CenterStart), canDetach = tabs.canDetach, touchSized = tabs.touchSized,
                onAdd = slot::add, canAdd = tabs.canAdd, titleBarStyle = true, guideAnchors = tabs.guideAnchors, replaySymbol = tabs.replaySymbol, launcher = tabs.launcher, communityOpen = tabs.communityOpen)
        }
        TitleDragArea(state, Modifier.width(55.dp).fillMaxHeight().testTag("window-title-drag-spacer")) { }
        WindowButton("最小化", "window-minimize", "−") { state.isMinimized = true }
        WindowMaximizeButton(state, "window-maximize")
        WindowButton("关闭", "window-close", "×", onClose)
    }
}

@Composable
internal fun WindowScope.TitleDragArea(state: WindowState, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    WindowDraggableArea(modifier.titleDoubleClick {
        setWorkAreaMaximized(window as? Frame, state, state.placement != WindowPlacement.Maximized)
    }) { content() }
}

// Observe just the draggable siblings. Leave the original press available to the window move handler.
internal fun Modifier.titleDoubleClick(toggle: () -> Unit) = pointerInput(Unit) {
    awaitPointerEventScope {
        var down: Offset? = null
        var lastRelease: Long? = null
        var lastPoint = Offset.Zero
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            when (event.type) {
                PointerEventType.Press -> {
                    val previous = lastRelease
                    lastRelease = null
                    down = change.position.takeIf { event.buttons.isPrimaryPressed }
                    if (down == null || previous == null) continue
                    val mouse = event.nativeEvent as? MouseEvent
                    val twice = if (mouse != null && mouse.clickCount > 0) mouse.clickCount >= 2
                        else change.uptimeMillis - previous in 0..viewConfiguration.doubleTapTimeoutMillis &&
                            (change.position - lastPoint).getDistance() <= viewConfiguration.touchSlop
                    if (twice) {
                        down = null
                        toggle()
                    }
                }
                PointerEventType.Move -> down?.let {
                    if ((change.position - it).getDistance() > viewConfiguration.touchSlop) down = null
                }
                PointerEventType.Release -> if (down != null) {
                    lastRelease = change.uptimeMillis
                    lastPoint = change.position
                    down = null
                }
            }
        }
    }
}

// AWT supplies both values in the same virtual desktop coordinates, including on scaled displays.
internal fun windowWorkArea(screen: Rectangle, reserved: Insets): Rectangle? {
    val width = screen.width - reserved.left - reserved.right
    val height = screen.height - reserved.top - reserved.bottom
    if (width <= 0 || height <= 0) return null
    return Rectangle(screen.x + reserved.left, screen.y + reserved.top, width, height)
}

internal fun setWorkAreaMaximized(frame: Frame?, state: WindowState, maximize: Boolean) {
    if (maximize) {
        // Read the current display before asking Windows to save the normal restore bounds.
        if (frame != null) {
            frame.maximizedBounds = frame.graphicsConfiguration?.let { display ->
                windowWorkArea(display.bounds, frame.toolkit.getScreenInsets(display))
            }
        }
        state.placement = WindowPlacement.Maximized
    } else {
        state.placement = WindowPlacement.Floating
        frame?.maximizedBounds = null
    }
}

@Composable
internal fun WindowScope.WindowMaximizeButton(state: WindowState, tag: String) {
    val maximized = state.placement == WindowPlacement.Maximized
    WindowButton(if (maximized) "还原" else "最大化", tag, "□") {
        setWorkAreaMaximized(window as? Frame, state, state.placement != WindowPlacement.Maximized)
    }
}

@Composable
internal fun WindowButton(description: String, tag: String, mark: String, onClick: () -> Unit) {
    Box(Modifier.width(44.dp).fillMaxHeight().clickable(onClick = onClick).testTag(tag)
        .semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Text(mark, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}
