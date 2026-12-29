package com.unitrading.app

/** Only confirmed quantity refusals invalidate a saved trial. The two paired contracts
 * may share a single trial. Prefer the rejected delivery's own entry when both exist. */
internal enum class CopyDenial(val manage: Boolean) {
    ACCOUNT(true), PRODUCT(true), TICKET(true), PRICE(false), SESSION(false), CONNECTION(true), UNKNOWN(true);

    fun affected(saved: List<StoredCopyLimit>, symbol: String?): List<StoredCopyLimit> = when (this) {
        ACCOUNT -> saved
        PRODUCT, TICKET -> {
            val delivery = symbol?.let { copyDelivery(it) }
            if (delivery == null) emptyList()
            else saved.filter { it.contract == delivery }.ifEmpty {
                saved.filter { it.contract == copyTrialPeer(delivery) }
            }
        }
        else -> emptyList()
    }
}

// TradeResult exposes a message. Keep the exact broker reason when present, with
// narrow fallback phrases for localized errors. "limit" alone can refer to a price,
// HTTP rate limiting or a quantity and must never invalidate all account entries.
private val reasonCodes = mapOf(
    "MaxTotalPosLimitReached" to CopyDenial.ACCOUNT,
    "NotEnoughLiquidity" to CopyDenial.ACCOUNT,
    "MaxPosLimitReached" to CopyDenial.PRODUCT,
    "MaxOrderQtyLimitReached" to CopyDenial.TICKET,
    "InvalidPrice" to CopyDenial.PRICE,
    "SessionClosed" to CopyDenial.SESSION,
    "MarketClosed" to CopyDenial.SESSION,
)
private val reasonToken = Regex("[A-Za-z0-9_]+")
private val ticketRefusal = Regex("单笔.{0,8}(上限|超限)|(?:max(?:imum)? order|order quantity) (?:size|qty|limit)")
private val productRefusal = Regex("(品种|合约).{0,8}(持仓上限|持仓超限)|product position limit")
private val accountRefusal = Regex("总持仓(超限|上限)|无可用额度|(保证金|购买力|额度)不足|insufficient (?:margin|buying power)|total position limit")

internal fun copyDenial(reason: String): CopyDenial {
    val text = reason.lowercase()
    // An unknown outcome can embed a nested error. Do not infer any broker limit.
    if ("结果不明" in text || "结果未知" in text || "未返回订单" in text) return CopyDenial.UNKNOWN
    for (token in reasonToken.findAll(reason)) reasonCodes[token.value]?.let { return it }
    return when {
        "http 429" in text || "断线" in text || "连接中断" in text || "timeout" in text ||
            "disconnected" in text || "网络异常" in text -> CopyDenial.CONNECTION
        "market closed" in text || "session closed" in text || "已休市" in text || "市场已关闭" in text ->
            CopyDenial.SESSION
        "limit price" in text || "invalid price" in text || "price increment" in text ||
            "限价错误" in text || "价格无效" in text -> CopyDenial.PRICE
        ticketRefusal.containsMatchIn(text) -> CopyDenial.TICKET
        productRefusal.containsMatchIn(text) -> CopyDenial.PRODUCT
        accountRefusal.containsMatchIn(text) -> CopyDenial.ACCOUNT
        else -> CopyDenial.UNKNOWN
    }
}
