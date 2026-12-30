package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.serialization.Serializable

/** Names are stable storage keys. Only an explicit assignment can arm a new action. */
@Serializable
enum class TradingAction(val title: String, val help: String, val preset: Int? = null) {
    BUY("市价买入", "按下单面板的数量市价买入当前合约。"),
    SELL("市价卖出", "按下单面板的数量市价卖出当前合约。"),
    BID("买一挂买", "按当前最优买价提交限价买单。"),
    ASK("卖一挂卖", "按当前最优卖价提交限价卖单。"),
    REVERSE("反手", "用反向市价单将当前净持仓反转为同等数量，需确认。"),
    CLOSE("平掉当前持仓", "确认平仓后，核对并撤销仍在挂单中的关联止损和止盈。"),
    CANCEL_ALL("撤销全部挂单", "撤销当前子账户的所有挂单，包含保护单，需确认。"),
    FLATTEN("全部平仓并撤单", "平掉当前子账户的所有持仓并撤单，需确认。"),
    BREAK_EVEN("止损移至保本", "按开仓均价推保本。均价不在整跳时，多仓向上、空仓向下取整。保留止盈，不含费用和滑点。"),
    INCREASE("数量 +1", "将下单数量增加一个最小步长。"),
    DECREASE("数量 −1", "将下单数量减少一个最小步长。"),
    PRESET_1("预设数量 1", "填入预设下单数量。", 0),
    PRESET_2("预设数量 2", "填入预设下单数量。", 1),
    PRESET_3("预设数量 3", "填入预设下单数量。", 2),
    PRESET_4("预设数量 4", "填入预设下单数量。", 3),
    LATEST("回到最新 K 线", "滚动到最新一根 K 线，保留当前缩放比例。");

    val placesOrder get() = this in BUY..REVERSE
}

private val quantityPattern = Regex("""[0-9]{1,10}(?:[.][0-9]{1,2})?""")
internal fun validShortcutQuantity(value: String) = quantityPattern.matches(value) && value.any { it in '1'..'9' }

internal const val SINGLE_KEY_REQUIRED = "新快捷键不能包含 Shift、Alt、Win 或 Ctrl，请按单键。"

/** Store portable key names, never a platform's native key codes. An empty map deliberately unbinds everything. */
@Serializable
data class TradingShortcuts(
    val bindings: Map<TradingAction, String>,
    val quantities: List<String> = listOf("1", "2", "3", "4"),
    val replayHoldEnabled: Boolean = false,
    val replayHoldKey: String = "Space",
) {
    val valid: Boolean get() = (replayHoldKey == "Space" || availableTradingKey(replayHoldKey)) &&
        quantities.size == 4 && quantities.all(::validShortcutQuantity) &&
        bindings.values.toSet().size == bindings.size && bindings.values.all(::availableTradingKey)

    // In the stored format '+' only separates modifiers. The keypad plus key is named NumAdd.
    internal fun hasCombinationsMissingFrom(other: TradingShortcuts): Boolean =
        bindings.any { (action, key) -> '+' in key && other.bindings[action] != key } ||
            ('+' in replayHoldKey && replayHoldKey != other.replayHoldKey)

    fun ownerOf(chord: String): TradingAction? = bindings.entries.singleOrNull { it.value == chord }?.key

    // A malformed or subsequently mutated profile must never dispatch a "first match".
    internal fun actionFor(chord: String?): TradingAction? =
        if (chord == null || !valid) null else ownerOf(chord)

    companion object {
        fun from(keys: TradingKeys) = TradingShortcuts(mapOf(TradingAction.BUY to keys.buy, TradingAction.SELL to keys.sell))
    }
}

private val baseKeys = Regex("""(?:Ctrl\+)?(?:Alt\+)?(?:Shift\+)?(?:Meta\+)?([A-Z0-9]|F[1-9]|F1[0-2]|Num[0-9]|NumAdd|NumSub|↑|↓|=|-)""")
private val drawingAltKeys = setOf("T", "H", "J", "V", "C", "F", "R")
private val commandKeys = setOf("Z", "Y", "C", "V", "X", "A", "W", "Q")
private val systemMetaKeys = setOf("D", "E", "I", "L", "M", "R", "S", "U", "↑", "↓")

/** Same canonical chord for recording, storage and dispatch. Include shifted aliases of the drawing commands. */
internal fun reservedTradingKey(chord: String): String? {
    val key = baseKeys.matchEntire(chord)?.groupValues?.get(1) ?: return "不支持此按键"
    val command = "Ctrl+" in chord || "Meta+" in chord
    val alt = "Alt+" in chord
    return when {
        chord == "Shift+T" || chord == "Alt+R" -> "图表快捷键"
        !command && alt && key in drawingAltKeys -> "绘图快捷键"
        command && key in commandKeys || key == "F4" && (command || alt) ||
            "Meta+" in chord && key in systemMetaKeys -> "系统或编辑快捷键"
        else -> null
    }
}

internal fun availableTradingKey(chord: String): Boolean = reservedTradingKey(chord) == null

/** Never simulate a reversal with a close followed by a second order, or on a hedging account. */
internal fun reversalRequest(
    state: AccountSnapshot, position: Position, instrument: Instrument, hedging: Boolean, sizing: Boolean,
): OrderRequest? {
    if (hedging || sizing || position.symbol != instrument.executionSymbol ||
        state.positions.singleOrNull { it.symbol == position.symbol } != position ||
        position.stopLoss != null || position.takeProfit != null || position.stopLossOrderId != null ||
        position.takeProfitOrderId != null || state.orders.any { it.request.symbol == position.symbol } ||
        position.lotsHundredths !in 1..(instrument.maxLotsHundredths / 2)) return null
    val lots = position.lotsHundredths * 2
    if (lots < instrument.minLotsHundredths || instrument.lotStepHundredths <= 0 || lots % instrument.lotStepHundredths != 0L) return null
    return OrderRequest(position.symbol, if (position.side == Side.BUY) Side.SELL else Side.BUY,
        OrderKind.MARKET, lots, sourceSymbol = instrument.symbol.takeIf { instrument.isContinuous })
}
