package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopFloatingTicketTest {
    private val broker = OfflineOrderBroker()
    private val runtime = TradingRuntime(MemorySnapshotStore(),listOf(broker)).apply { paused.value = true }
    private fun ComposeUiTest.shot(name: String) {
        val file = File("../artifacts/desktop35/$name.png")
        file.parentFile.mkdirs()
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(),"png",file)
    }

    @Test fun desktopIdentityAndSubmitStayReadableWhileResizing() = runDesktopComposeUiTest(width = 550, height = 900) {
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true)
        val editor = TicketEditor(runtime, broker, broker.accounts.single(), AccountBrackets())
        val draft = OrderDraft(quantity = "2")
        var width by mutableStateOf(360)
        var height by mutableStateOf(780)
        var profile by mutableStateOf(DesktopDensity.STANDARD)
        var skip by mutableStateOf(false)
        var copy by mutableStateOf<String?>("跟单主账户 · 2 个跟随")
        var submits = 0
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalDesktopUi provides DesktopAppearance(profile), LocalTicketCopyLabel provides copy,
                LocalTicketEditor provides editor) {
                TradingTheme {
                    DesktopTicket(editor, spec, Quote(550000, 550025, 0), broker.capabilities,
                        draft, {}, OrderPreview(550025), false, { submits++ }, Modifier.requiredSize(width.dp, height.dp),
                        BrokerEnvironment.REMOTE_DEMO, QuantityCapacityState(2000), null, skip, {}, draft.request(spec),
                        "50K 练习", "TDV", null)
                }
            }
        }
        val action = onNodeWithTag("review-order")
        for (density in DesktopDensity.entries) for (w in listOf(260, 520)) {
            runOnIdle { width = w; profile = density }
            onNodeWithTag("order-platform").assertTextContains("50K 练习")
            val contract = onNodeWithTag("order-execution-contract").assertIsDisplayed().assertTextContains("MNQH7")
            val layouts = mutableListOf<TextLayoutResult>()
            contract.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(density.numberSp.sp, layouts.single().layoutInput.style.fontSize)
            onNodeWithTag("order-copy-status").assertTextContains("跟单主账户 · 2 个跟随")
            action.assertTextContains("检查买入 2 张 · MNQH7")
        }
        runOnIdle { width = 260; height = 320; skip = true; copy = null }
        onNodeWithTag("order-copy-status").assertDoesNotExist()
        action.assertTextContains("立即买入 2 张 · MNQH7")
        val before = action.fetchSemanticsNode().boundsInRoot
        onNodeWithTag("order-summary").performScrollTo().assertIsDisplayed()
        assertEquals(before, action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        action.performClick()
        runOnIdle { assertEquals(1, submits); assertTrue(broker.placed.isEmpty()) }
    }

    @Test fun managedBracketsAlsoIdentifyTheExecutionContractAndCopyRole() = runDesktopComposeUiTest(width = 340, height = 700) {
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true)
        val brackets = AccountBrackets(loss = 100_000_000L)
        val editor = TicketEditor(runtime, broker, broker.accounts.single(), brackets)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalTicketEditor provides editor, LocalTicketCopyLabel provides "跟单主账户 · 1 个跟随") {
                TradingTheme {
                    OrderTicket(spec, Quote(550000, 550025, 0), broker.capabilities, OrderDraft(quantity = "1"), {},
                        null, false, { error("preview only") }, Modifier.fillMaxSize(), accountName = "50K 练习",
                        brackets = brackets, environment = BrokerEnvironment.REMOTE_DEMO)
                }
            }
        }
        onNodeWithTag("order-execution-contract").assertIsDisplayed().assertTextContains("MNQH7")
        onNodeWithTag("order-account-name").assertIsDisplayed().assertTextContains("50K 练习")
        onNodeWithTag("order-copy-status").assertIsDisplayed().assertTextContains("跟单主账户 · 1 个跟随")
        onNodeWithTag("review-order").assertIsNotEnabled()
    }

    @Test fun referencePanel() = runDesktopComposeUiTest(width = 524,height = 889) {
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true,
            tickValueMicrosPerLot = 500000L, maxLotsHundredths = 2000L)
        val quote = Quote(2819800,2819875,broker.time)
        val session = broker.openSession("100")
        val editor = TicketEditor(runtime,broker,session.account,AccountBrackets()).apply {
            terms = TicketTerms("100","20",TicketUnit.TICKS,"40",TicketUnit.CASH,"200")
        }
        val draft = OrderDraft(quantity = "1")
        val input = draft.request(spec)!!
        val order = editor.terms.price(input,spec,"USD",quote,AccountRiskRule(),session.state.value,false,2000)
        assertEquals(500L,order.lotsHundredths)
        assertEquals(2818875L,order.stopLoss)
        assertEquals(2821875L,order.takeProfit)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                LocalTicketEditor provides editor) {
                TradingTheme(ThemeSettings(preset=ThemePreset.LIGHT)) {
                    Box(Modifier.fillMaxSize().background(Color(0xfff8f9fa)),contentAlignment = Alignment.Center) {
                        Surface(Modifier.requiredSize(520.dp,876.dp),shape = RoundedCornerShape(21.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp,Color(0xffdce1e5))) {
                            OrderTicket(spec,quote,broker.capabilities,draft,{},OrderPreview(2819875),false,
                                { error("preview only") },Modifier.fillMaxSize(),bracketOrder = order,floating = true)
                        }
                    }
                }
            }
        }
        onNodeWithTag("risk-presets-edit").performClick()
        onNodeWithTag("risk-presets-save").assertIsDisplayed()
        onNodeWithTag("review-order").assertIsDisplayed()
        shot("reference")
        onNodeWithTag("risk-level-0").performTextReplacement("125")
        onNodeWithTag("risk-presets-save").performClick()
        waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("risk-presets-save").fetchSemanticsNodes().isEmpty() }
        assertEquals("100",editor.terms.risk)
        assertEquals("125",runtime.ticketPresets.state.value[editor.id]?.first())
    }

    @Test fun railAndLegendOpenWithoutResizingChartAndLinesStayEditable() =
        runDesktopComposeUiTest(width = 1500,height = 980) {
            kotlinx.coroutines.runBlocking { runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING) }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f),LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingScreen(runtime)
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            val chart = onNodeWithTag("trading-chart")
            val before = chart.fetchSemanticsNode().boundsInRoot
            onNodeWithTag("fullscreen-order-ticket").assertDoesNotExist()
            onNodeWithTag("rail-order").performScrollTo().performClick()
            onNodeWithTag("ticket-mode-size").assertIsSelected()
            onNodeWithTag("order-sl-enabled").assertIsOff()
            onNodeWithTag("order-tp-enabled").assertIsOff()
            assertEquals(before,chart.fetchSemanticsNode().boundsInRoot)
            onNodeWithTag("fullscreen-ticket-close").performClick()
            onNodeWithTag("legend-buy").performClick()
            assertEquals(before,chart.fetchSemanticsNode().boundsInRoot)
            val panel = onNodeWithTag("fullscreen-order-ticket")
            val start = panel.fetchSemanticsNode().boundsInRoot
            onNodeWithTag("fullscreen-ticket-drag").performMouseInput {
                moveTo(center); press(); moveBy(Offset(12f,0f)); moveBy(Offset(338f,8f)); release()
            }
            assertTrue(panel.fetchSemanticsNode().boundsInRoot.left > start.left + 100f)
            onNodeWithTag("order-kind-LIMIT").performClick()
            for ((tag,price) in listOf("order-entry" to "5496.00","order-sl" to "5488.00","order-tp" to "5510.00")) {
                if (tag != "order-entry") onNodeWithTag("$tag-enabled").performScrollTo().performClick()
                onNodeWithTag(tag).performScrollTo().performTextReplacement(price)
            }
            fun drag(tag: String, price: String, dy: Float) {
                val axis = chart.chartAxis(1f)
                val p = broker.spec.parsePrice(price)!!
                chart.performMouseInput {
                    moveTo(Offset(width * .22f,axis.y(p))); press()
                    moveBy(Offset(0f,dy/3)); moveBy(Offset(0f,dy*2/3)); release()
                }
                assertNotEquals(price,onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text,tag)
                assertTrue(broker.placed.isEmpty())
                panel.assertIsDisplayed()
            }
            drag("order-entry","5496.00",-16f)
            drag("order-sl","5488.00",15f)
            drag("order-tp","5510.00",-18f)
            assertEquals(before,chart.fetchSemanticsNode().boundsInRoot)
            shot("workspace")
            onNodeWithTag("rail-order").performClick()
            panel.assertDoesNotExist()
            assertEquals(before,chart.fetchSemanticsNode().boundsInRoot)
        }
}
