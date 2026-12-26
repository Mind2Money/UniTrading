package com.unitrading

import com.unitrading.app.UiLanguage
import java.awt.EventQueue
import javax.swing.JMenuItem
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
        EventQueue.invokeAndWait {
            val clicked = mutableListOf<Int>()
            val menu = swingTrayMenu(style) { clicked += it }
            val items = menu.components.filterIsInstance<JMenuItem>()
            assertEquals(style.labels, items.map { it.text })
            assertTrue(items.all { it.font == font && it.font.canDisplayUpTo(it.text) == -1 })
            assertEquals(style.labels == chinese, style.usesChineseFont)
            assertTrue(!trayMenuStyle(UiLanguage.ENGLISH, true).usesChineseFont)
            items.forEach { it.doClick(0) }
            assertEquals(listOf(0, 1, 2), clicked)
        }
    }
}
