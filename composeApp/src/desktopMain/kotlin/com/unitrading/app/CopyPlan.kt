package com.unitrading.app

import com.unitrading.broker.*
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.sign

internal val COPY_DELAY_RANGE = 100..10_000
internal val COPY_DRIFT_RANGE = 0..100

internal fun CopyGroup.validate(others: List<CopyGroup>) {
    require(maxDelayMs in COPY_DELAY_RANGE && maxDriftTicks in COPY_DRIFT_RANGE) { "请核对复制延迟和报价偏离限制" }
    require(!needsReview) { "旧规则已停用，请编辑并保存复制组" }
    validateStored(others)
}

// Storage may contain a mix of current groups and retired rules. Never run a stored group
// without the stricter validate() check, even if its two dated contracts look equivalent.
internal fun CopyGroup.validateStored(others: List<CopyGroup>) {
    require(name.isNotBlank() && name.length <= 48 && id.isNotBlank()) { "请输入 1 至 48 个字符的组名" }
    require(followers.isNotEmpty()) { "请设置至少一个跟随账户" }
    require(symbol == COPY_AUTO || contractCode.matches(symbol.uppercase())) { "主账户合约记录无效" }
    val members = followers.map { it.account } + master
    require(members.distinct().size == members.size) { "主从账户不能重复" }
    require(others.none { it.id != id && (it.master in members || it.followers.any { f -> f.account in members }) }) {
        "该账户已绑定其他组，不能重复或循环复制交易"
    }
    for (f in followers) {
        require(if (symbol == COPY_AUTO) f.symbol in setOf(COPY_AUTO, "*micro", "*standard")
            else contractCode.matches(f.symbol.uppercase())) { "主从账户合约模式不一致" }
        require(f.maxContracts in 1..10000) { "请填写 1 至 10000 张的上限" }
        require(f.value.isFinite() && f.value > 0 && f.value <= 1e6 &&
            (f.size != CopySize.FIXED || f.value % 1 == 0.0 && f.value <= f.maxContracts)) { "手数或倍数无效" }
    }
}

internal val Side.direction get() = if (this == Side.BUY) 1L else -1L
internal val Position.net get() = side.direction * lotsHundredths

private val contractCode = Regex("([A-Z0-9]+)([FGHJKMNQUVXZ])([0-9]{1,2}|[0-9]{4})")
/** Expand the broker's year suffix for cache keys and cross-login comparisons.
 * A 1-digit year never authorizes another decade. */
internal fun copyDelivery(symbol: String, year: Int = java.time.Year.now(java.time.ZoneOffset.UTC).value): String? {
    val (_, root, month, suffix) = contractCode.matchEntire(symbol.uppercase())?.groupValues ?: return null
    val full = when (suffix.length) {
        1 -> (year - 1..year + 8).first { it.toString().endsWith(suffix) }
        2 -> (year - 50..year + 49).first { it.toString().endsWith(suffix) }
        else -> suffix.toInt()
    }
    return root + month + full
}

internal fun CopyTrialSetup.allows(symbol: String): Boolean {
    val candidate = copyDelivery(symbol) ?: return false
    return candidate in deliveries
}

internal fun Instrument.copyEligible() = !isContinuous && futures != null && currency == "USD" &&
    tickSize > 0 && tickValueMicrosPerLot > 0 && priceDecimals in 0..12 &&
    contractCode.matches(symbol.uppercase())

/** Only an unambiguous trading binding may be selected. quoteSymbol is indicative, never executable. */
internal fun List<Instrument>.copyTrialChoices(): List<Instrument> {
    val unique = groupBy { it.symbol }.mapValues { it.value.singleOrNull() }
    return unique.values.filterNotNull().filter { spec ->
        spec.copyEligible() || spec.isContinuous && unique[spec.executionSymbol]?.copyEligible() == true
    }
}

internal fun CopyTrialSetup.bindingCurrent(catalog: List<Instrument>, orderSymbol: String? = null): Boolean {
    val delivery = orderSymbol?.let { copyDelivery(it) }
    return selections.all { choice ->
        choice.continuousSymbol == null ||
            (delivery != null && delivery != choice.contract && delivery != copyTrialPeer(choice.contract)) ||
            choice.bindingCurrent(catalog)
    }
}

private fun CopyTrialContract.bindingCurrent(catalog: List<Instrument>): Boolean {
    val alias = continuousSymbol ?: return true
    val row = catalog.singleOrNull { it.symbol == alias } ?: return false
    return row.isContinuous && row.executionSymbol == symbol &&
        catalog.singleOrNull { it.symbol == symbol }?.copyEligible() == true && copyDelivery(symbol) == contract
}

internal const val COPY_BINDING_CHANGED = "连续合约绑定已变化或未确认，请重新选择复制合约"

/** Match the contract actually traded. Never send a continuous symbol or the destination's front month. */
internal class CopyMatch(private val source: Instrument, selector: String) {
    private val parsed = requireNotNull(contractCode.matchEntire(source.symbol.uppercase())?.groupValues
        ?.takeIf { source.copyEligible() }) { "无法识别主账户到期合约 ${source.symbol}" }
    init {
        require(selector == COPY_AUTO) { "仅支持自动匹配同品种同月合约" }
    }
    val query = parsed[1] + parsed[2]

