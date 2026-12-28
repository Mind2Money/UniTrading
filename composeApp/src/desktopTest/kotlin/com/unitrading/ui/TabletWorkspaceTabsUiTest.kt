package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopPanel
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.app.ChartStyle
import com.unitrading.app.IndicatorSettings
import com.unitrading.broker.BrokerCatalog
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TabletWorkspaceTabsUiTest {
    private fun verifyLiveBackgroundTabs(platform: ChartPlatform) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        val third = broker.spec.copy(symbol = "THRDZ6", name = "Third offline future")
        broker.catalog.value = BrokerCatalog(listOf(broker.spec, broker.other, third), broker.accounts)
        broker.market.value = broker.market.value.copy(quotes = broker.market.value.quotes +
            (third.symbol to broker.market.value.quotes.getValue(broker.spec.symbol)))
        fun newRuntime() = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
        var runtime by mutableStateOf(newRuntime())
        runtime.marketWatch.update(broker.descriptor.id, listOf("TESTZ6", "OTHRZ6", "THRDZ6"))
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
            val current = runtime
            key(current) { Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(current) } }
        } }
        onNodeWithTag("chart-style-menu").performScrollTo().performClick()
        onNodeWithTag("chart-style-LINE").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.styleForChart("main") == ChartStyle.LINE }
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        onNodeWithTag("workspace-blank").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("chart-style-menu").performScrollTo().performClick()
        onNodeWithTag("chart-style-HOLLOW").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.styleForChart("c1") == ChartStyle.HOLLOW }
        onNodeWithTag("chart-symbol").performClick()
        onNodeWithTag("symbol-option-OTHRZ6").performClick()
        onNodeWithTag("interval-inline-1").performScrollTo().performClick()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        onNodeWithTag("workspace-blank").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c2").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("chart-symbol").performClick()
        onNodeWithTag("symbol-option-THRDZ6").performClick()
        onNodeWithTag("interval-inline-15").performScrollTo().performClick()
        val expected = setOf("TESTZ6" to Timeframe.M5, "OTHRZ6" to Timeframe.M1, "THRDZ6" to Timeframe.M15)
        onNodeWithTag("workspace-tab-main").performClick()
        waitUntil(timeoutMillis = 5_000) { broker.watched.lastOrNull()?.toSet() == expected }
        runOnIdle {
            assertTrue(broker.deliverBar("OTHRZ6" to Timeframe.M1, 800000))
            assertTrue(broker.deliverBar("THRDZ6" to Timeframe.M15, 810000))
            assertEquals(800000L, broker.history("OTHRZ6", Timeframe.M1).last().close)
            assertEquals(810000L, broker.history("THRDZ6", Timeframe.M15).last().close)
        }
        assertTrue(runBlocking { runtime.desktopWorkspaceSaver!!.invoke() })
        runOnIdle { runtime = newRuntime() }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c2").fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { broker.watched.lastOrNull()?.toSet() == expected }
        assertEquals(ChartStyle.LINE, runtime.chartPreferences.preferences.value.styleForChart("main"))
        assertEquals(ChartStyle.HOLLOW, runtime.chartPreferences.preferences.value.styleForChart("c1"))
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("chart-symbol").assertTextContains("OTHRZ6", substring = true)
        onNodeWithTag("close-workspace-c2").performClick()
        waitUntil(timeoutMillis = 5_000) { ("THRDZ6" to Timeframe.M15) !in broker.watched.lastOrNull().orEmpty() }
        runOnIdle { assertTrue(!broker.deliverBar("THRDZ6" to Timeframe.M15, 820000)) }
    }

    @Test fun androidTabletKeepsInactiveTabsLiveAcrossRestore() = verifyLiveBackgroundTabs(ChartPlatform.ANDROID)
    @Test fun ipadKeepsInactiveTabsLiveAcrossRestore() = verifyLiveBackgroundTabs(ChartPlatform.IOS)

    @Test fun returningToAPineTabKeepsItsCandlesAndRealtimeStateDuringAFeedRefresh() =
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val base = OfflineOrderBroker()
            val temporarilyEmpty = AtomicBoolean()
            val emptyPrimaryReads = AtomicInteger()
            val broker = object : BrokerPlugin by base {
                override fun history(symbol: String, timeframe: Timeframe) =
                    if (temporarilyEmpty.get() && symbol == base.spec.symbol) {
                        if (timeframe == Timeframe.M5) emptyPrimaryReads.incrementAndGet()
                        emptyList()
                    } else base.history(symbol, timeframe)
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
            runtime.marketWatch.update(broker.descriptor.id, listOf(base.spec.symbol, base.other.symbol))
            val indicators = listOf(
                IndicatorConfig("tab-counter", IndicatorKind.PINE, pineSource = """
                    //@version=6
                    indicator("Realtime updates", overlay=true, precision=0)
                    varip int ticks = 0
                    if barstate.isrealtime
                        ticks += 1
                    plot(ticks)
                """.trimIndent()),
                IndicatorConfig("tab-security", IndicatorKind.PINE, pineSource = """
                    //@version=6
                    indicator("Higher close", overlay=true)
                    plot(request.security("", "15", close))
                """.trimIndent()),
            )
            assertTrue(runtime.indicatorsForChart("main").apply(IndicatorSettings(indicators)))
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
            } }
            fun ticks(): Int? = onAllNodes(hasAnyAncestor(hasTestTag("indicator-row-tab-counter")), useUnmergedTree = true)
                .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .firstNotNullOfOrNull { it.text.toIntOrNull() }
            fun firstVisible() = onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
                .substringAfter("windowStart:").substringBefore(';').toDouble()
            val primary = base.spec.symbol to Timeframe.M5
            val requested = base.spec.symbol to Timeframe.M15
            waitUntil(conditionDescription = "The live indicator has a value", timeoutMillis = 15_000) { (ticks() ?: 0) > 0 }
            waitUntil(conditionDescription = "The chart has subscribed to its Pine timeframe", timeoutMillis = 5_000) {
                requested in base.watched.lastOrNull().orEmpty()
            }
            val initialTicks = assertNotNull(ticks())
            runOnIdle { assertTrue(base.deliverBar(primary, 550_075)) }
            waitUntil(timeoutMillis = 5_000) { ticks() == initialTicks + 1 }
            val start = firstVisible()
            assertTrue(start > 0)

            onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
            onNodeWithTag("workspace-blank").assertIsDisplayed().performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("chart-symbol").performClick()
            onNodeWithTag("symbol-option-${base.other.symbol}").performClick()
            waitUntil(timeoutMillis = 5_000) { base.watched.lastOrNull()?.firstOrNull()?.first == base.other.symbol }
            assertTrue(requested in base.watched.last(), "An open tab keeps its Pine data subscriptions")
            runOnIdle {
                temporarilyEmpty.set(true)
                base.market.value = base.market.value.copy(revision = base.market.value.revision + 1)
            }

            onNodeWithTag("workspace-tab-main").performClick()
            waitUntil(conditionDescription = "The restored chart has read the empty feed and kept the prior result",
                timeoutMillis = 5_000) { emptyPrimaryReads.get() > 0 && ticks() == initialTicks + 1 }
            assertEquals(start, firstVisible())
            runOnIdle {
                temporarilyEmpty.set(false)
                assertTrue(base.deliverBar(primary, 550_100))
            }
            waitUntil(conditionDescription = "The reopened indicator consumes exactly one additional live update",
                timeoutMillis = 5_000) { ticks() == initialTicks + 2 }
        }

    @Test fun sameSeriesTabsWithoutPineKeepTheirOwnZoomDuringRapidSwitches() = verifySeparateTabViews(false)

    @Test fun sameSeriesPineTabsKeepTheirOwnZoomAndSavedIndicatorsDuringRapidSwitches() = verifySeparateTabViews(true)

    private fun verifySeparateTabViews(withPine: Boolean) = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
        val primary = IndicatorConfig("main-pine", IndicatorKind.PINE, pineSource =
            "//@version=6\nindicator(\"Main Pine\", overlay=true)\nplot(close)")
        val secondary = primary.copy(id = "second-pine", pineSource =
            "//@version=6\nindicator(\"Second Pine\", overlay=true)\nplot(open)")
        val firstSettings = IndicatorSettings(listOf(primary).filter { withPine })
        val secondSettings = IndicatorSettings(listOf(secondary).filter { withPine })
        assertTrue(runtime.indicatorsForChart("main").apply(firstSettings))
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
        } }

        fun viewport(): Pair<Double, Double> {
            val state = onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            return state.substringAfter("bars:").substringBefore(';').toDouble() to
                state.substringAfter("windowStart:").substringBefore(';').toDouble()
        }
        fun zoomIn() = onNodeWithTag("trading-chart").performMouseInput {
            moveTo(center)
            scroll(-3f)
        }
        repeat(3) { zoomIn() }
        val firstView = viewport()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        onNodeWithTag("workspace-copy").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("chart-view-c1").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(runtime.indicatorsForChart("c1").apply(secondSettings))
        repeat(2) { zoomIn() }
        val secondView = viewport()
        assertTrue(firstView.first != secondView.first)

        val firstViews = mutableSetOf<Pair<Double, Double>>()
        val secondViews = mutableSetOf<Pair<Double, Double>>()
        repeat(8) {
            onNodeWithTag("workspace-tab-main").performClick()
            firstViews += viewport()
            if (withPine) onNodeWithTag("indicator-row-main-pine").assertExists()
            onNodeWithTag("workspace-tab-c1").performClick()
            secondViews += viewport()
            if (withPine) onNodeWithTag("indicator-row-second-pine").assertExists()
        }
        val restored = TradingRuntime(store, listOf(broker))
        assertEquals(firstSettings, restored.indicatorsForChart("main").settings.value)
        assertEquals(secondSettings, restored.indicatorsForChart("c1").settings.value)
        assertEquals(setOf(firstView), firstViews, "The main chart must keep its viewport")
        assertEquals(setOf(secondView), secondViews, "The second chart must keep its viewport")
    }

    private fun verifySeparatedTabletActions(platform: ChartPlatform, width: Int, height: Int) =
        runDesktopComposeUiTest(width = width, height = height) {
            val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply {
                paused.value = true
                theme.settings.value = ThemeSettings(preset = ThemePreset.LIGHT)
            }
            runtime.desktopLayout.setOpen(DesktopPanel.MARKET, false)
            runtime.desktopLayout.setOpen(DesktopPanel.TERMINAL, false)
            val broker = runtime.registry.plugins.first()
            val account = broker.accounts.first()
            val initialPositions = broker.openSession(account.id).state.value.positions.size
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides platform) {
                Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime) }
            } }
            val chart = onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot
            val header = onNodeWithTag("tablet-workspace-header").fetchSemanticsNode().boundsInRoot
            val order = onNodeWithTag("rail-order").fetchSemanticsNode().boundsInRoot
            val market = onNodeWithTag("rail-market").fetchSemanticsNode().boundsInRoot
            val terminal = onNodeWithTag("rail-terminal").fetchSemanticsNode().boundsInRoot
            val accountToggle = onNodeWithTag("tablet-account-toggle").fetchSemanticsNode().boundsInRoot
            val rail = onNodeWithTag("desktop-panel-rail").fetchSemanticsNode().boundsInRoot
            val tradeBar = onNodeWithTag("desktop-terminal-bar").fetchSemanticsNode().boundsInRoot
            val figures = onNodeWithTag("tablet-account-bar").fetchSemanticsNode().boundsInRoot
            assertTrue(rail.width <= 64f && header.height <= 44f, "Tablet controls must leave more chart space")
            assertTrue(figures.top >= tradeBar.bottom && figures.bottom <= height, "Funds must stay below the terminal")
            onNodeWithTag("desktop-funds-fold").assertIsDisplayed()
            onNodeWithTag("daily-pnl-value").assertExists()
            onNodeWithTag("drawdown-room-value", useUnmergedTree = true).assertExists()
            listOf("已用保证金", "可用保证金", "保证金比例").forEach { onNodeWithText(it).assertDoesNotExist() }
            assertTrue(accountToggle.top >= header.top && accountToggle.bottom <= header.bottom && accountToggle.right <= width)
            assertTrue(header.bottom <= chart.top && order.right >= width - 12f && market.bottom <= order.top && order.bottom <= terminal.top)
            onNodeWithTag("open-order").assertDoesNotExist()
            onNodeWithTag("flatten-selected-account").assertIsDisplayed()
            onNodeWithTag("tablet-account-toggle").performClick()
            onNodeWithTag("quick-login-picker").assertIsDisplayed()
            onNodeWithTag("quick-account-picker").assertIsDisplayed()
            val expanded = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-accounts.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", expanded)
            onNodeWithTag("quick-login-picker").performClick()
            val loginChoices = onNodeWithTag("tablet-account-choices").fetchSemanticsNode().boundsInRoot
            val menuLevels = onNodeWithTag("tablet-account-levels").fetchSemanticsNode().boundsInRoot
            assertTrue(loginChoices.right <= menuLevels.left, "Login choices must open to the left")
            assertTrue(onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot.top == chart.top, "Account menu must not move the chart")
            onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
            onNodeWithTag("tablet-expanded-accounts").assertDoesNotExist()
            onNodeWithTag("tablet-account-toggle").performClick()
            onNodeWithTag("quick-account-picker").performClick()
            val childChoices = onNodeWithTag("tablet-account-choices").fetchSemanticsNode().boundsInRoot
            val childLevels = onNodeWithTag("tablet-account-levels").fetchSemanticsNode().boundsInRoot
            assertTrue(childChoices.right <= childLevels.left, "Child account choices must open to the left")
            val childShot = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-account-choices.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", childShot)
            onNodeWithTag("quick-account-${account.id}").performClick()
            onNodeWithTag("tablet-expanded-accounts").assertDoesNotExist()
            onNodeWithTag("tablet-account-toggle").performClick()
            onNodeWithTag("tablet-account-toggle").performClick()
            onNodeWithTag("tablet-expanded-accounts").assertDoesNotExist()
            val screenshot = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", screenshot)

            if (width < 950) {
                onNodeWithTag("desktop-order").assertDoesNotExist()
                onNodeWithTag("rail-order").performClick()
                onNodeWithTag("tablet-drawer-scrim").assertIsDisplayed()
            } else {
                onNodeWithTag("tablet-drawer").assertDoesNotExist()
                onNodeWithTag("desktop-market").assertDoesNotExist()
            }
            onNodeWithTag("desktop-order").assertIsDisplayed()
            val orderBounds = onNodeWithTag("desktop-order").fetchSemanticsNode().boundsInRoot
            if (height > width) {
                onNodeWithTag("tablet-bottom-order").assertIsDisplayed()
                assertTrue(orderBounds.width <= 431f && orderBounds.top > height * .25f && orderBounds.bottom <= height)
            } else assertTrue(orderBounds.width <= if (width < 950) 328f else 272f)
            onNodeWithTag("order-estimates-toggle").assertIsDisplayed()
            onNodeWithTag("order-quantity").assertExists()
            onNodeWithTag("review-order").assertIsDisplayed()
            val orderShot = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-order.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", orderShot)
            onNodeWithTag("fullscreen-ticket-close").performClick()
            onNodeWithTag("desktop-order").assertDoesNotExist()
            onNodeWithTag("rail-market").performClick()
            assertTrue(onNodeWithTag("desktop-sidebar").fetchSemanticsNode().boundsInRoot.width <= if (width < 950) 328f else 280f)
            val marketShot = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-market.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", marketShot)
            onNodeWithTag("rail-analytics").performClick()
            assertTrue(onNodeWithTag("desktop-analytics").fetchSemanticsNode().boundsInRoot.width <= 460f)
            val analyticsShot = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-analytics.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", analyticsShot)
            onNodeWithTag("rail-analytics").performClick()
            onNodeWithTag("desktop-analytics").assertDoesNotExist()
            onNodeWithTag("desktop-market").assertDoesNotExist()
            onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
            onNodeWithTag("chart-layout-TWO_COLUMNS").assertExists()
            onNodeWithText("平仓全部子账户？").assertDoesNotExist()
            onNodeWithTag("chart-layout-SINGLE").performClick()
            onNodeWithTag("rail-terminal").performClick()
            val openTradeBar = onNodeWithTag("desktop-terminal-bar").fetchSemanticsNode().boundsInRoot
            val actions = onNodeWithTag("tablet-flatten-actions").fetchSemanticsNode().boundsInRoot
            val selected = onNodeWithTag("flatten-selected-account").fetchSemanticsNode().boundsInRoot
            val all = onNodeWithTag("flatten-all-accounts").fetchSemanticsNode().boundsInRoot
            assertTrue(actions.bottom <= openTradeBar.top && actions.left >= chart.right - 1f && selected.right + 7f <= all.left && selected.height >= 40f && all.height >= 40f)
            val trading = File("../artifacts/desktop-tabs/tablet-${platform.name.lowercase()}-${width}x${height}-trading.png")
                .also { it.parentFile.mkdirs() }
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", trading)
            onNodeWithTag("flatten-selected-account").assertIsEnabled().performClick()
            onNodeWithText("平仓此子账户？").assertExists()
            onNodeWithTag("confirm-bulk-flatten").assertTextEquals("确认平仓此子账户")
            onNodeWithTag("cancel-bulk-flatten").performClick()
            onNodeWithTag("flatten-all-accounts").performClick()
            onNodeWithText("平仓全部子账户？").assertExists()
            onNodeWithTag("tablet-flatten-scope").assertIsDisplayed()
            onNodeWithTag("confirm-bulk-flatten").assertIsDisplayed().assertTextContains("确认平仓全部", substring = true)
                .assertTextContains("个子账户", substring = true)
            onNodeWithTag("cancel-bulk-flatten").performClick()
            assertEquals(initialPositions, broker.openSession(account.id).state.value.positions.size, "Cancellation must not close positions")
        }

    @Test fun mediumAndroidTabletKeepsLayoutAndFlattenControlsSeparate() =
        verifySeparatedTabletActions(ChartPlatform.ANDROID, 1024, 768)

    @Test fun portraitAndroidTabletKeepsLayoutAndFlattenControlsSeparate() =
        verifySeparatedTabletActions(ChartPlatform.ANDROID, 800, 1200)

    @Test fun ipadKeepsLayoutAndFlattenControlsSeparate() =
        verifySeparatedTabletActions(ChartPlatform.IOS, 1024, 768)

    @Test fun tabletSwitchesLoginAndOnlyShowsItsOwnSubaccounts() = runDesktopComposeUiTest(width = 1024, height = 768) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        val first = runtime.registry.plugins[0]
        val second = runtime.registry.plugins[1]
        val alternate = first.accounts[1]
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(1024.dp, 768.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("tablet-account-toggle").performClick()
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-account-${alternate.id}").performClick()
        onNodeWithTag("tablet-account-toggle").assertTextContains(alternate.name, substring = true)
        onNodeWithTag("tablet-account-toggle").performClick()
        onNodeWithTag("quick-login-picker").performClick()
        onNodeWithTag("quick-login-${second.descriptor.id}").performClick()
        onNodeWithTag("tablet-account-toggle").assertTextContains(second.descriptor.name, substring = true)
        onNodeWithTag("tablet-account-toggle").performClick()
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("quick-account-${alternate.id}").assertDoesNotExist()
        onNodeWithTag("quick-account-${second.accounts[0].id}").assertExists()
    }

    @Test fun tabletPanelResizingPersistsSeparatelyFromDesktop() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(runtime) }
        } }
        val before = runtime.desktopLayout.preferences.value
        onNodeWithTag("resize-sidebar").performTouchInput { swipe(center, center + Offset(-35f, 0f)) }
        onNodeWithTag("resize-order").performTouchInput { swipe(center, center + Offset(-35f, 0f)) }
        val after = runtime.desktopLayout.preferences.value
        assertTrue(after.tabletSidebarWidth > before.tabletSidebarWidth)
        assertTrue(after.tabletOrderWidth > before.tabletOrderWidth)
        assertEquals(before.sidebarWidth, after.sidebarWidth)
        assertEquals(before.orderWidth, after.orderWidth)
        assertTrue(runBlocking { runtime.desktopLayout.save() })
        assertEquals(after, DesktopLayoutController(store).preferences.value)
    }

    @Test fun androidTabletCreatesSwitchesReordersAndRestoresTabsWithoutDetaching() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val store = MemorySnapshotStore()
        val broker = OfflineOrderBroker()
        fun newRuntime() = TradingRuntime(store, listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
        var runtime by mutableStateOf(newRuntime())
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            val current = runtime
            key(current) { Box(Modifier.requiredSize(1440.dp, 900.dp)) { TradingScreen(current) } }
        } }
        runOnIdle {
            val first = broker.market.value.quotes.getValue("TESTZ6").copy(lastTrade = 550000, settlement = 555000)
            val second = broker.market.value.quotes.getValue("OTHRZ6").copy(lastTrade = 551000, settlement = 550000)
            broker.market.value = broker.market.value.copy(quotes = mapOf("TESTZ6" to first, "OTHRZ6" to second), revision = 1)
        }
        onNodeWithTag("tablet-workspace-header").assertIsDisplayed()
        onNodeWithTag("desktop-workspace").assertIsDisplayed()
        onNodeWithTag("desktop-panel-rail").assertIsDisplayed()
        onNodeWithTag("tablet-account-toggle").assertIsDisplayed()
        onNodeWithTag("tablet-flatten-actions").assertIsDisplayed()
        val chartToolbar = onNodeWithTag("chart-toolbar").fetchSemanticsNode().boundsInRoot
        val header = onNodeWithTag("tablet-workspace-header").fetchSemanticsNode().boundsInRoot
        val order = onNodeWithTag("rail-order").fetchSemanticsNode().boundsInRoot
        assertTrue(header.bottom <= chartToolbar.top && order.right >= 1428f)
        onNodeWithTag("open-order").assertDoesNotExist()
        onNodeWithTag("desktop-trade-tab-POSITIONS").assertIsDisplayed()
        mainClock.autoAdvance = false
        fun clickAndSettle(node: SemanticsNodeInteraction) {
            node.performClick()
            mainClock.advanceTimeBy(1000)
        }
        clickAndSettle(onNodeWithTag("rail-analytics").performScrollTo())
        onNodeWithTag("desktop-analytics").assertIsDisplayed()
        clickAndSettle(onNodeWithTag("rail-market").performScrollTo())
        clickAndSettle(onNodeWithTag("open-settings").performScrollTo())
        onNodeWithTag("settings-page").assertIsDisplayed()
        clickAndSettle(onNodeWithTag("close-settings"))
        clickAndSettle(onNodeWithTag("reset-desktop-layout"))
        clickAndSettle(onNodeWithTag("cancel-reset-desktop-layout"))
        onNodeWithTag("rail-new-chart").assertDoesNotExist()
        onNodeWithTag("nav-4").assertDoesNotExist()
        onNodeWithTag("workspace-price-main", useUnmergedTree = true).assertTextEquals("5,500.00")
        onNodeWithTag("workspace-change-main", useUnmergedTree = true).assertTextContains("−0.90%", substring = true)
        clickAndSettle(onNodeWithTag("chart-new-workspace").assertIsDisplayed())
        onNodeWithTag("workspace-tab-c1").assertDoesNotExist()
        onNodeWithTag("workspace-copy").assertIsDisplayed()
        assertTrue(onNodeWithTag("workspace-new-menu").fetchSemanticsNode().boundsInRoot.width in 241f..245f)
        clickAndSettle(onNodeWithTag("workspace-blank").assertIsDisplayed())
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("detach-workspace-main").assertDoesNotExist()
        onNodeWithTag("detach-workspace-c1").assertDoesNotExist()
        clickAndSettle(onNodeWithTag("chart-symbol"))
        clickAndSettle(onNodeWithTag("symbol-option-OTHRZ6"))
        onNodeWithTag("workspace-price-c1", useUnmergedTree = true).assertTextEquals("5,510.00")
        onNodeWithTag("workspace-change-c1", useUnmergedTree = true).assertTextContains("+0.18%", substring = true)
        waitUntil(timeoutMillis = 5_000) { broker.quoteWatches.lastOrNull()?.containsAll(listOf("TESTZ6", "OTHRZ6")) == true }
        clickAndSettle(onNodeWithTag("chart-layout-menu").performScrollTo())
        clickAndSettle(onNodeWithTag("chart-layout-TWO_COLUMNS"))
        onNodeWithTag("split-cell-c1s1").assertExists()
        clickAndSettle(onNodeWithTag("workspace-tab-main"))
        onNodeWithTag("split-cell-c1s1").assertDoesNotExist()
        onNodeWithTag("chart-symbol").assertTextContains("TESTZ6", substring = true)
        clickAndSettle(onNodeWithTag("workspace-tab-c1"))
        onNodeWithTag("chart-symbol").assertTextContains("OTHRZ6", substring = true)
        onNodeWithTag("split-cell-c1s1").assertExists()
        val from = onNodeWithTag("workspace-tab-c1")
        val bounds = from.fetchSemanticsNode().boundsInRoot
        val target = onNodeWithTag("workspace-tab-main").fetchSemanticsNode().boundsInRoot
        val delta = target.center.x - bounds.center.x - 25f
        from.performTouchInput { swipe(center, center + Offset(delta, 0f), durationMillis = 500) }
        mainClock.advanceTimeBy(1000)
        assertTrue(onNodeWithTag("workspace-tab-c1").fetchSemanticsNode().boundsInRoot.left <
            onNodeWithTag("workspace-tab-main").fetchSemanticsNode().boundsInRoot.left)
        // A vertical gesture on a tablet never creates a separate OS window.
        onNodeWithTag("workspace-tab-c1").performTouchInput { swipe(center, center + Offset(0f, 80f)) }
        mainClock.advanceTimeBy(1000)
        onNodeWithTag("workspace-tab-c1").assertExists()
        onNodeWithTag("detach-workspace-c1").assertDoesNotExist()
        assertTrue(runBlocking { runtime.desktopWorkspaceSaver!!.invoke() })
        assertEquals(listOf("c1", "main"), runtime.chartPreferences.preferences.value.workspaceOrder)
        runOnIdle { runtime = newRuntime() }
        mainClock.advanceTimeBy(1000)
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onNodeWithTag("workspace-tab-c1").fetchSemanticsNode().boundsInRoot.left <
            onNodeWithTag("workspace-tab-main").fetchSemanticsNode().boundsInRoot.left)
        clickAndSettle(onNodeWithTag("workspace-tab-c1"))
        onNodeWithTag("chart-symbol").assertTextContains("OTHRZ6", substring = true)
        onNodeWithTag("split-cell-c1s1").assertExists()
        assertTrue(broker.placed.isEmpty())
        val out = File("../artifacts/desktop-tabs/android-tablet-tabs.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", out)
        mainClock.autoAdvance = true
    }

    @Test fun portraitAndroidTabletAlsoSwitchesWorkspacesWithoutDetaching() = runDesktopComposeUiTest(width = 800, height = 1200) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(800.dp, 1200.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("tablet-workspace-header").assertIsDisplayed()
        onNodeWithTag("desktop-workspace").assertIsDisplayed()
        onNodeWithTag("rail-order").assertIsDisplayed()
        onNodeWithTag("rail-order").performClick()
        mainClock.advanceTimeBy(500)
        onNodeWithTag("tablet-bottom-order").assertIsDisplayed()
        onNodeWithTag("tablet-drawer").assertDoesNotExist()
        onNodeWithTag("desktop-order").assertIsDisplayed()
        onNodeWithTag("rail-market").performClick()
        onNodeWithTag("desktop-order").assertDoesNotExist()
        onNodeWithTag("desktop-market").assertIsDisplayed()
        onNodeWithTag("tablet-drawer-scrim").performClick()
        onNodeWithTag("tablet-drawer").assertDoesNotExist()
        onNodeWithTag("open-order").assertDoesNotExist()
        onNodeWithTag("tablet-account-toggle").performClick()
        onNodeWithTag("quick-account-picker").assertIsDisplayed()
        onNodeWithTag("tablet-account-toggle").performClick()
        onNodeWithTag("rail-analytics").assertExists()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        onNodeWithTag("workspace-tab-c1").assertDoesNotExist()
        onNodeWithTag("workspace-copy").assertIsDisplayed()
        assertTrue(onNodeWithTag("workspace-new-menu").fetchSemanticsNode().boundsInRoot.width in 241f..245f)
        onNodeWithTag("workspace-blank").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("detach-workspace-c1").assertDoesNotExist()
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("workspace-tab-c1").performClick()
        onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        onNodeWithTag("split-cell-c1s1").assertExists()
    }

    @Test fun ipadTabletHasTabsAndNoDetachButton() = runDesktopComposeUiTest(width = 1024, height = 768) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.IOS) {
            Box(Modifier.requiredSize(1024.dp, 768.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("desktop-workspace").assertIsDisplayed()
        onNodeWithTag("rail-analytics").assertExists()
        onNodeWithTag("tablet-account-toggle").assertIsDisplayed()
        onNodeWithTag("chart-new-workspace").assertIsDisplayed().performClick()
        onNodeWithTag("workspace-blank").assertIsDisplayed().performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("workspace-tab-c1").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("detach-workspace-c1").assertDoesNotExist()
        onNodeWithTag("workspace-tab-main").performClick()
        onNodeWithTag("workspace-tab-c1").performClick()
    }

    @Test fun phoneKeepsItsExistingInterface() = runDesktopComposeUiTest(width = 412, height = 860) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(412.dp, 860.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("tablet-workspace-header").assertDoesNotExist()
        onNodeWithTag("chart-workspace-tabs").assertDoesNotExist()
        onNodeWithTag("chart-new-workspace").assertDoesNotExist()
        onNodeWithTag("quick-login-picker").assertIsDisplayed()
    }
}

