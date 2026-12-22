package com.unitrading

import com.unitrading.app.UiLanguage
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WindowsTrayMenuTest {
    private val english = listOf("Show main window", "Minimize to tray", "Exit")
    private val chinese = listOf("显示主窗口", "最小化到托盘", "退出")

    @Test fun noChineseFontFallsBackOnlyForTheWindowsMenu() {
        assertEquals(english, trayMenuStyle(UiLanguage.CHINESE, true) { emptyList() }.labels)
        assertEquals(english, trayMenuStyle(UiLanguage.ENGLISH, true).labels)
        assertEquals(chinese, trayMenuStyle(UiLanguage.CHINESE, false).labels)
    }

    @Test fun allTrayCommandsHaveGlyphsAndKeepTheirActions() {
        val style = trayMenuStyle(UiLanguage.CHINESE, true)
        val font = requireNotNull(style.font)
        assertTrue(style.labels == english || style.labels == chinese)
        assertEquals(-1, font.canDisplayUpTo(style.labels.joinToString("")))
        if (!GraphicsEnvironment.isHeadless()) EventQueue.invokeAndWait {
            val menu = PopupMenu()
            val items = style.labels.map { MenuItem(it) }
            menu.add(items[0]); menu.add(items[1]); menu.addSeparator(); menu.add(items[2])
            applyTrayFont(menu, font)
            assertEquals(listOf(items[0], items[1], items[2]), listOf(menu.getItem(0), menu.getItem(1), menu.getItem(3)))
            assertTrue(items.all { it.font == font && it.font.canDisplayUpTo(it.label) == -1 })
            val englishFont = trayMenuStyle(UiLanguage.ENGLISH, true).font
            applyTrayFont(menu, englishFont)
            assertTrue(items.all { it.font == englishFont })
        }
    }
}
