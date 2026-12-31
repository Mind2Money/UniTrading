package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.FuturesContractSpec
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class OrderFlowPineTemplateTest {
    private val files = MemorySnapshotStore()
    private val runtime = TradingRuntime(files)
    private fun spec(symbol: String) = Instrument(symbol, symbol, "期货", 2, 25, 1250000)
    private fun slot(id: String = FLOW_TAB) = FlowViewStore(runtime.orderFlowStore(), id)
    private fun workspace(symbol: String, preferences: FlowViewStore) =
        OrderFlowWorkspace("main", spec(symbol), Timeframe.M1, runtime.indicatorsForChart("orderflow-main"),
            preferences = preferences)

    @Test fun expiryAndContinuousShareProductButNotMicro() {
        for (symbol in listOf("@NQ", "NQH7", "nqu27", "NQZ2027", "NQ")) {
            assertEquals("NQ", spec(symbol).flowProduct())
        }
        assertEquals("MNQ", spec("MNQH7").flowProduct())
        assertEquals("6E", spec("6EM7").flowProduct())
        assertEquals("MES", spec("@MES").flowProduct())
        assertEquals("ES", spec("vendor-id").copy(futures = FuturesContractSpec("es", "CME", 50.0)).flowProduct())
    }

    @Test fun sameNameFollowsProductAndKeepsPineStateLocal() {
        val settings = slot()
        val tab = workspace("@NQ", settings)
        val c = tab.controls
        c.minimum = 41
        c.adjacentMs = null
        c.threshold = "18"
        c.bubble = c.bubble.copy(transparency = 61)
        c.zones = c.zones.copy(upper = c.zones.upper.copy(minimum = 100))
        c.studies.toggle("pine-nq")
        settings.shelf.edit(FlowShelf(), "开盘", c)
        c.minimum = 999
        tab.instrument = spec("ESH7")
        assertEquals(30L, c.minimum)
        assertEquals("1", c.threshold)
        assertNull(c.zones.upper.minimum)
        c.minimum = 115
        c.adjacentMs = 48
        c.threshold = "87"
        c.bubble = c.bubble.copy(transparency = 30)
        settings.shelf.edit(FlowShelf(), "开盘", c)
        c.period = Timeframe.M5
        tab.instrument = spec("NQM7")
        assertEquals(41L, c.minimum)
        assertEquals(100L, c.zones.upper.minimum)
        assertNull(c.adjacentMs)
        assertEquals(61, c.bubble.transparency)
        assertEquals("18", c.threshold)
        assertEquals(Timeframe.M5, c.period)
        assertEquals(true, c.studies.collapsed["pine-nq"])
        assertFalse(settings.shelf.shelf().active.toString().contains("pine-nq"))
        tab.instrument = spec("@ES")
        assertEquals(115L, c.minimum)
        assertEquals(48L, c.adjacentMs)
        assertEquals(30, c.bubble.transparency)
        assertEquals("87", c.threshold)
        assertTrue(settings.save(c.viewSettings()))
        val reopened = workspace("NQH7", slot())
        assertEquals(41L, reopened.controls.minimum)
        val other = workspace("ESM7", slot("other"))
        assertEquals(115L, other.controls.minimum)
        assertFalse("pine-nq" in other.controls.studies.collapsed)
        assertEquals(Timeframe.M1, other.controls.period)
    }

    @Test fun unboundProductsRememberEditsEvenOnRapidSwitchAndLegacyUpgrade() {
        val old = slot()
        val oldView = FlowControls().apply { minimum = 63; tab = FlowTool.BUBBLES }
        old.templates.update("legacy", null, oldView)
        assertTrue(old.save(oldView.viewSettings()))
        val settings = slot()
        val tab = workspace("NQH7", settings)
        assertEquals(63L, tab.controls.minimum)
        assertTrue("legacy" in settings.shelf.legacy())
        tab.instrument = spec("@ES")
        assertEquals(30L, tab.controls.minimum)
        tab.controls.minimum = 173
        tab.instrument = spec("@NQ")
        assertEquals(63L, tab.controls.minimum)
        tab.instrument = spec("MNQZ6")
        assertEquals(30L, tab.controls.minimum)
        assertTrue(settings.save(tab.controls.viewSettings()))
        assertEquals(173L, workspace("ESH7", slot()).controls.minimum)
        assertEquals(30L, workspace("ESH7", slot("fresh")).controls.minimum)
    }

    @Test fun defaultChangesRefreshParkedTabsAndStaleDialogsCannotOverwrite() {
        val settings = slot()
        val first = workspace("NQH7", settings)
        val other = slot("second")
        val second = workspace("@NQ", other)
        second.controls.minimum = 56
        val book = other.shelf.edit(FlowShelf(), "open", second.controls)
        assertFails { settings.shelf.edit(FlowShelf(), "open", first.controls) }
        settings.refresh(first.controls)
        assertEquals(56L, first.controls.minimum)
        first.controls.minimum = 72
        settings.refresh(first.controls)
        assertEquals(72L, first.controls.minimum)
        val unbound = other.shelf.select(book, null)
        assertNull(unbound.active)
        first.instrument = spec("ESU7")
        first.instrument = spec("@NQ")
        assertEquals(72L, first.controls.minimum)
        val rebound = other.shelf.select(unbound, "open")
        val empty = other.shelf.edit(rebound, "open", null)
        assertNull(empty.selected)
        assertTrue(empty.items.isEmpty())
    }

    @Test fun templateDialogSavesAPerProductDefaultWithoutPineInstances() =
        runDesktopComposeUiTest(width = 1040, height = 820) {
            val settings = slot()
            val tab = workspace("NQH7", settings)
            tab.controls.minimum = 45
            tab.controls.studies.toggle("pine-ema")
            setContent {
                TradingTheme {
                    FlowTemplateDialog(settings.shelf, tab.controls) {}
                }
            }
            onNodeWithTag("flow-template-product").assertTextContains("NQ")
            onNodeWithTag("flow-template-name").performTextReplacement("open")
            onNodeWithTag("flow-template-save").performClick()
            onNodeWithTag("flow-template-default-open").assertExists()
            runOnIdle {
                assertFalse(settings.shelf.shelf().active.toString().contains("pine-ema"))
                tab.instrument = spec("@ES")
            }
            onNodeWithTag("flow-template-product").assertTextContains("ES")
            onNodeWithTag("flow-template-default-open").assertDoesNotExist()
            runOnIdle {
                assertEquals(30L, tab.controls.minimum)
                tab.instrument = spec("@NQ")
                assertEquals(45L, tab.controls.minimum)
                assertEquals(true, tab.controls.studies.collapsed["pine-ema"])
            }
            onNodeWithTag("flow-template-unbind").performClick()
            onNodeWithTag("flow-template-default-open").assertDoesNotExist()
            onNodeWithTag("flow-template-apply-open").assertExists()
        }

    @Test fun rowOverwriteKeepsTheNameAndSavesTheNewSettingsForThisProductOnly() =
        runDesktopComposeUiTest(width = 960, height = 720) {
            val settings = slot()
            val tab = workspace("NQH7", settings)
            val shelf = settings.shelf
            val controls = tab.controls
            controls.minimum = 35
            val first = shelf.edit(FlowShelf(), "开盘", controls)
            controls.minimum = 40
            val before = shelf.edit(first, "日内", controls)
            controls.minimum = 62
            controls.adjacentMs = 4
            controls.bubble = controls.bubble.copy(transparency = 28)
            setContent {
                TradingTheme {
                    FlowTemplateDialog(settings.shelf, controls, onApplied = { settings.markApplied(shelf, it) }) {}
                }
            }
            onNodeWithTag("flow-template-overwrite-开盘").performClick()
            onNodeWithTag("flow-template-target").assertTextContains("开盘")
            onNodeWithText("50% → 28%", substring = true).assertIsDisplayed()
            onNodeWithTag("flow-template-cancel").performClick()
            runOnIdle { assertEquals(before, shelf.shelf()) }
            onNodeWithTag("flow-template-overwrite-开盘").performClick()
            onNodeWithTag("flow-template-confirm").performClick()
            onNodeWithTag("flow-template-default-开盘").assertExists()
            runOnIdle {
                val updated = shelf.shelf()
                assertEquals("开盘", updated.selected)
                assertEquals(before.items.keys, updated.items.keys)
                assertEquals(before.items["日内"], updated.items["日内"])
                assertEquals(shelf.template(controls.viewSettings()), updated.active)
                controls.minimum = 77
                settings.refresh(controls)
                assertEquals(77L, controls.minimum)
                tab.instrument = spec("ESM7")
                assertTrue(settings.shelf.shelf().items.isEmpty())
                tab.instrument = spec("NQM7")
                assertEquals(62L, controls.minimum)
                val fresh = workspace("@NQ", slot("reopened"))
                assertEquals(62L, fresh.controls.minimum)
                assertEquals(4L, fresh.controls.adjacentMs)
                assertEquals(28, fresh.controls.bubble.transparency)
            }
        }

    @Test fun staleQuickOverwriteKeepsTheNewerTemplateAndAllowsReview() =
        runDesktopComposeUiTest(width = 840, height = 660) {
            val settings = slot()
            val tab = workspace("NQH7", settings)
            val shelf = settings.shelf
            val before = shelf.edit(FlowShelf(), "NQ", tab.controls)
            tab.controls.minimum = 60
            setContent { TradingTheme { FlowTemplateDialog(shelf, tab.controls, before) {} } }
            onNodeWithTag("flow-template-target").assertTextContains("NQ")
            val updated = runOnIdle { shelf.edit(before, "NQ", FlowControls().apply { minimum = 99 }) }
            onNodeWithTag("flow-template-confirm").performClick()
            onNodeWithTag("flow-template-result").assertIsDisplayed()
            onNodeWithTag("flow-template-confirm").assertDoesNotExist()
            runOnIdle { assertEquals(updated, shelf.shelf()) }
            onNodeWithTag("flow-template-overwrite-NQ").performClick()
            onNodeWithTag("flow-template-confirm").performClick()
            runOnIdle { assertEquals(shelf.template(tab.controls.viewSettings()), shelf.shelf().active) }
        }

    @Test fun confirmationButtonsCancelWithoutWritingAndCannotFollowTheNextProduct() =
        runDesktopComposeUiTest(width = 780, height = 660) {
            val settings = slot()
            val tab = workspace("NQH7", settings)
            val shelf = settings.shelf
            val es = slot("es")
            val other = workspace("ESH7", es)
            tab.controls.minimum = 40
            other.controls.minimum = 100
            val nqBefore = shelf.edit(FlowShelf(), "open", tab.controls)
            val esBefore = es.shelf.edit(FlowShelf(), "open", other.controls)
            tab.controls.minimum = 56
            setContent { TradingTheme { FlowTemplateDialog(settings.shelf, tab.controls) {} } }
            onNodeWithTag("flow-template-name").performTextReplacement("open")
            onNodeWithTag("flow-template-save").performClick()
            onNodeWithTag("flow-template-confirm").assertIsDisplayed()
            onNodeWithTag("flow-template-cancel").performClick()
            runOnIdle { assertEquals(nqBefore, shelf.shelf()) }
            onNodeWithTag("flow-template-save").performClick()
            onNodeWithTag("flow-template-confirm").performClick()
            runOnIdle { assertNotEquals(nqBefore, shelf.shelf()) }
            onNodeWithTag("flow-template-delete-open").performClick()
            onNodeWithTag("flow-template-cancel").performClick()
            onNodeWithTag("flow-template-delete-open").performClick()
            onNodeWithTag("flow-template-confirm").assertIsDisplayed()
            runOnIdle { tab.instrument = spec("ESH7") }
            onNodeWithTag("flow-template-confirm").assertDoesNotExist()
            onNodeWithTag("flow-template-product").assertTextContains("ES")
            onNodeWithTag("flow-template-default-open").assertExists()
            runOnIdle {
                assertEquals(esBefore, es.shelf.shelf())
                assertEquals(100L, tab.controls.minimum)
                assertTrue("open" in shelf.shelf().items)
            }
        }

    @Test fun tabletTemplateConfirmationKeepsBothActionsVisibleWithLongName() =
        runDesktopComposeUiTest(width = 600, height = 490) {
            val settings = slot()
            val tab = workspace("NQH7", settings)
            val name = "NQ 长名称模板 ".repeat(4).trim()
            settings.shelf.edit(FlowShelf(), name, tab.controls)
            setContent {
                CompositionLocalProvider(LocalTabletWorkspace provides true) {
                    TradingTheme { FlowTemplateDialog(settings.shelf, tab.controls) {} }
                }
            }
            onNodeWithTag("flow-template-delete-$name").performClick()
            val cancel = onNodeWithTag("flow-template-cancel").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val confirm = onNodeWithTag("flow-template-confirm").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(cancel.right <= confirm.left || cancel.bottom <= confirm.top)
            onNodeWithTag("flow-template-confirm").performClick()
            onNodeWithTag("flow-template-confirm").assertDoesNotExist()
            runOnIdle { assertTrue(settings.shelf.shelf().items.isEmpty()) }
        }

    @Test fun flowTabsDetachByIdOnlyOnDesktopWithButtonOrVerticalDrag() =
        runDesktopComposeUiTest(width = 1200, height = 360) {
            val second = "$FLOW_TAB-2"
            val tabs = listOf("main", FLOW_TAB, second).map { WorkspaceTabData(it, "@NQ", "—", "—", 0) }
            val detached = mutableListOf<String>()
            var tablet by mutableStateOf(false)
            var canDetach by mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalTabletWorkspace provides tablet) {
                    TradingTheme {
                        WorkspaceTabStrip(tabs, FLOW_TAB, onSelect = {}, onDetach = { detached += it },
                            onClose = { fail("Unexpected close: $it") }, onReorder = { fail("Unexpected reorder: $it") },
                            canDetach = canDetach, touchSized = tablet, titleBarStyle = !tablet)
                    }
                }
            }
            onNodeWithTag("detach-workspace-$second").assertIsDisplayed().performClick()
            onNodeWithTag("workspace-tab-$FLOW_TAB").performTouchInput {
                swipe(center, center + Offset(150f, 80f), 240)
                swipe(center, center + Offset(0f, 25f), 240)
            }
            runOnIdle { assertEquals(listOf(second), detached) }
            onNodeWithTag("workspace-tab-$FLOW_TAB").performTouchInput { swipe(center, center + Offset(0f, 110f), 240) }
            onNodeWithTag("workspace-tab-$second").performTouchInput { swipe(center, center - Offset(0f, 110f), 240) }
            runOnIdle {
                assertEquals(listOf(second, FLOW_TAB, second), detached)
                canDetach = false
            }
            onNodeWithTag("detach-workspace-$FLOW_TAB").assertDoesNotExist()
            onNodeWithTag("workspace-tab-$FLOW_TAB").performTouchInput { swipe(center, center + Offset(0f, 110f), 240) }
            runOnIdle { tablet = true; canDetach = true }
            onNodeWithTag("detach-workspace-$FLOW_TAB").assertDoesNotExist()
            onNodeWithTag("detach-workspace-$second").assertDoesNotExist()
            onNodeWithTag("workspace-tab-$second").performTouchInput { swipe(center, center + Offset(0f, 110f), 240) }
            runOnIdle { assertEquals(listOf(second, FLOW_TAB, second), detached) }
        }

    @Test fun desktopAndTabletPineChoicesExposeSelectionAndRespectDisabledState() =
        runDesktopComposeUiTest(width = 900, height = 720) {
            var tablet by mutableStateOf(false)
            var chosen by mutableStateOf(1)
            setContent {
                CompositionLocalProvider(LocalTabletWorkspace provides tablet) {
                    TradingTheme {
                        WorkspaceDropdown(true, {}) {
                            for (id in 1..3) {
                                WorkspaceMenuItem({ LocalizedText("Pine $id") }, { chosen = id },
                                    Modifier.testTag("entry-$id"), enabled = id != 3, checked = id == chosen)
                            }
                        }
                    }
                }
            }
            onNodeWithTag("entry-1").assertIsSelected()
            onNodeWithTag("entry-2").performClick()
            onNodeWithTag("entry-2").assertIsSelected()
            runOnIdle { tablet = true }
            onNodeWithTag("entry-1").assertIsNotSelected()
            onNodeWithTag("entry-3").assertIsNotEnabled()
            onNodeWithTag("entry-1").performClick()
            onNodeWithTag("entry-1").assertIsSelected()
        }
}
