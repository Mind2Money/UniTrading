package com.unitrading.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.unitrading.broker.AccountSnapshot
import com.unitrading.broker.MarketSnapshot
import com.unitrading.broker.Position

internal enum class NoticeTone { INFO, ATTENTION }
internal data class TradingNotice(val id: Long, val message: String, val tone: NoticeTone = NoticeTone.INFO, val persistent: Boolean = false, val quota: CapacityCountdown? = null,
    val closePhase: CloseNoticePhase? = null, val stage: OrderStage? = null, val receipt: OrderReceipt? = null)

/** An in-app overlay: only the card consumes pointer input, so the rest of the workbench stays interactive. */
@Composable
internal fun FloatingNoticeCard(
    notice: TradingNotice,
    tag: String,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    title: String = "通知",
    action: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val phase = if (desktopReview) notice.closePhase else null
    val stage = if (desktopReview) notice.stage else null
    val heading = when (phase) {
        CloseNoticePhase.CLEAR -> reviewText("已核对，空仓且无挂单", "Verified flat with no working orders")
        CloseNoticePhase.ORDERS -> reviewText("已空仓，仍有挂单", "Flat with working orders")
        CloseNoticePhase.PAUSED -> reviewText("已空仓，交易状态待核对", "Flat, trading status pending")
        CloseNoticePhase.UNKNOWN -> reviewText("交易结果待核对", "Verify the trade result")
        null -> stage?.let { reviewText(it.zh, it.en) } ?: title
    }
    val attention = notice.tone == NoticeTone.ATTENTION
    val tint = when {
        phase == CloseNoticePhase.CLEAR -> TradingColors.Profit
        phase == CloseNoticePhase.ORDERS -> TradingColors.Caution
        stage == OrderStage.FILLED || stage == OrderStage.CANCELLED -> TradingColors.Profit
        stage == OrderStage.PARTIAL || stage == OrderStage.REMAINDER || stage == OrderStage.CHECK -> TradingColors.Caution
        attention -> scheme.error
        else -> TradingColors.Accent
    }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val dismiss by rememberUpdatedState(onDismiss)
    val accessibility = LocalAccessibilityManager.current
    val timeout = accessibility?.calculateRecommendedTimeoutMillis(8_000L, containsIcons = false, containsText = true, containsControls = true) ?: 8_000L
    LaunchedEffect(notice.id, notice.persistent, hovered, timeout) {
        if (!notice.persistent && !hovered && dismiss != null) { delay(timeout); dismiss?.invoke() }
    }
    Surface(modifier.fillMaxWidth().testTag("$tag-card").hoverable(interaction)
        .pointerInput(Unit) { detectTapGestures() }
        .semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.large, color = TradingColors.Surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, if (attention || phase != null || stage != null) tint.copy(alpha = .48f) else TradingColors.Border),
        contentColor = scheme.onSurface, shadowElevation = 6.dp) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)) {
            Icon(if (phase == CloseNoticePhase.CLEAR) AppIcons.Check else if (attention) AppIcons.ErrorOutline else AppIcons.Info, contentDescription = null, Modifier.padding(top = 12.dp).size(20.dp),
                tint = tint)
            Column(Modifier.weight(1f).padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(heading, style = MaterialTheme.typography.titleSmall, color = if (attention || phase != null || stage != null) tint else TradingColors.Ink)
                val body = notice.quota?.let {
                    if (it.seconds == 0L) it.text() else notice.message + "\n" + it.text()
                } ?: notice.message
                Text(body, Modifier.fillMaxWidth().testTag(tag), style = MaterialTheme.typography.bodyMedium, color = TradingColors.Ink)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                action?.invoke()
                if (onDismiss != null) ActionIcon(AppIcons.Close, "关闭$title", "dismiss-$tag", onClick = onDismiss)
            }
        }
    }
}

internal enum class CloseNoticePhase { UNKNOWN, ORDERS, PAUSED, CLEAR }

internal class PendingCloseNotice(
    val id: Long, val accountId: String, private val position: Position, origin: String, val original: String,
) {
    val prefix = "$origin · ${position.symbol} · "
    fun remainingOrders(state: AccountSnapshot) = state.orders.count {
        it.request.symbol == position.symbol || it.positionId == position.id ||
            it.id == position.stopLossOrderId || it.id == position.takeProfitOrderId
    }

    fun status(state: AccountSnapshot, market: MarketSnapshot, unresolved: Boolean, authorized: Boolean): CloseNoticePhase {
        if (!authorized || !market.connected || !state.holdingsComplete || state.accountId != accountId ||
            state.positions.any { it.id == position.id || it.symbol == position.symbol }) return CloseNoticePhase.UNKNOWN
        if (remainingOrders(state) > 0) return CloseNoticePhase.ORDERS
        return if (unresolved || !market.tradingReady) CloseNoticePhase.PAUSED else CloseNoticePhase.CLEAR
    }
}
