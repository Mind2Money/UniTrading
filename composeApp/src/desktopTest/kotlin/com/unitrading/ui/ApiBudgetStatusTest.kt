package com.unitrading.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.toAwtImage
import kotlin.test.assertTrue
import com.unitrading.app.UiLanguage
import com.unitrading.tradovate.ApiUsage
import com.unitrading.rithmic.RithmicApiUsage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class ApiBudgetStatusTest {
    @Test fun desktopSeparatesRequestVolumeFromDryRunQuota() = runDesktopComposeUiTest(width = 1180, height = 140) {
        val usage = MutableStateFlow(ApiUsage(rest = 1400, ws = 400, dryrun = 320))
        setContent { AccountStrip(com.unitrading.broker.AccountSnapshot("demo", 0L), apiUsage = usage) }
        onNodeWithTag("api-percent").assertTextEquals("45%").assertIsDisplayed()
        onNodeWithTag("api-dryrun-percent").assertTextEquals("80%").assertIsDisplayed()
        runOnIdle { usage.value = usage.value.copy(dryrun = 0) }
        onNodeWithTag("api-dryrun-percent").assertTextEquals("0%")
        onNodeWithTag("api-percent").assertTextEquals("45%")
    }

    @Test fun onlyIntegerPercentAcrossLanguages() = runDesktopComposeUiTest(width = 600, height = 300) {
        val language = mutableStateOf(UiLanguage.CHINESE)
        val usage = MutableStateFlow(ApiUsage(4000))
        setContent { CompositionLocalProvider(LocalLanguage provides language.value) { ApiPercent(usage) } }
        for ((total, pct) in listOf(4000 to 100, 4001 to 100, 4250 to 106, 4800 to 120, 509 to 12)) {
            runOnIdle { usage.value = ApiUsage(total, showNotice = true, dryrun = 125) }
            onNodeWithTag("api-percent").assertTextEquals("$pct%").assertHasNoClickAction()
            onNodeWithTag("api-budget-notice").assertDoesNotExist()
            runOnIdle { language.value = UiLanguage.ENGLISH }
        }
    }

    @Test fun accountStripTracksFallingTotalsWithoutReopening() = runDesktopComposeUiTest(width = 640, height = 140) {
        val usage = MutableStateFlow(ApiUsage())
        setContent { AccountStrip(com.unitrading.broker.AccountSnapshot("test", 0L), compact = true, apiUsage = usage) }
        for ((n, label) in listOf(80 to "2%", 200 to "5%", 120 to "3%", 119 to "2%", 80 to "2%", 39 to "0%", 0 to "0%")) {
            runOnIdle { usage.value = ApiUsage(rest = n / 2, ws = n - n / 2) }
            onNodeWithTag("api-percent").performScrollTo().assertTextEquals(label)
        }
    }

    @Test fun rithmicUsesTheSameStripWithHourlyCountsAndNoTradovateQuota() = runDesktopComposeUiTest(width = 400, height = 140) {
        val usage = MutableStateFlow(RithmicApiUsage())
        val compact = mutableStateOf(false)
        setContent {
            AccountStrip(com.unitrading.broker.AccountSnapshot("test", 0L), compact = compact.value, rithmicUsage = usage)
        }
        for (n in listOf(7, 4100, 0)) {
            runOnIdle { compact.value = !compact.value; usage.value = RithmicApiUsage(total = n) }
            onNodeWithTag("api-hourly").performScrollTo().assertTextEquals("$n/h").assertHasNoClickAction()
            onNodeWithTag("api-percent").assertDoesNotExist()
        }
    }

    @Test fun narrowStripDoesNotExposeLimits() = runDesktopComposeUiTest(width = 320, height = 140) {
        val usage = MutableStateFlow(ApiUsage(3999, 1, dryrun = 400, cooldownMs = 2000))
        setContent {
            AccountStrip(com.unitrading.broker.AccountSnapshot("test", 123L),
                compact = true, apiUsage = usage)
        }
        onNodeWithTag("api-percent").performScrollTo().assertIsDisplayed().assertTextEquals("100%")
        onNodeWithTag("api-dryrun-count").assertDoesNotExist()
        onNodeWithTag("api-budget-details").assertDoesNotExist()
        onNodeWithTag("api-budget-notice").assertDoesNotExist()
    }

    @Test fun countRendersFourWarningColorsAndRecovers() = runDesktopComposeUiTest(width = 460, height = 100) {
        val usage = MutableStateFlow(ApiUsage())
        setContent { ApiPercent(usage) }
        for ((n, colors) in listOf(
            3499 to listOf(0x63DAB3, 0x067852),
            3500 to listOf(0xFFDA55, 0x806400),
            4000 to listOf(0xFFA44D, 0xAF4E00),
            4500 to listOf(0xFF7373, 0xC52029),
            5001 to listOf(0xFF7373, 0xC52029),
            0 to listOf(0x63DAB3, 0x067852)
        )) {
            runOnIdle { usage.value = ApiUsage(n) }
            val image = onNodeWithTag("api-percent").captureToImage().toAwtImage()
            assertTrue((0 until image.width).any { x ->
                (0 until image.height).any { y -> (image.getRGB(x,y) and 0xFFFFFF) in colors }
            }, "counter palette at $n")
        }
    }

    @Test fun unknownTradeRemainsVisibleWithoutQuotaWarnings() = runDesktopComposeUiTest {
        val data = MutableStateFlow(ApiUsage(5001, dryrun = 400, pausedRoutes = 1, cooldownMs = 12345))
        val unknown = MutableStateFlow(false)
        setContent { CompositionLocalProvider(LocalLanguage provides UiLanguage.CHINESE) {
            Column { ApiPercent(data); UnknownTradeNotice(unknown) }
        } }
        val notice = onNodeWithTag("trade-outcome-unknown")
        notice.assertDoesNotExist()
        runOnIdle { unknown.value = true }
        notice.assertTextEquals("交易结果未知，请立即通过券商官方平台核对，勿重复下单。")
        onNodeWithTag("api-budget-notice").assertDoesNotExist()
        runOnIdle { unknown.value = false }
        notice.assertDoesNotExist()
    }

    @Test fun replacementSafetyMessagesHaveEnglishTranslations() {
        val intact = englishLabel("当前券商限制保护订单提交，原保护订单未撤销，请稍后重试。")
        assertTrue("was not canceled" in intact)
        val missing = englishLabel("原止损已撤销，新 OCO 未发送，新保护未建立，仓位当前没有止损，请立即处理。")
        assertTrue("New protection was not established" in missing)
        assertTrue((intact + missing).none { it in '一'..'鿿' })
    }

    @Test fun quotaNeverExposesRoutesOrSecrets() = runDesktopComposeUiTest(width = 490, height = 500) {
        val status = MutableStateFlow(ApiUsage(248, pausedRoutes = 1, routeWaitMs = mapOf("md/getChart" to 32000L),
            routeCauses = mapOf("md/getChart" to com.unitrading.tradovate.ApiLimitCause("p-ticket + p-time", 1_800_000_000_000, "private"))))
        setContent { ApiPercent(status) }
        onNodeWithTag("api-percent").assertTextEquals("6%").assertHasNoClickAction()
        for (text in listOf("md/getChart", "32", "private", "p-ticket", "p-time", "UTC", "4000"))
            onNodeWithText(text, substring = true).assertDoesNotExist()
    }

    @Test fun watchRowShowsFullReasonAndClosedMonthWithoutQuote() = runDesktopComposeUiTest(width = 218, height = 400) {
        val text = "月份待确认 · md/getChart 接口冷却中 · 恢复后自动重新匹配"
        val spec = mutableStateOf(com.unitrading.broker.Instrument("@MNQ", "Mock", "连续合约", 2,
            tickValueMicrosPerLot = 1, isContinuous = true, tradeSymbolStatus = text))
        setContent {
            CompositionLocalProvider(LocalLanguage provides UiLanguage.CHINESE) {
                MarketQuoteRow(spec.value, null, MarketActivity(), false, sessionState = MarketSessionState.CLOSED,
                    onClick = {}, showMonthDetails = true)
            }
        }
        onNodeWithTag("market-month-@MNQ", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(text)
        runOnIdle { spec.value = spec.value.copy(tradeSymbol = "MNQH7", quoteSymbol = "MNQH7", tradeSymbolStatus = "手动绑定") }
        onNodeWithTag("market-month-@MNQ", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithText("关盘", substring = true).assertDoesNotExist()
        onNodeWithText("已休市").assertDoesNotExist()
        onNodeWithText("连续 · MNQH7 · 手动绑定").assertExists()
        onNodeWithTag("market-session-@MNQ", useUnmergedTree = true).assertContentDescriptionEquals("市场状态：已休市")
        val retained = "日线核对未完成，保留当前月份"
        runOnIdle { spec.value = spec.value.copy(tradeSymbolStatus = retained) }
        onNodeWithTag("market-month-@MNQ", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithText("连续 · MNQH7").assertExists()
        kotlin.test.assertEquals(retained, spec.value.tradeSymbolStatus)
        runOnIdle { spec.value = spec.value.copy(tradeSymbolStatus = "$retained：行情权限不足，请核对订阅权限") }
        onNodeWithTag("market-month-@MNQ", useUnmergedTree = true).assertTextEquals("行情权限不足，请核对订阅权限")
        runOnIdle { spec.value = spec.value.copy(tradeSymbolStatus = "实时行情权限不足") }
        onNodeWithTag("market-month-@MNQ", useUnmergedTree = true).assertTextEquals("实时行情权限不足")
    }
}
