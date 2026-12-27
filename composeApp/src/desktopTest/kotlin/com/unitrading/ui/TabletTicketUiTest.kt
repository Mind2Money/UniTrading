package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.AccountBrackets
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.RiskPresets
import com.unitrading.broker.BrokerEnvironment
import com.unitrading.broker.OrderPreview
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TabletTicketUiTest {
    private class Fixture {
        val broker = OfflineOrderBroker()
        val editor = TicketEditor(RiskPresets(MemorySnapshotStore()), broker, broker.accounts.single(), AccountBrackets())
        val draft = mutableStateOf(OrderDraft(quantity = "1"))
        var closed = false

        @Composable
        fun Show(platform: ChartPlatform, width: Int, height: Int, fontScale: Float) {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale),
                LocalChartPlatform provides platform, LocalTabletWorkspace provides true, LocalTouchTicket provides true) {
                TradingTheme {
                    Box(Modifier.requiredSize(width.dp, height.dp).testTag("ticket-viewport")) {
                        FullscreenOrderOverlay(broker.spec.symbol, { closed = true }, compact = true, integrated = true) { panel ->
                            DesktopTicket(editor, broker.spec, broker.market.value.quotes[broker.spec.symbol],
                                broker.capabilities, draft.value, { draft.value = it },
                                OrderPreview(null, errors = listOf("保证金不足")), false, { error("must not submit") },
                                panel, BrokerEnvironment.REMOTE_DEMO, QuantityCapacityState(2000), null, false,
                                { closed = true }, draft.value.request(broker.spec), null, "Offline", MarketSessionState.CLOSED)
                        }
                    }
                }
            }
        }
    }

    @Test fun portraitKeepsRoomAboveTicketAndClampsDragAtEdge() =
        runDesktopComposeUiTest(width = 640, height = 980) {
            val fixture = Fixture()
            setContent { fixture.Show(ChartPlatform.IOS, 640, 980, 1.35f) }
            val viewport = onNodeWithTag("ticket-viewport").fetchSemanticsNode().boundsInRoot
            val ticket = onNodeWithTag("fullscreen-order-ticket")
            val initial = ticket.fetchSemanticsNode().boundsInRoot
            assertTrue(abs(initial.center.x - viewport.center.x) <= 1f)
            assertTrue(initial.bottom <= viewport.bottom - 7f && initial.top >= viewport.top + viewport.height * .25f)
            assertTrue(initial.width in 257f..260f)
            onNodeWithTag("fullscreen-ticket-drag").performTouchInput {
                down(center); moveBy(Offset(220f, -35f)); up()
            }
            val moved = ticket.fetchSemanticsNode().boundsInRoot
            assertTrue(moved.left > initial.left && moved.right <= viewport.right - 7f)
            onNodeWithTag("fullscreen-ticket-close").performClick()
            runOnIdle { assertTrue(fixture.closed) }
        }

    @Test fun keyboardSizedLandscapeKeepsDraftAndBlockedReviewReachable() =
        runDesktopComposeUiTest(width = 1024, height = 768) {
            val fixture = Fixture()
            val availableHeight = mutableStateOf(768)
            setContent { fixture.Show(ChartPlatform.ANDROID, 1024, availableHeight.value, 1.2f) }
            val quantity = onNodeWithTag("order-quantity")
            quantity.performScrollTo().performClick().performTextReplacement("3")
            // The host normally resizes for the IME. Exercise both short-height paths without a system keyboard.
            for (height in listOf(328, 192, 768)) {
                runOnIdle { availableHeight.value = height }
                val viewport = onNodeWithTag("ticket-viewport").fetchSemanticsNode().boundsInRoot
                val ticket = onNodeWithTag("fullscreen-order-ticket").fetchSemanticsNode().boundsInRoot
                assertTrue(ticket.left > viewport.center.x && ticket.right <= viewport.right - 7f)
                assertTrue(ticket.top >= viewport.top + 7f && ticket.bottom <= viewport.bottom - 7f)
                // Resize must reveal the focused field without another tap or manual scroll.
                mainClock.advanceTimeBy(500)
                quantity.assertIsDisplayed()
                val status = onNodeWithTag("order-market-closed")
                val error = onNodeWithTag("order-error")
                val review = onNodeWithTag("review-order")
                if (height == 192) status.performScrollTo()
                status.assertIsDisplayed()
                if (height == 192) error.performScrollTo()
                error.assertIsDisplayed().assertTextEquals("保证金不足")
                if (height == 192) review.performScrollTo()
                review.assertIsDisplayed().assertIsNotEnabled()
                runOnIdle {
                    assertEquals("3", fixture.draft.value.quantity)
                    assertTrue(fixture.broker.placed.isEmpty())
                }
            }
        }
}
