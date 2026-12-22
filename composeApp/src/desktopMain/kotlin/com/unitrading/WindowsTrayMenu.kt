package com.unitrading

import com.unitrading.app.UiLanguage
import com.unitrading.ui.render
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.PopupMenu
import java.util.Locale

internal data class TrayMenuStyle(val labels: List<String>, val font: Font?)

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

internal fun applyTrayFont(menu: PopupMenu, font: Font?) {
    menu.font = font
    for (index in 0 until menu.itemCount) menu.getItem(index).font = font
}
