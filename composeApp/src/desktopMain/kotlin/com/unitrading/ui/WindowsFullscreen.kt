package com.unitrading.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowState
import com.sun.jna.Native
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.ShellAPI
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowStateListener

/** A replay can cover a full-screen chart. Only the last exit restores the window. */
internal class WindowsFullscreenHost(private val frame: Frame, private val state: WindowState) : ChartFullscreenHost {
    private var depth = 0
    private var restore = false

    override fun enter(): () -> Unit {
        if (depth++ == 0) restore = state.placement == WindowPlacement.Floating
        setWorkAreaMaximized(frame, state, true)
        checkBounds()
        return {
            if (--depth == 0 && restore && state.placement == WindowPlacement.Maximized) {
                setWorkAreaMaximized(frame, state, false)
            }
        }
    }

    private var queued = false
    fun checkBounds() {
        if (queued || !frame.isShowing || !System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        queued = true
        EventQueue.invokeLater {
            queued = false
            if (frame.isShowing && state.placement == WindowPlacement.Maximized &&
                frame.extendedState and (Frame.MAXIMIZED_BOTH or Frame.ICONIFIED) == Frame.MAXIMIZED_BOTH) {
                // Keep the AWT maximized bounds if the native peer disappeared or JNA is unavailable.
                try { fitWindowsWorkArea(frame) } catch (_: RuntimeException) { } catch (_: LinkageError) { }
            }
        }
    }
}

@Composable
internal fun rememberWindowsFullscreenHost(frame: Frame, state: WindowState): ChartFullscreenHost {
    val host = remember(frame, state) { WindowsFullscreenHost(frame, state) }
    DisposableEffect(host) {
        // Also cover system maximize, moving a maximized window between monitors and tray restore.
        val changes = object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) = host.checkBounds()
            override fun componentResized(e: ComponentEvent) = host.checkBounds()
            override fun componentShown(e: ComponentEvent) = host.checkBounds()
        }
        val placement = WindowStateListener { host.checkBounds() }
        frame.addComponentListener(changes)
        frame.addWindowStateListener(placement)
        host.checkBounds()
        onDispose {
            frame.removeWindowStateListener(placement)
            frame.removeComponentListener(changes)
        }
    }
    return host
}

internal fun workAreaCorrection(screen: Rectangle, work: Rectangle, actual: Rectangle, autoHide: Boolean): Rectangle? {
    if (work.isEmpty || !screen.contains(work) || actual.isEmpty) return null
    // An auto-hidden taskbar reserves no work area. Keep the edge available to reveal it.
    val target = if (autoHide && screen == work) Rectangle(work).apply { grow(-1, -1) } else work
    return target.takeUnless { it.isEmpty || it == actual }
}

// Some undecorated peers ignore AWT's requested bounds, particularly after a DPI change.
// Keep this correction entirely in Win32 coordinates. Never activate or raise the window.
private fun fitWindowsWorkArea(frame: Frame) {
    val user = User32.INSTANCE
    val handle = WinDef.HWND(Native.getWindowPointer(frame) ?: return)
    val monitor = user.MonitorFromWindow(handle, WinUser.MONITOR_DEFAULTTONEAREST) ?: return
    val info = WinUser.MONITORINFO()
    val actual = WinDef.RECT()
    if (!user.GetMonitorInfo(monitor, info).booleanValue() || !user.GetWindowRect(handle, actual)) return
    val screen = info.rcMonitor.toRectangle()
    val work = info.rcWork.toRectangle()
    val autoHide = screen == work && taskbarAutoHides()
    val target = workAreaCorrection(screen, work, actual.toRectangle(), autoHide) ?: return
    user.SetWindowPos(handle, null, target.x, target.y, target.width, target.height,
        WinUser.SWP_NOACTIVATE or WinUser.SWP_NOZORDER or WinUser.SWP_NOOWNERZORDER)
}

private fun taskbarAutoHides(): Boolean {
    val data = ShellAPI.APPBARDATA().apply { cbSize = WinDef.DWORD(size().toLong()) }
    val flags = Shell32.INSTANCE.SHAppBarMessage(WinDef.DWORD(ShellAPI.ABM_GETSTATE.toLong()), data)
    val absAutoHide = 1
    return flags.toInt() and absAutoHide != 0
}
