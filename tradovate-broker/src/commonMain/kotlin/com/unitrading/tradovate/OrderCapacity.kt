package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

private val quantityRejections = setOf("MaxOrderQtyLimitReached", "MaxPosLimitReached", "MaxTotalPosLimitReached", "NotEnoughLiquidity",
    "LiquidationOnly", "LiquidationOnlyBeforeExpiration")
internal val blockedRejections = setOf("AccountClosed", "TradingLocked", "SessionClosed")

internal fun quantityRefusal(reason: String?) = reason in quantityRejections || reason in blockedRejections

// Tradovate omits the default Success enum in real dryrun responses. Only accept an
// omitted reason when a complete risk evaluation is present; {} is not an approval.
internal fun JsonObject.hasRiskEvaluation(): Boolean {
    val details = this["details"] as? JsonObject ?: return false
    val numbers = listOf("beforeInitialMarginReq", "beforeInitialFullMarginReq", "beforeOpenCollateralReq", "beforeNetPos",
        "initialMarginReq", "initialFullMarginReq", "openCollateralReq", "totalCash", "futuresOpenPnL", "optionsOpenPnL",
        "riskCredit", "netLiqValue", "futureCommAndFees", "totalCashRequired", "excess", "hypoLongPos", "hypoShortPos")
    return (details["isExitOrder"] as? JsonPrimitive)?.booleanOrNull != null && numbers.all { key ->
        val value = details[key] as? JsonPrimitive
        value != null && !value.isString && value.doubleOrNull?.isFinite() == true
    }
}

/** Find the last accepted integer quantity using only order/dryrun, never a live order endpoint.
 * Other failures cannot establish a quantity bound (e.g. NoQuote/Unauthorized/timeout).
 * Recheck both sides of the boundary to catch risk/margin changes during the search.
 */
internal suspend fun discoverOrderCapacity(lastKnown: Long? = null, trace: CapacityTrace? = null,
    start: CapacityHints.Start? = null, check: suspend (Long) -> JsonObject): OrderCapacity {
    var acceptedAny = false
    var lastRejection: String? = null
    val ceiling = Int.MAX_VALUE.toLong()
    suspend fun accepts(quantity: Long): Boolean {
        val response = check(quantity)
        response.str("errorText")?.takeIf { it.isNotBlank() }?.let { throw IllegalArgumentException("券商试算错误：${safeMessage(it)}") }
        return when (val reason = response.str("rejectReason")) {
            "Success" -> true.also { acceptedAny = true }
            null -> {
                require(response.hasRiskEvaluation()) { "响应缺少数量校验结果" }
                true.also { acceptedAny = true }
            }
            in quantityRejections -> false.also { lastRejection = reason }
            in blockedRejections -> throw CapacityBlocked(reason!!)
            else -> throw IllegalArgumentException("可下单数量未知（${reason ?: "响应缺少校验结果"}）")
        }
    }
    return try {
        // The limit last found is usually still right: two checks prove it where a search takes about a dozen, a second each.
        val known = (start?.known ?: lastKnown?.div(100))?.takeIf { it in 1 until ceiling }
        if (known != null) {
            val accepted = accepts(known)
            if (accepted && !accepts(known + 1)) {
                trace?.event(Measure.FAST_CONFIRMED)
                return OrderCapacity(known * 100)
            }
            // Only a same-session sample can project a position delta. A persisted hint may
            // belong to another side or product. Confirm both sides again at the new boundary.
            if (start != null) {
                val candidate = if (accepted) start.projected.takeIf { it > known } ?: (known + 1)
                    else start.projected.takeIf { it < known } ?: (known - 1)
                if (candidate in 1 until ceiling && accepts(candidate) && !accepts(candidate + 1)) {
                    trace?.event(Measure.FAST_CONFIRMED)
                    return OrderCapacity(candidate * 100)
                }
            }
        }
        trace?.event(Measure.FULL)
        if (!accepts(1)) return OrderCapacity(0, "券商试算拒绝 1 张（${lastRejection ?: "未知原因"}）")
        var low = 1L
        var high = 2L
        while (accepts(high)) {
            low = high
            if (high == ceiling) return OrderCapacity(ceiling * 100)
            high = (high * 2).coerceAtMost(ceiling)
        }
        while (high - low > 1) {
            val middle = low + (high - low) / 2
            if (accepts(middle)) low = middle else high = middle
        }
        if (!accepts(low) || accepts(high)) OrderCapacity(message = "账户可用额度已变化，请刷新数量上限")
        else OrderCapacity(low * 100)
    } catch (cancel: CancellationException) { throw cancel }
    catch (limit: DryrunHourlyLimitReached) { dryrunHourlyLimitResult.copy(localQuota = limit.quota) }
    catch (remote: TradovateRemoteException) {
        OrderCapacity(message = when (remote.status) {
            NOT_SENT -> remote.message ?: "数量校验未发送"
            429 -> "券商返回 HTTP 429，请暂停请求并通过券商官方渠道核对"
            423 -> "券商返回 HTTP 423，请核对账户状态"
            PENALTY_STATUS -> "数量试算受到券商时间惩罚，请稍后再试"
            else -> "可下单数量暂时无法确认，请刷新"
        })
    }
    catch (blocked: CapacityBlocked) {
        if (acceptedAny) OrderCapacity(message = "账户交易状态已变化，请刷新数量上限（${blocked.reason}）")
        else OrderCapacity(0, "券商试算拒绝当前账户或交易时段（${blocked.reason}）")
    }
    catch (error: Exception) {
        val detail = (error as? IllegalArgumentException)?.message?.let(::safeMessage)
        OrderCapacity(message = detail ?: "可下单数量暂时无法确认，请刷新")
    }
}

/** Distinct from a remote rejection. This immutable result never confirms a quantity. */
val dryrunHourlyLimitResult = OrderCapacity(message = "已达本地每小时数量校验上限（${DRYRUN_HOURLY_LIMIT}次）。如需平仓，可尝试使用右上角的平仓功能。")

internal class DryrunHourlyLimitReached(val quota: CapacityQuota) : IllegalStateException()

private class CapacityBlocked(val reason: String) : Exception()

internal fun capacityBody(accountId: Long, contractId: Long, request: OrderRequest, quantity: Long) = buildJsonObject {
    put("accountId", accountId)
    putJsonArray("orders") {
        add(buildJsonObject {
            put("contractId", contractId)
            put("action", if (request.side == Side.BUY) "Buy" else "Sell")
            put("orderQty", quantity)
            put("orderType", when (request.kind) { OrderKind.MARKET -> "Market"; OrderKind.LIMIT -> "Limit"; OrderKind.STOP -> "Stop" })
            if (request.kind != OrderKind.MARKET) put(if (request.kind == OrderKind.STOP) "stopPrice" else "price", jsonNumber(requireNotNull(request.entryPrice), 6))
        })
    }
}
