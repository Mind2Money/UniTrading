package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.serialization.json.*

/** Values directly reported for the selected account; missing fields stay unknown. */
internal data class HyperpropAccountDetails(
    val plan: String? = null,
    val rule: String? = null,
    val maxContracts: String? = null,
    val microRatio: String? = null,
    val sessionStart: String? = null,
    val sessionEnd: String? = null,
    val sessionTimezone: String? = null,
    val scalingReported: Boolean = false,
    val maxLossMicros: Long? = null,
    val drawdown: DrawdownRule? = null,
) {
    val capacityRevision: String get() = listOf(maxContracts, microRatio, scalingReported.toString()).joinToString("|")
    val capacityMessage: String get() = buildString {
        val limit = maxContracts?.let { parseFixed(it, 3) }
        val ratio = microRatio?.toLongOrNull()?.takeIf { it in 1..1000 }
        if (limit == null) append("券商未提供合约上限")
        else if (limit == 0L) append("券商基础规则未设置固定合约上限")
        else {
            append("基础规则上限：").append(maxContracts).append(" Mini 等值")
            if (ratio != null) {
                val micros = runCatching { checkedMultiply(limit, ratio) / 1000 }.getOrNull()
                if (micros != null) append("（最多 ").append(limit / 1000).append(" Mini 或 ").append(micros).append(" Micro）")
            }
        }
        if (scalingReported) append("；账户含阶梯规则")
        append("；品种限制、阶梯和可追加数量以 Hyperprop 为准")
    }
}

private fun JsonObject.value(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.moneyValue(key: String): Long? = value(key)?.let { parseFixed(it, 6) }

internal fun hyperpropAccountDetails(response: JsonObject, accountId: String): HyperpropAccountDetails {
    require((response["success"] as? JsonPrimitive)?.booleanOrNull == true) { "账户读取失败" }
    val accounts = response["data"] as? JsonArray ?: error("账户列表不可用")
    val row = accounts.mapNotNull { it as? JsonObject }.singleOrNull { it.value("id") == accountId }
        ?: error("账户不存在或不唯一")
    val plan = row["plan"] as? JsonObject
    val rule = row["rule"] as? JsonObject
    // The organization API documents riskLimits.maxLossFloor; never derive it from a generic HWM.
    val limits = (row["riskLimits"] as? JsonObject) ?: (row["risk_limits"] as? JsonObject)
    val floor = limits?.moneyValue("maxLossFloor") ?: limits?.moneyValue("max_loss_floor")
    val type = limits?.value("maxLossFloorType") ?: rule?.value("drawdown_type")
    val mode = when (type?.lowercase()) {
        "eod", "end_of_day" -> DrawdownMode.END_OF_DAY
        "trailing", "real_time" -> DrawdownMode.REAL_TIME
        "static", "locked", "fixed" -> DrawdownMode.FIXED
        null -> null
        else -> DrawdownMode.OTHER
    }
    val loss = rule?.moneyValue("max_loss")?.takeIf { it > 0 }
    val drawdown = if (floor != null || mode != null || loss != null) DrawdownRule(
        levelMicros = floor, mode = mode, reported = true,
        held = (limits?.get("trailingLocked") as? JsonPrimitive)?.booleanOrNull == true,
        criteria = type, lossLimitMicros = loss,
    ) else null
    fun ruleValue(snake: String, camel: String) = rule?.value(snake) ?: rule?.value(camel)
    val clock = Regex("([01]\\d|2[0-3]):[0-5]\\d")
    val start = ruleValue("session_window_start", "sessionWindowStart")?.takeIf(clock::matches)
    val end = ruleValue("session_window_end", "sessionWindowEnd")?.takeIf(clock::matches)
    return HyperpropAccountDetails(
        plan = plan?.value("display_name") ?: plan?.value("name"), rule = rule?.value("name"),
        maxContracts = ruleValue("max_contracts", "maxContracts")?.takeIf { it.toDoubleOrNull()?.let { n -> n >= 0 } == true },
        microRatio = ruleValue("micro_conversion_ratio", "microConversionRatio")?.takeIf { it.toLongOrNull()?.let { n -> n in 1..1000 } == true },
        sessionStart = start, sessionEnd = end,
        sessionTimezone = ruleValue("session_window_timezone", "sessionWindowTimezone"),
        scalingReported = (rule?.get("scaling_plan") is JsonObject) || (rule?.get("scalingPlan") is JsonObject),
        maxLossMicros = loss, drawdown = drawdown,
    )
}

/** Display-only distance; estimated account equity remains explicitly marked as such. */
internal fun hyperpropApplyDrawdown(snapshot: AccountSnapshot, details: HyperpropAccountDetails): AccountSnapshot {
    // Hyperprop judges the floor after estimated closing fees, which the personal API may not provide.
    // Do not present a precise remaining buffer or danger percentage for an open position.
    val value = if (snapshot.positions.isEmpty() && snapshot.equityKnown && !snapshot.equityEstimated)
        DrawdownAccountValue(snapshot.equityMicros, DrawdownValueSource.BROKER) else null
    return snapshot.copy(drawdown = accountDrawdown(details.drawdown, value))
}
