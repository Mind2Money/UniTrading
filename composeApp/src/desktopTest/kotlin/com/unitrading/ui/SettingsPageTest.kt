package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.IndicatorLineStyle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SettingsPageTest {
    @get:Rule val compose = createComposeRule()

    private fun render(width: Int = 400, height: Int = 840, light: Boolean = false, fontScale: Float = 1f,
        soundPlayer: TradeSoundPlayer? = null, updates: AppUpdates? = null, platform: ChartPlatform = nativeChartPlatform): TradingRuntime {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        runtime.paused.value = true
        if (light) runBlocking { runtime.theme.apply(ThemeSettings(ThemePreset.LIGHT)) }
        compose.setContent { CompositionLocalProvider(LocalDensity provides Density(.75f, fontScale), LocalChartPlatform provides platform) {
            Box(Modifier.requiredSize(width.dp, height.dp)) { TradingScreen(runtime, soundPlayer = soundPlayer, updates = updates) }
        } }
        return runtime
    }

    @Test fun bidAskSwitchAndPriceAxisMenuStayInSync() {
        val runtime = render(1200, 890, light = true, platform = ChartPlatform.DESKTOP)
        val trading = runtime.tradingPreferences.preferences.value
        fun open() {
            compose.onNodeWithTag("open-settings").performClick()
            compose.onNodeWithTag("settings-search").performTextReplacement("Bid/Ask")
        }
        open()
        val option = compose.onNodeWithTag("settings-bid-ask")
        option.assertIsDisplayed().assertIsOff().performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.priceAxis.bidAskLines }
        option.assertIsOn()
        capture("settings-bid-ask")
        compose.onNodeWithTag("close-settings").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithTag("axis-menu-labels").performClick()
        compose.onNodeWithTag("axis-menu-bid-ask").performClick()
        compose.waitUntil(5_000) { !runtime.chartPreferences.preferences.value.priceAxis.bidAskLines }
        compose.onNodeWithTag("axis-menu-colors").performScrollTo().performClick()
        compose.onNodeWithTag("axis-colors-save").performClick()
        open()
        option.assertIsOff()
        assertEquals(trading, runtime.tradingPreferences.preferences.value)
    }

    @Test fun cooldownIsSearchableAndHardModeRequiresConfirmation() {
        render(width = 1200, height = 890, light = true, platform = ChartPlatform.DESKTOP)
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-search").performTextReplacement("冷静期")
        compose.onNodeWithTag("edit-loss-cooldown").assertIsDisplayed().performClick()
        val threshold = compose.onNodeWithTag("cooldown-loss")
        threshold.assertTextContains("100").performTextReplacement("-10")
        compose.onNodeWithTag("save-cooldown-settings").assertIsNotEnabled()
        threshold.performTextReplacement("1.125")
        compose.onNodeWithTag("save-cooldown-settings").assertIsNotEnabled()
        threshold.performTextReplacement("0")
        compose.onNodeWithTag("save-cooldown-settings").assertIsEnabled()
        threshold.performTextReplacement("100.25")
        compose.onNodeWithTag("cooldown-minutes").performTextReplacement("0")
        compose.onNodeWithTag("save-cooldown-settings").assertIsNotEnabled()
        compose.onNodeWithTag("cooldown-minutes").performTextReplacement("10")
        compose.onNodeWithTag("cooldown-hard").performScrollTo().performClick()
        compose.onNodeWithTag("save-cooldown-settings").assertIsEnabled().performClick()
        compose.onNodeWithText("≥ 100.25", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("confirm-hard-cooldown").assertIsDisplayed()
    }

    @Test fun desktopDensityAndSidebarAreSearchableAndIndependentOfTrading() {
        val runtime = render(width = 1200, height = 890, light = true, platform = ChartPlatform.DESKTOP)
        val prefs = runtime.tradingPreferences
        val trade = prefs.preferences.value
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-search").performTextReplacement("界面密度")
        compose.onNodeWithTag("settings-ui-density-COMPACT").assertDoesNotExist()
        compose.onNodeWithTag("settings-ui-density-STANDARD").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag("settings-ui-density-COMFORTABLE").assertIsDisplayed().performClick()
        compose.waitUntil(5000) { prefs.desktopAppearance.value.density == DesktopDensity.COMFORTABLE }
        compose.onNodeWithTag("settings-ui-density-STANDARD").performClick()
        compose.waitUntil(5000) { prefs.desktopAppearance.value.density == DesktopDensity.STANDARD }
        compose.onNodeWithTag("settings-search").performTextReplacement("右侧导航")
        compose.onNodeWithTag("settings-icons-only").assertIsDisplayed().performClick()
        compose.waitUntil(5000) { prefs.desktopAppearance.value.iconsOnly }
        compose.onNodeWithTag("settings-rail-items").assertIsDisplayed().performClick()
        compose.onNodeWithTag("rail-visible-ANALYSIS").assertIsDisplayed().performClick()
        compose.onNodeWithTag("rail-visible-ORDER").assertDoesNotExist()
        compose.onNodeWithTag("rail-apply").performClick()
        compose.waitUntil(5000) { "ANALYSIS" in prefs.desktopAppearance.value.hiddenRail }
        compose.onNodeWithTag("rail-analytics").assertDoesNotExist()
        assertEquals(trade, prefs.preferences.value)
    }

    @Test fun desktopSearchReturnsUsableRowsAcrossCategories() {
        render(width = 1200, height = 890, light = true, platform = ChartPlatform.DESKTOP)
        compose.onNodeWithTag("open-settings").performClick()
        val search = compose.onNodeWithTag("settings-search")
        fun query(text: String) {
            search.assertIsDisplayed().performTextReplacement(text)
            compose.waitForIdle()
        }
        for (term in listOf("品控", "手数", "品种限制", "手数与品控限制")) {
            query(term)
            compose.onNodeWithTag("edit-account-order-limits").assertIsDisplayed()
            compose.onNodeWithTag("settings-trade-sounds").assertDoesNotExist()
        }
        capture("desktop-settings-limits-result")
        compose.onNodeWithTag("edit-account-order-limits").performClick()
        assertFooter("cancel-account-order-limits", "save-account-order-limits")
        capture("desktop-settings-limits-editor")
        compose.onNodeWithTag("cancel-account-order-limits").performClick()
        compose.onNodeWithTag("edit-account-order-limits").assertIsDisplayed()
        for (term in listOf("快捷键", "HOTKEYS")) {
            query(term)
            compose.onNodeWithTag("settings-keyboard-trading").assertIsDisplayed()
            compose.onNodeWithTag("settings-shortcuts").assertIsDisplayed()
            compose.onNodeWithTag("settings-skip-confirmation").assertDoesNotExist()
            compose.onNodeWithTag("edit-account-order-limits").assertDoesNotExist()
        }
        query("快捷键")
        capture("desktop-settings-shortcuts-result")
        compose.onNodeWithTag("settings-shortcuts").performClick()
        assertFooter("settings-editor-cancel", "shortcuts-save")
        compose.onNodeWithTag("settings-editor-cancel").performClick()
        query("不存在的功能")
        compose.onNodeWithText("没有匹配的设置").assertIsDisplayed()
        compose.onNodeWithTag("settings-search-clear").performClick()
        compose.onNodeWithTag("settings-account").assertExists()
    }

    private fun assertFooter(cancel: String, save: String) {
        val pane = compose.onNodeWithTag("settings-page").fetchSemanticsNode().boundsInRoot
        val left = compose.onNodeWithTag(cancel).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val right = compose.onNodeWithTag(save).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(left.right <= right.left && left.center.y in right.top..right.bottom)
        assertTrue(pane.right - right.right in 0f..36f && pane.bottom - right.bottom in 0f..36f)
    }

    @Test fun fillSoundsOnlyAppearInsideTradingAndStillOpenWithTheSwitchOff() {
        val runtime = render(width = 1200, height = 800, light = true, platform = ChartPlatform.DESKTOP)
        fun tap(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        tap("open-settings")
        compose.onNodeWithTag("settings-nav-fill-audio").assertDoesNotExist()
        tap("settings-nav-SETTINGS_TRADING")
        tap("fill-audio-settings")
        compose.onNodeWithTag("fill-enabled").assertIsOff()
        FillMode.entries.forEach { compose.onNodeWithTag("fill-mode-$it").assertIsDisplayed() }
        compose.onNodeWithTag("fill-mode-CLASSIC").assertDoesNotExist()
        compose.onNodeWithTag("fill-mode-TONE").assertDoesNotExist()
        tap("fill-mode-PRODUCT")
        compose.onNodeWithTag("fill-kind").assertDoesNotExist()
        compose.onNodeWithTag("fill-volume-value").performTextReplacement("64")
        tap("fill-enabled")
        tap("fill-save")
        compose.waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.tradeSounds }
        assertEquals(FillMode.PRODUCT, runtime.tradingPreferences.preferences.value.fillAudio.mode)
        tap("settings-trade-sounds")
        compose.waitUntil(timeoutMillis = 5_000) { !runtime.tradingPreferences.preferences.value.tradeSounds }
        compose.onNodeWithTag("fill-audio-dialog").assertDoesNotExist()
        tap("fill-audio-settings")
        compose.onNodeWithTag("fill-enabled").assertIsOff()
        compose.onNodeWithTag("fill-mode-PRODUCT").assertIsSelected()
        compose.onNodeWithTag("fill-volume-value").assertTextContains("64")
    }

    @Test fun spreadAndInstrumentVoiceCanBeConfiguredIndependently() {
        val runtime = render(width = 1200, height = 890, light = true, platform = ChartPlatform.DESKTOP)
        fun click(tag: String) = compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
        click("open-settings")
        compose.onNodeWithTag("settings-search").performTextReplacement("点差")
        compose.onNodeWithTag("settings-spread-BOTH").assertIsSelected()
        click("settings-spread-TICKS")
        compose.waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.spreadDisplay == SpreadDisplay.TICKS }
        compose.onNodeWithTag("settings-search").performTextReplacement("品种语音")
        click("fill-audio-settings")
        click("fill-mode-PRODUCT")
        compose.onNodeWithText("播报语言").assertExists()
        compose.onNodeWithTag("fill-language").assertTextContains("跟随界面 · 女声")
        compose.onNodeWithTag("fill-phrase").assertTextEquals("微型轻质原油期货空单已成交。")
        click("fill-language")
        click("fill-language-ENGLISH")
        compose.onNodeWithTag("fill-phrase").assertTextEquals("Micro WTI Crude Oil Futures. Short position opened.")
        click("fill-save")
        compose.waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.fillAudio.mode == FillMode.PRODUCT }
        val saved = runtime.tradingPreferences.preferences.value
        assertEquals(SpeechLanguage.ENGLISH, saved.fillAudio.language)
        assertEquals(SpreadDisplay.TICKS, saved.spreadDisplay)
        assertTrue(!saved.tradeSounds)
    }

    @Test fun desktopAppearanceAndCacheEditorsKeepFooterVisible() {
        render(width = 1200, height = 780, platform = ChartPlatform.DESKTOP)
        compose.onNodeWithTag("open-settings").performClick()
        for ((query, open, confirm) in listOf(
            Triple("主题", "open-theme", "theme-save"),
            Triple("K线颜色", "settings-candle-colors", "theme-save"),
            Triple("线条样式", "settings-axis-colors", "axis-colors-save"),
            Triple("交易日", "settings-trading-day-divider", "trading-day-divider-save"),
            Triple("K线缓存", "settings-candle-cache", "candle-cache-count-save"),
        )) {
            compose.onNodeWithTag("settings-search").performTextReplacement(query)
            compose.onNodeWithTag(open).assertIsDisplayed().performClick()
            val cancel = if (confirm == "theme-save") "theme-cancel" else "settings-editor-cancel"
            assertFooter(cancel, confirm)
            compose.onNodeWithTag(cancel).performClick()
        }
    }

    @Test fun bothPhonePlatformsKeepTheirSettingsAndStackedRiskEditor() {
        val platform = androidx.compose.runtime.mutableStateOf(ChartPlatform.ANDROID)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(OfflineOrderBroker())).apply { paused.value = true }
        compose.setContent { CompositionLocalProvider(LocalChartPlatform provides platform.value, LocalDensity provides Density(1f)) {
            Box(Modifier.requiredSize(400.dp, 760.dp)) { TradingScreen(runtime) }
        } }
        for (os in listOf(ChartPlatform.ANDROID, ChartPlatform.IOS)) {
            compose.runOnIdle { platform.value = os }
            compose.onNodeWithTag("nav-3").performClick()
            compose.onNodeWithTag("settings-font-STANDARD").assertDoesNotExist()
            compose.onNodeWithTag("settings-nav-SETTINGS_RISK").assertDoesNotExist()
            compose.onNodeWithTag("edit-loss-cooldown").performScrollTo().performClick()
            compose.onNodeWithTag("cooldown-loss").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("cooldown-minutes").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("cancel-cooldown-settings").performClick()
            compose.onNodeWithTag("edit-account-order-limits").performScrollTo().performClick()
            compose.onNodeWithText("最大持仓（张，留空不限）", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("cancel-account-order-limits").performClick()
            compose.onNodeWithTag("edit-account-brackets").assertDoesNotExist()
            compose.onNodeWithTag("account-bracket-loss").assertDoesNotExist()
            compose.onNodeWithTag("account-bracket-profit").assertDoesNotExist()
            compose.onNodeWithTag("account-mode-sizing").assertDoesNotExist()
        }
    }

    private fun capture(name: String) {
        val target = File("../artifacts/$name.png"); target.parentFile.mkdirs()
        ImageIO.write(compose.onNodeWithTag("settings-page").captureToImage().toAwtImage(), "png", target)
    }

    @Test fun cacheSettingsClearOnlyTradovateEvenWhenRithmicIsSelected() {
        class ChartBroker(id: String) : BrokerPlugin {
            override val descriptor = BrokerDescriptor(id, id, "", true, BrokerEnvironment.REMOTE_DEMO)
            override val capabilities = BrokerCapabilities()
            override val instruments = emptyList<Instrument>()
            override val accounts = emptyList<AccountInfo>()
            override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
            override val market = MutableStateFlow(MarketSnapshot())
            var cleared: Set<String>? = null
            override fun chartSymbols() = setOf("@MES")
            override suspend fun clearChartHistory(symbols: Set<String>?) { cleared = symbols }
            override fun openSession(accountId: String): AccountSession = error("unused")
            override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        }
        val rim = ChartBroker("rithmic-paper-rim")
        val tdv = ChartBroker("tradovate-demo-tdv")
        val secondTdv = ChartBroker("tradovate-live-other")
        val runtime = TradingRuntime(MemorySnapshotStore(), additionalPlugins = listOf(rim, tdv, secondTdv))
        compose.setContent { TradingTheme {
            SettingsPage(runtime, rim, "", rim.market.value, false, onBroker = {}, onAccount = {},
                onActivity = {}, onConnect = {}, onDisconnect = {}, onForgotten = {}, onSync = {}, onReset = {})
        } }
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        compose.onNodeWithTag("settings-candle-cache").performScrollTo().performClick()
        compose.onNodeWithTag("candle-cache-symbol-@MES").performClick()
        compose.onNodeWithTag("candle-cache-delete").performClick()
        compose.onNodeWithTag("candle-cache-confirm-delete").performClick()
        compose.waitUntil(5_000) { tdv.cleared != null && secondTdv.cleared != null }
        assertEquals(setOf("@MES"), tdv.cleared)
        assertEquals(tdv.cleared, secondTdv.cleared)
        assertNull(rim.cleared)
    }

    @Test fun phoneCanEditCandleCacheAndRejectTooSmallValues() {
        val runtime = render(width = 360, height = 640, platform = ChartPlatform.ANDROID)
        compose.onNodeWithTag("nav-3").performClick()
        compose.onNodeWithTag("settings-replay-cache").assertDoesNotExist()
        compose.onNodeWithTag("settings-candle-cache").performScrollTo().performClick()
        compose.onNodeWithTag("candle-cache-count-input").performTextClearance()
        compose.onNodeWithTag("candle-cache-count-input").performTextInput("9999")
        compose.onNodeWithTag("candle-cache-count-save").assertIsNotEnabled()
        compose.onNodeWithText("范围 10000–50000 根", substring = true).assertExists()
        compose.onNodeWithTag("candle-cache-count-input").performTextClearance()
        compose.onNodeWithTag("candle-cache-count-input").performTextInput("12000")
        compose.onNodeWithTag("candle-cache-count-save").performClick()
        compose.waitUntil(5_000) { runtime.candleCacheSettings.size.value == 12_000 }
        compose.onNodeWithText("没有匹配的品种").assertExists()
    }

    @Test fun tabletCanSaveReplayRetentionSeparatelyFromChartRetention() {
        val runtime = render(width = 1100, height = 900, platform = ChartPlatform.ANDROID)
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").assertIsDisplayed().performClick()
        compose.onNodeWithTag("settings-replay-cache").performScrollTo().performClick()
        val input = compose.onNodeWithTag("replay-cache-count-input")
        input.performTextInput("1200")
        compose.onNodeWithTag("replay-cache-count-save").performClick()
        compose.waitUntil(5_000) { runtime.replayHistory.limit.value == 1_200 }
        assertEquals(10_000, runtime.candleCacheSettings.size.value)
        input.performTextClearance()
        compose.onNodeWithTag("replay-cache-count-save").performClick()
        compose.waitUntil(5_000) { runtime.replayHistory.limit.value == null }
    }

    @Test fun timeZoneIsInAppearanceSettingsAndSupportsUtcExtremes() {
        val runtime = render(width = 1100, height = 900)
        compose.onNodeWithTag("chart-timezone-menu").assertDoesNotExist()
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        compose.onNodeWithTag("settings-chart-timezone").performScrollTo()
            .assert(hasAnyAncestor(hasTestTag("settings-chart-section"))).performClick()
        compose.onNodeWithTag("settings-timezone-UTC_MINUS_12").assertExists()
        compose.onNodeWithTag("settings-timezone-UTC_PLUS_14").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.chartTimeZone == ChartTimeZone.UTC_PLUS_14 }
        compose.onNodeWithTag("settings-chart-timezone").assertTextContains("UTC+14", substring = true)
    }

    @Test fun phoneTransfersChartsAndSavesTransparencyWithTheColor() {
        val runtime = render(width = 360, height = 640, platform = ChartPlatform.ANDROID)
        fun tap(id: String) = compose.onNodeWithTag(id).performScrollTo().performClick()
        compose.onNodeWithTag("nav-3").performClick()
        tap("settings-templates")
        compose.onNodeWithTag("chart-template-import").assertIsDisplayed()
        compose.onNodeWithTag("chart-template-export").assertIsDisplayed()
        compose.onNodeWithTag("chart-templates-close").performClick()
        tap("settings-axis-colors")
        tap("axis-color-label")
        tap("axis-color-label-swatch-805AD5")
        compose.onNodeWithTag("axis-color-label-transparency").performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) { it(.5f) }
        tap("axis-color-label-close")
        compose.onNodeWithTag("axis-colors-save").performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.axisColors.label == "#805AD580" }
        tap("settings-axis-colors")
        tap("axis-color-label")
        compose.onNodeWithTag("axis-color-label-hex").assertTextContains("#805AD580")
    }

    @Test fun phoneAppearanceEditsTheSameAxisColorsAndCanCancel() {
        val runtime = render(width = 360, height = 640, platform = ChartPlatform.ANDROID)
        compose.onNodeWithTag("nav-3").performClick()
        val row = compose.onNodeWithTag("settings-axis-colors")
        row.performScrollTo().assert(hasAnyAncestor(hasTestTag("settings-chart-section"))).performClick()
        compose.onNodeWithTag("axis-color-label").performScrollTo().performClick()
        compose.onNodeWithTag("axis-color-label-swatch-805AD5").performScrollTo().performClick()
        compose.onNodeWithTag("axis-color-label-close").performScrollTo().performClick()
        compose.onNodeWithTag("axis-colors-save").performClick()
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.axisColors.label == "#805AD5" }
        row.performScrollTo().performClick()
        compose.onNodeWithTag("axis-colors-reset").performScrollTo().performClick()
        compose.onNodeWithTag("axis-colors-back").performClick()
        compose.waitForIdle()
        assertEquals("#805AD5", runtime.chartPreferences.preferences.value.axisColors.label)
    }

    @Test fun tradingDayDividersSaveTheirVisibilityColorWidthAndPattern() {
        val runtime = render(width = 360, height = 640, platform = ChartPlatform.ANDROID)
        compose.onNodeWithTag("nav-3").performClick()
        val row = compose.onNodeWithTag("settings-trading-day-divider")
        row.performScrollTo().assert(hasAnyAncestor(hasTestTag("settings-chart-section"))).performClick()
        compose.onNodeWithTag("trading-day-divider-visible").assertIsOff().performClick()
        compose.onNodeWithTag("trading-day-divider-color").performTextReplacement("#2458A4")
        compose.onNodeWithTag("trading-day-divider-width").performClick()
        compose.onNodeWithTag("trading-day-divider-width-3").performClick()
        compose.onNodeWithTag("trading-day-divider-pattern").performClick()
        compose.onNodeWithTag("trading-day-divider-pattern-DOTTED").performClick()
        compose.onNodeWithTag("trading-day-divider-save").performClick()
        val expected = TradingDayDividerSettings(true, "#2458A4", IndicatorLineStyle(3f, IndicatorLinePattern.DOTTED))
        compose.waitUntil(5_000) { runtime.chartPreferences.preferences.value.tradingDayDivider == expected }
        row.performClick()
        compose.onNodeWithTag("trading-day-divider-visible").assertIsOn()
        compose.onNodeWithTag("trading-day-divider-color").assertTextEquals("#2458A4")
        compose.onNodeWithTag("trading-day-divider-width").assertTextContains("线宽 3")
        compose.onNodeWithTag("trading-day-divider-pattern").assertTextContains("点线")
    }

    @Test fun phoneGroupsKeepAccountSwitchingAndPreferenceDestinationsAccessible() {
        render()
        compose.onNodeWithTag("nav-3").performClick()
        compose.onNodeWithTag("broker-picker").assertDoesNotExist()
        capture("settings-phone-dark")
        compose.onNodeWithTag("settings-connect").assertDoesNotExist()
        compose.onNodeWithTag("settings-add-connection").performScrollTo().performClick()
        compose.onNodeWithTag("settings-connect").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-connect-rithmic").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-account").performClick()
        compose.onNodeWithTag("broker-picker").assertIsDisplayed()
        compose.onNodeWithTag("settings-account").performClick()
        compose.onNodeWithTag("broker-picker").assertDoesNotExist()
        compose.onNodeWithTag("open-theme").performScrollTo().performClick()
        compose.onNodeWithTag("theme-settings").assertExists()
        compose.onNodeWithTag("theme-cancel").performClick()
        compose.onNodeWithTag("settings-indicators").assertDoesNotExist()
        compose.onNodeWithTag("open-activity").performScrollTo().performClick()
        compose.onNodeWithTag("activity-back").performClick()
        compose.onNodeWithTag("settings-page").assertIsDisplayed()
        compose.onNodeWithTag("mobile-navigation").assertIsDisplayed()
    }

    @Test fun narrowLightPageSupportsLargeTextAndKeepsResetBehindConfirmation() {
        val runtime = render(width = 360, height = 640, light = true, fontScale = 1.3f)
        compose.onNodeWithTag("nav-3").performClick()
        capture("settings-phone-light-large-text")
        compose.onNodeWithTag("settings-reset-demo").performScrollTo().assertIsDisplayed()
        capture("settings-phone-light-actions")
        compose.onNodeWithTag("settings-reset-demo").performClick()
        compose.onNodeWithText("取消").performClick()
        assertTrue(runtime.paused.value)
        compose.onNodeWithTag("settings-page").assertIsDisplayed()
    }

    @Test fun desktopUsesTheSameGroupsAndCanCloseAfterOpeningAnEditor() {
        render(width = 1100, height = 900)
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-account").assertIsDisplayed()
        capture("settings-desktop-dark")
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        compose.onNodeWithTag("open-theme").performScrollTo().performClick()
        compose.onNodeWithTag("theme-settings").assertExists()
        compose.onNodeWithTag("theme-cancel").performClick()
        compose.onNodeWithTag("close-settings").performClick()
        compose.onNodeWithTag("settings-page").assertDoesNotExist()
        compose.onNodeWithTag("trading-chart").assertExists()
    }

    @Test fun desktopExitSavingSwitchStartsOnAndCanBeChanged() {
        val runtime = render(width = 1100, height = 900)
        compose.onNodeWithTag("open-settings").performClick()
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        compose.onNodeWithTag("settings-save-workspace-on-exit").performScrollTo().assertIsOn()
            .assert(hasAnyAncestor(hasTestTag("settings-appearance-section"))).performClick()
        compose.onNodeWithTag("open-activity").assertDoesNotExist()
        compose.onNodeWithTag("settings-nav-SETTINGS_OTHER").assertIsNotSelected()
        compose.waitUntil(5_000) { !runtime.tradingPreferences.preferences.value.saveWorkspaceOnExit }
        compose.onNodeWithTag("settings-save-workspace-on-exit").assertIsOff()
            .assertTextContains("放弃本次图表和窗口布局修改", substring = true)
        compose.onNodeWithTag("settings-save-workspace-on-exit").performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.saveWorkspaceOnExit }
    }

    @Test fun updatesAndOtherHaveSeparatePagesInSidebarOrder() {
        val updates = object : AppUpdates {
            override val currentVersion = "1.7.0"
            override val install = UpdateInstall.MANUAL
            override val check = MutableStateFlow<UpdateCheck>(UpdateCheck.Idle)
            override val checkedAtMs = MutableStateFlow<Long?>(null)
            override val progress = MutableStateFlow<UpdateProgress>(UpdateProgress.Idle)
            override fun checkNow() = Unit
            override fun start(release: ReleasePackage) = Unit
            override fun cancel() = Unit
            override fun finish() = Unit
        }
        val runtime = render(width = 1100, height = 900, updates = updates)
        compose.onNodeWithTag("open-settings").performClick()
        val updatesTab = compose.onNodeWithTag("settings-nav-SETTINGS_UPDATES")
        val otherTab = compose.onNodeWithTag("settings-nav-SETTINGS_OTHER")
        assertTrue(otherTab.fetchSemanticsNode().boundsInRoot.top >= updatesTab.fetchSemanticsNode().boundsInRoot.bottom)
        updatesTab.performClick()
        compose.onNodeWithTag("settings-auto-update-check").performScrollTo().assertIsOn().performClick()
        compose.waitUntil(5_000) { !runtime.tradingPreferences.preferences.value.autoCheckUpdates }
        compose.onNodeWithTag("settings-auto-update-check").assertIsOff()
        compose.onNodeWithTag("update-privacy").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("settings-other-section").assertDoesNotExist()
        otherTab.performClick().assertIsSelected()
        compose.onNodeWithTag("update-privacy").assertDoesNotExist()
        compose.onNodeWithTag("settings-other-section").assertIsDisplayed()
        compose.onNodeWithText("其他").assertExists()
        compose.onNodeWithTag("open-activity").assert(hasAnyAncestor(hasTestTag("settings-other-section")))
        compose.onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        compose.onNodeWithTag("settings-save-workspace-on-exit").assert(hasAnyAncestor(hasTestTag("settings-appearance-section")))
    }

    @Test fun skipConfirmationSwitchAppliesImmediatelyAndResetStillRequiresConfirmation() {
        val runtime = render()
        compose.onNodeWithTag("nav-3").performClick()
        compose.onNodeWithTag("settings-skip-confirmation").performScrollTo().assertIsOff().performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.skipConfirmation }
        compose.onNodeWithTag("settings-skip-confirmation").assertIsOn()
        capture("settings-skip-confirmation")
        compose.onNodeWithTag("settings-reset-demo").performScrollTo().performClick()
        compose.onNodeWithText("重置全部模拟数据？").assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithTag("settings-skip-confirmation").performScrollTo().performClick()
        compose.waitUntil(5_000) { !runtime.tradingPreferences.preferences.value.skipConfirmation }
        compose.onNodeWithTag("nav-1").performClick()
        compose.onNodeWithTag("open-order").performClick()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("desktop-order-confirmation").assertExists()
        compose.onNodeWithTag("confirm-action").assertIsEnabled()
    }

    @Test fun enableHotkeysSwitchHasOneCustomEditorAndNoPresetSelector() {
        val runtime = render(light = true)
        compose.onNodeWithTag("nav-3").performClick()
        val toggle = compose.onNodeWithTag("settings-keyboard-trading")
        fun noPresets() {
            compose.onNodeWithTag("settings-trading-keys-LETTERS").assertDoesNotExist()
            compose.onNodeWithTag("settings-trading-keys-ARROWS").assertDoesNotExist()
        }
        toggle.performScrollTo().assertIsOff().assertTextContains("启用快捷键")
        noPresets()
        toggle.performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.keyboardTrading }
        toggle.assertIsOn()
        noPresets()
        val summary = compose.onNodeWithTag("settings-keyboard-trading-summary", useUnmergedTree = true)
        summary.assertTextContains("下单前需要确认", substring = true)
        compose.onNodeWithTag("settings-skip-confirmation").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.skipConfirmation }
        summary.assertTextContains("已跳过常规交易确认", substring = true)
        assertEquals(TradingPreferences(skipConfirmation = true, keyboardTrading = true), runtime.tradingPreferences.preferences.value)
        runBlocking { runtime.tradingPreferences.setLanguage(UiLanguage.ENGLISH) }
        toggle.performScrollTo().assertTextContains("Enable hotkeys")
        compose.onNodeWithTag("settings-shortcuts").performScrollTo().assertTextContains("Custom hotkeys")
        capture("settings-keyboard-trading")
        toggle.performClick()
        compose.waitUntil(5_000) { !runtime.tradingPreferences.preferences.value.keyboardTrading }
        noPresets()
    }

    @Test fun tradeSoundsSwitchStartsOffPreservesOriginalModeAndSilencesFillsWhileOff() {
        val played = mutableListOf<String>()
        val runtime = render(soundPlayer = object : TradeSoundPlayer { override suspend fun play(resourcePath: String) { played.add(resourcePath) } })
        val plugin = runtime.registry.plugins.first()
        val session = plugin.openSession(plugin.accounts.first().id)
        val spec = plugin.instruments.first()
        fun buy(id: String) = runBlocking { assertTrue(session.placeOrder(id, OrderRequest(spec.symbol, Side.BUY, OrderKind.MARKET, spec.minLotsHundredths, null)).accepted) }
        compose.onNodeWithTag("nav-3").performClick()
        compose.onNodeWithTag("settings-trade-sounds").performScrollTo().assertIsOff()
        compose.onNodeWithTag("fill-audio-settings").assertTextContains("原版音效", substring = true)
        buy("sounds-default-off")
        compose.waitForIdle()
        assertTrue(played.isEmpty())
        compose.onNodeWithTag("settings-trade-sounds").performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.tradeSounds }
        compose.onNodeWithTag("settings-trade-sounds").assertIsOn()
        buy("sounds-on")
        compose.waitUntil(5_000) { played.size == 1 }
        compose.onNodeWithTag("settings-trade-sounds").performClick()
        compose.waitUntil(5_000) { !runtime.tradingPreferences.preferences.value.tradeSounds }
        compose.onNodeWithTag("settings-trade-sounds").assertIsOff()
        capture("settings-trade-sounds")
        buy("sounds-off")
        compose.waitForIdle()
        assertEquals(1, played.size, "a fill is silent while the sounds are off")
        compose.onNodeWithTag("settings-trade-sounds").performClick()
        compose.waitUntil(5_000) { runtime.tradingPreferences.preferences.value.tradeSounds }
        compose.onNodeWithTag("settings-trade-sounds").assertIsOn()
        buy("sounds-back-on")
        compose.waitUntil(5_000) { played.size >= 2 }
        compose.waitForIdle()
        assertEquals(listOf(TradeSounds.entry, TradeSounds.entry), played, "the fill missed while off is not played once they are back on")
    }

    @Test fun damagedSavedLoginsCanStillBeClearedOnlyAfterConfirmation() {
        var clears = 0
        var forgotten = false
        val store = object : CredentialStore {
            override suspend fun read() = "invalid saved login"
            override suspend fun write(value: String) = Unit
            override suspend fun clear() { clears++ }
        }
        val runtime = TradingRuntime(MemorySnapshotStore(), credentialStore = store)
        runBlocking { runtime.savedLogins.restore() }
        compose.setContent { TradingTheme {
            Column { SavedLoginControls(runtime, grouped = true) { forgotten = true } }
        } }
        compose.onNodeWithTag("settings-restore-logins").assertIsEnabled()
        compose.onNodeWithTag("forget-saved-logins").assertDoesNotExist()
        compose.onNodeWithTag("settings-manage-logins").performClick()
        compose.onNodeWithTag("forget-saved-logins").assertIsEnabled().performClick()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, clears)
        compose.onNodeWithTag("forget-saved-logins").performClick()
        compose.onNodeWithText("确认清除").performClick()
        compose.waitUntil(5_000) { forgotten }
        assertEquals(1, clears)
    }
}
