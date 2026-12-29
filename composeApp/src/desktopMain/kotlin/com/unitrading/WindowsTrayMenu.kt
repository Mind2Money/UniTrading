package com.unitrading

import com.unitrading.app.UiLanguage
import com.unitrading.ui.render
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.Dialog
import java.awt.EventQueue
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.beans.PropertyChangeListener
import javax.swing.JDialog
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import java.util.Locale

internal data class TrayMenuStyle(val labels: List<String>, val font: Font?) {
    val usesChineseFont get() = font != null && labels == trayActions
}

private val trayActions = listOf("显示主窗口", "最小化到托盘", "退出")
private val preferredFonts = listOf("Microsoft YaHei UI", "Microsoft YaHei", "DengXian", "SimSun",
    "Microsoft JhengHei UI", "Noto Sans CJK SC", "Source Han Sans SC")

// AWT menu peers use the Windows menu font, not Compose's text fallback. Pick one
// physical font covering every action, or use readable English on machines without CJK.
internal fun trayMenuStyle(language: UiLanguage, windows: Boolean,
    availableFonts: () -> List<String> = {
        GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ENGLISH).toList()
    }
): TrayMenuStyle {
    if (!windows) return TrayMenuStyle(trayActions.map(language::render), null)
    val english = TrayMenuStyle(trayActions.map(UiLanguage.ENGLISH::render), Font("Segoe UI", Font.PLAIN, 13))
    if (language == UiLanguage.ENGLISH) return english
    val installed = availableFonts()
    val labels = trayActions.joinToString("")
    val physical = installed.toSet() - setOf("Dialog", "DialogInput", "SansSerif", "Serif", "Monospaced")
    val font = (preferredFonts + installed).asSequence().distinct()
        .filter { it in physical }
        .map { Font(it, Font.PLAIN, 13) }
        .firstOrNull { it.canDisplayUpTo(labels) == -1 }
    return if (font != null) TrayMenuStyle(trayActions, font)
    else english
}

// Windows can ignore PopupMenu.font when it paints native AWT menu items. Swing
// paints the glyphs itself with the exact physical font checked above.
internal fun swingTrayMenu(style: TrayMenuStyle, action: (Int) -> Unit) = JPopupMenu().apply {
    style.labels.forEachIndexed { index, label ->
        if (index == 2) addSeparator()
        add(JMenuItem(label).apply {
            font = requireNotNull(style.font)
            addActionListener { action(index) }
        })
    }
}

internal class WindowsTrayPopup(private val title: String, style: TrayMenuStyle, action: (Int) -> Unit) : MouseAdapter() {
    private val tray = SystemTray.getSystemTray()
    private val menu = swingTrayMenu(style, action)
    private var attached: TrayIcon? = null
    private var original: java.awt.PopupMenu? = null
    private var owner: JDialog? = null
    private var disposed = false
    private val iconsChanged = PropertyChangeListener { EventQueue.invokeLater(::attach) }

    init {
        tray.addPropertyChangeListener("trayIcons", iconsChanged)
        // Compose sets the icon's tooltip after installing its menu.
        EventQueue.invokeLater(::attach)
        menu.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(event: PopupMenuEvent) = Unit
            override fun popupMenuCanceled(event: PopupMenuEvent) = Unit
            override fun popupMenuWillBecomeInvisible(event: PopupMenuEvent) {
                val dialog = owner ?: return
                owner = null
                EventQueue.invokeLater { dialog.dispose() }
            }
        })
    }

    private fun attach() {
        if (disposed) return
        val icon = tray.trayIcons.firstOrNull { it.toolTip == title }
        if (attached === icon) return
        detach()
        if (icon == null) return
        attached = icon
        original = icon.popupMenu
        icon.popupMenu = null
        icon.addMouseListener(this)
    }

    override fun mouseReleased(event: MouseEvent) {
        if (!SwingUtilities.isRightMouseButton(event) || disposed || menu.isVisible) return
        // TrayIcon coordinates are on the virtual desktop, including negative monitor origins.
        val at = event.point
        val display = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
            .map { it.defaultConfiguration }.firstOrNull { it.bounds.contains(at) }
        val dialog = JDialog(null as Window?, "", Dialog.ModalityType.MODELESS, display)
        owner = dialog
        dialog.isUndecorated = true
        dialog.type = Window.Type.POPUP
        dialog.isAlwaysOnTop = true
        dialog.size = menu.preferredSize
        val screen = dialog.graphicsConfiguration
        val area = com.unitrading.ui.windowWorkArea(screen.bounds, dialog.toolkit.getScreenInsets(screen)) ?: screen.bounds
        dialog.setLocation(at.x.coerceIn(area.x, maxOf(area.x, area.x + area.width - dialog.width)),
            at.y.coerceIn(area.y, maxOf(area.y, area.y + area.height - dialog.height)))
        dialog.addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) {
                if (owner === dialog) menu.isVisible = false
            }
        })
        dialog.isVisible = true
        menu.show(dialog.contentPane, 0, 0)
        dialog.requestFocus()
    }

    private fun detach() {
        menu.isVisible = false
        attached?.let { icon ->
            icon.removeMouseListener(this)
            if (icon.popupMenu == null) icon.popupMenu = original
        }
        attached = null
        original = null
    }

    fun close() {
        disposed = true
        tray.removePropertyChangeListener("trayIcons", iconsChanged)
        detach()
    }
}