    fun resolve(catalog: List<Instrument>): Instrument? {
        val matches = catalog.filter { spec ->
            if (!spec.copyEligible()) return@filter false
            val (_, name, month, year) = contractCode.matchEntire(spec.symbol.uppercase())!!.groupValues
            name == parsed[1] && month == parsed[2] && compatibleExpiry(source, spec, parsed[3], year)
        }
        check(matches.size <= 1) { "${source.symbol} 对应多个同月合约，无法自动选择" }
        return matches.singleOrNull()
    }
}

private fun compatibleExpiry(source: Instrument, dest: Instrument, y: String, z: String): Boolean {
    val digits = minOf(y.length, z.length)
    if (y.takeLast(digits) != z.takeLast(digits)) return false
    val a = source.futures?.expirationDate
    val b = dest.futures?.expirationDate
    if (a != null && b != null) return abs(a.toEpochDays() - b.toEpochDays()) <= 7
    // A suffix alone must not equate H7 and H37. If a broker omits the expiry, only accept
    // mixed-width years within a single, near-term decade. The displayed code may roll in December.
    if (y.length == z.length) return true
    val explicit = if (y.length > z.length) y else z
    val now = java.time.Year.now(java.time.ZoneOffset.UTC).value
    return (now - 1..now + 8).any { it.toString().endsWith(explicit) &&
        (a == null || abs(it - a.year) <= 1) && (b == null || abs(it - b.year) <= 1) }
}

/** Convert prices exactly. Never round a trigger onto a neighbouring tick. */
internal class CopyPlan(val source: Instrument, val dest: Instrument, val rule: CopyFollower) {
    private val srcTick = BigDecimal.valueOf(source.tickSize, source.priceDecimals)
    private val dstTick = BigDecimal.valueOf(dest.tickSize, dest.priceDecimals)
    init {
        require(source.copyEligible() && dest.copyEligible() && dest.symbol == rule.symbol) { "仅支持已加载的美元期货到期合约" }
        val (_, a, m, y) = contractCode.matchEntire(source.symbol.uppercase())!!.groupValues
        val (_, b, n, z) = contractCode.matchEntire(dest.symbol.uppercase())!!.groupValues
        val from = requireNotNull(source.futures)
        val to = requireNotNull(dest.futures)
        require(m == n && compatibleExpiry(source, dest, y, z)) {
            "主从合约月份或到期日期不符"
        }
        require(a == b) { "主从合约品种不符" }
        require(!rule.paused) { "跟随账户已暂停" }
        require(rule.protection == CopyProtection.PRICE) { "旧保护方式已停用，请重新确认跟随价格" }
        require(rule.size.supported) { "旧手数方式已停用，请重新设置" }
        require(rule.size != CopySize.RATIO || rule.value in 1.0..1e6) { "复制倍数不能小于 1" }
        require(srcTick.compareTo(dstTick) == 0 && from.pointValue > 0 && to.pointValue > 0 &&
            from.pointValue.isFinite() && to.pointValue.isFinite()) { "合约最小变动单位或乘数异常" }
        require(abs(from.pointValue / to.pointValue - 1.0) < 1e-7 &&
            source.tickValueMicrosPerLot == dest.tickValueMicrosPerLot) {
            "主从合约乘数或 Tick 价值不符"
        }
    }

    fun price(v: Long): Long = BigDecimal.valueOf(v, source.priceDecimals).movePointRight(dest.priceDecimals)
        .longValueExact().also { require(it > 0 && it % dest.tickSize == 0L) { "委托价格无法按目标合约换算" } }

    /** Net target in hundredths. Size the confirmed net, never the individual fills. */
    fun target(net: Long): Long {
        if (net == 0L) return 0L
        require(net % 100 == 0L && net != Long.MIN_VALUE) { "主账户数量无效" }
        val qty = BigDecimal.valueOf(abs(net) / 100)
        val count = when (rule.size) {
            CopySize.SAME -> qty
            CopySize.RATIO -> qty.multiply(BigDecimal.valueOf(rule.value))
            CopySize.FIXED, CopySize.CONTRACT, CopySize.RISK -> error("旧手数方式已停用")
        }.setScale(0, RoundingMode.DOWN)
        if (count > BigDecimal.valueOf(rule.maxContracts.toLong())) throw CopyLimitExceeded()
        return count.longValueExact() * net.sign * 100
    }

    /** Match the leader's actual levels, irrespective of the follower's fill price. */
    fun protection(stop: Long?, take: Long?): Pair<Long?, Long?> =
        stop?.let(::price) to take?.let(::price)
}

internal class CopyLimitExceeded : IllegalArgumentException("目标仓位超过复制上限")

/** Ignore the pre-arm snapshot, then demand agreement between incremental fills and net positions. */
internal class CopyLedger(initial: List<Execution>, initialNet: Long = 0L) {
    private val seen = initial.associateByTo(mutableMapOf()) { it.id }
    var net = initialNet
        private set
    fun observe(fills: List<Execution>, allow: (Execution) -> Boolean) {
        for (e in fills) {
            val old = seen[e.id]
            if (old != null) {
                require(old == e) { "历史成交发生修订，请核对" }
                continue
            }
            require(e.sideKnown && e.id.isNotBlank() && e.lotsHundredths > 0 && e.lotsHundredths % 100 == 0L && allow(e)) {
                "发现非复制交易的成交或保护单触发，禁止自动重开"
            }
            seen[e.id] = e
            net = Math.addExact(net, e.side.direction * e.lotsHundredths)
        }
    }
}
