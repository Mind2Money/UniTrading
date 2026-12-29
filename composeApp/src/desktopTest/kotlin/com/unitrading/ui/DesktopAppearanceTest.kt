package com.unitrading.ui

import com.unitrading.app.*
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.*

class DesktopAppearanceTest {
    @Test fun desktopStylingPreservesCandlesProfitAndLossAndCustomColors() {
        for (preset in ThemePreset.entries) for (dark in listOf(false, true)) {
            val settings = ThemeSettings(preset)
            val base = themePalette(settings, dark)
            val desktop = themePalette(settings, dark, desktop = true)
            assertEquals(base.Chart, desktop.Chart)
            assertEquals(base.Grid, desktop.Grid)
            assertEquals(base.UpBody, desktop.UpBody)
            assertEquals(base.DownBody, desktop.DownBody)
            assertEquals(base.Profit, desktop.Profit)
            assertEquals(base.Loss, desktop.Loss)
            assertEquals(base.Stop, desktop.Stop)
            assertEquals(base.Target, desktop.Target)
            val custom = themePalette(ThemeSettings(preset, mapOf("SURFACE" to "#102030", "ACCENT" to "#5599EE")),
                dark, desktop = true)
            assertEquals("#102030", colorHex(custom.Surface))
            assertEquals("#5599EE", colorHex(custom.Key))
        }
    }

    @Test fun legacyCompactUsesStandardAndKeepsSidebarChoices() = runBlocking {
        val store = MemorySnapshotStore()
        store.write("device-desktop-appearance-v1",
            """{"density":"COMPACT","iconsOnly":true,"preferChart":false,"railOrder":["COPY","SETTINGS"],"hiddenRail":["COMMUNITY"]}""")
        val prefs = TradingPreferencesController(store)
        val expected = DesktopAppearance(DesktopDensity.STANDARD, iconsOnly = true, preferChart = false,
            railOrder = listOf("COPY", "SETTINGS"), hiddenRail = setOf("COMMUNITY"))
        assertEquals(listOf(DesktopDensity.STANDARD, DesktopDensity.COMFORTABLE), DesktopDensity.entries.toList())
        assertEquals(expected, prefs.desktopAppearance.value)
        assertTrue(prefs.changeAppearance { it.copy(density = DesktopDensity.COMFORTABLE) })
        assertEquals(expected.copy(density = DesktopDensity.COMFORTABLE), TradingPreferencesController(store).desktopAppearance.value)
    }

    @Test fun visualChoicesSurviveRestartWithoutChangingTradePreferences() = runBlocking {
        val store = MemorySnapshotStore()
        val controller = TradingPreferencesController(store)
        val original = controller.preferences.value
        val chosen = DesktopAppearance(DesktopDensity.COMFORTABLE, iconsOnly = true, preferChart = false,
            railOrder = listOf("COPY", "SETTINGS"), hiddenRail = setOf("COMMUNITY"))
        assertTrue(controller.changeAppearance { chosen })
        val restored = TradingPreferencesController(store)
        assertEquals(chosen, restored.desktopAppearance.value)
        assertEquals(original, restored.preferences.value)
        assertEquals(48, restored.desktopAppearance.value.railDp)
        store.write("device-desktop-appearance-v1", "broken")
        val fresh = TradingPreferencesController(store)
        assertEquals(DesktopAppearance(), fresh.desktopAppearance.value)
        assertEquals(original, fresh.preferences.value)
    }

    @Test fun unknownAndRepeatedRailItemsCannotDisplaceCriticalActions() {
        val order = desktopRailOrder(listOf("COPY", "OLD", "COPY", "ALERTS"))
        assertEquals(listOf(RailItem.COPY, RailItem.ALERTS), order.take(2))
        assertEquals(RailItem.entries.size, order.distinct().size)
        assertEquals(order.distinct(), order)
        assertTrue(order.filter { it in listOf(RailItem.ORDER, RailItem.POSITIONS, RailItem.COPY, RailItem.SETTINGS) }
            .none { it.optional })
    }

    @Test fun copyLabelFollowsTheExactSessionAndRunningFollowerSnapshot() {
        val leader = CopyAccount("tdv-session", "01")
        val child = CopyAccount("rithmic-session", "01")
        val group = CopyGroup(id = "g", master = leader, followers = listOf(CopyFollower(child)))
        val state = CopyView(groups = listOf(group), active = setOf("g"),
            runningFollowers = mapOf("g" to setOf(child)))
        assertNull(state.roleFor(CopyAccount("other-session", "01"), false))
        assertEquals("复制主账户 · 1 个跟随", state.roleFor(leader, false))
        assertEquals("跟随账户 · 手动开仓受限", state.roleFor(child, false))
        assertEquals("Leader · 0 following", state.copy(runningFollowers = emptyMap()).roleFor(leader, true))
        assertEquals("复制主账户 · 未运行", state.copy(active = emptySet()).roleFor(leader, false))
    }
}
