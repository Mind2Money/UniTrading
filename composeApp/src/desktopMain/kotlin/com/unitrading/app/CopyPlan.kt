package com.unitrading.app

import com.unitrading.broker.*
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.sign

internal fun CopyGroup.validate(others: List<CopyGroup>) {
    require(name.isNotBlank() && name.length <= 48 && id.isNotBlank()) { "请输入 1 至 48 个字符的组名" }
    require(symbol.isNotBlank() && followers.isNotEmpty()) { "请设置合约模式和至少一个跟随账户" }
    require(symbol == COPY_AUTO || contractCode.matches(symbol.uppercase())) { "主账户请选择自动或到期合约" }
    val members = followers.map { it.account } + master
    require(members.distinct().size == members.size) { "主从账户不能重复" }
    require(others.none { it.id != id && (it.master in members || it.followers.any { f -> f.account in members }) }) {
        "该账户已绑定其他组，不能重复或循环跟单"
    }
    for (f in followers) {
        require(if (symbol == COPY_AUTO) f.symbol in setOf(COPY_AUTO, COPY_MICRO, COPY_STANDARD)
            else contractCode.matches(f.symbol.uppercase())) { "主从账户合约模式不一致" }
        require(f.maxContracts in 1..10000) { "请填写 1 至 10000 张的上限" }
        require(f.value.isFinite() && f.value > 0 && f.value <= 1e6 &&
            (f.size != CopySize.FIXED || f.value % 1 == 0.0 && f.value <= f.maxContracts)) { "手数、倍数或风险金额无效" }
        require(f.stopTicks in 0..1000000 && f.targetTicks in 0..1000000 &&
            (f.protection != CopyProtection.INDEPENDENT || f.stopTicks > 0)) { "独立保护需要正数止损 Tick" }
    }
}

internal val Side.direction get() = if (this == Side.BUY) 1L else -1L
internal val Position.net get() = side.direction * lotsHundredths

private val contractCode = Regex("([A-Z0-9]+)([FGHJKMNQUVXZ])([0-9]{1,2}|[0-9]{4})")
private val micro = mapOf("NQ" to "MNQ", "ES" to "MES", "YM" to "MYM", "RTY" to "M2K",
    "GC" to "MGC", "CL" to "MCL")
internal fun Instrument.copyEligible() = !isContinuous && futures != null && currency == "USD" &&
    tickSize > 0 && tickValueMicrosPerLot > 0 && priceDecimals in 0..12 &&
    contractCode.matches(symbol.uppercase())

/** Match the contract actually traded. Never send a continuous symbol or the destination's front month. */
internal class CopyMatch(private val source: Instrument, selector: String) {
    private val parsed = requireNotNull(contractCode.matchEntire(source.symbol.uppercase())?.groupValues
        ?.takeIf { source.copyEligible() }) { "无法识别主账户到期合约 ${source.symbol}" }
    private val root = parsed[1]
    private val product = when (selector) {
        COPY_AUTO -> root
        COPY_MICRO -> micro[root] ?: root.takeIf { it in micro.values }
        COPY_STANDARD -> micro.entries.singleOrNull { it.value == root }?.key ?: root.takeIf { it in micro }
        else -> null
    } ?: error("不支持 $root 的大小合约转换")
    val query = product + parsed[2]

    fun resolve(catalog: List<Instrument>): Instrument? {
        val matches = catalog.filter { spec ->
            if (!spec.copyEligible()) return@filter false
            val (_, name, month, year) = contractCode.matchEntire(spec.symbol.uppercase())!!.groupValues
            name == product && month == parsed[2] && compatibleExpiry(source, spec, parsed[3], year)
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
        require(a == b || micro[a] == b || micro[b] == a) { "不支持这对品种转换" }
        require(srcTick.compareTo(dstTick) == 0 && from.pointValue > 0 && to.pointValue > 0 &&
            from.pointValue.isFinite() && to.pointValue.isFinite()) { "合约最小变动单位或乘数异常" }
        val factor = when { a == b -> 1.0; micro[a] == b -> 10.0; else -> 0.1 }
        require(abs(from.pointValue / to.pointValue - factor) < 1e-7 &&
            abs(source.tickValueMicrosPerLot.toDouble() / dest.tickValueMicrosPerLot - factor) < 1e-7) {
            "主从合约乘数或 Tick 价值不符"
        }
    }

    fun price(v: Long): Long = BigDecimal.valueOf(v, source.priceDecimals).movePointRight(dest.priceDecimals)
        .longValueExact().also { require(it > 0 && it % dest.tickSize == 0L) { "委托价格无法按目标合约换算" } }

    /** Net target in hundredths. Risk/fixed sizing describes a position, never each partial fill. */
    fun target(net: Long, entry: Long?, stop: Long?): Long {
        if (net == 0L) return 0L
        require(net % 100 == 0L && net != Long.MIN_VALUE) { "主账户数量无效" }
        val qty = BigDecimal.valueOf(abs(net) / 100)
        val count = when (rule.size) {
            CopySize.SAME -> qty
            CopySize.FIXED -> BigDecimal.valueOf(rule.value)
            CopySize.RATIO -> qty.multiply(BigDecimal.valueOf(rule.value))
            CopySize.CONTRACT -> qty.multiply(BigDecimal.valueOf(source.tickValueMicrosPerLot))
                .divideToIntegralValue(BigDecimal.valueOf(dest.tickValueMicrosPerLot))
            CopySize.RISK -> {
                val ticks = if (rule.protection == CopyProtection.INDEPENDENT) rule.stopTicks.toLong() else {
                    require(stop != null && entry != null && (entry - stop).sign == net.sign) { "按风险跟单需要有效止损" }
                    BigDecimal.valueOf(abs(entry - stop)).divide(BigDecimal.valueOf(source.tickSize), 0, RoundingMode.CEILING).longValueExact()
                }
                BigDecimal.valueOf(rule.value).movePointRight(6)
                    .divideToIntegralValue(BigDecimal.valueOf(dest.tickValueMicrosPerLot).multiply(BigDecimal.valueOf(ticks)))
                    .also { require(it >= BigDecimal.ONE) { "风险预算不足一张" } }
            }
        }.setScale(0, RoundingMode.DOWN)
        require(count <= BigDecimal.valueOf(rule.maxContracts.toLong())) { "目标仓位超过跟单上限" }
        return count.longValueExact() * net.sign * 100
    }

    fun protection(side: Side, sourceEntry: Long, stop: Long?, take: Long?, actualEntry: Long): Pair<Long?, Long?> {
        fun level(value: Long?, config: Int, direction: Long): Long? {
            if (rule.protection == CopyProtection.PRICE) return value?.let(::price)
            val offset = if (rule.protection == CopyProtection.INDEPENDENT) {
                if (config == 0) return null
                BigDecimal.valueOf(config * direction * side.direction)
            } else {
                if (value == null) return null
                BigDecimal.valueOf(value - sourceEntry).divide(BigDecimal.valueOf(source.tickSize), 16, RoundingMode.HALF_UP)
            }
            val rounded = BigDecimal.valueOf(actualEntry).add(offset.multiply(BigDecimal.valueOf(dest.tickSize)))
                .divide(BigDecimal.valueOf(dest.tickSize), 0, RoundingMode.HALF_UP).longValueExact()
            return Math.multiplyExact(rounded, dest.tickSize).also { require(it > 0) { "保护价无效" } }
        }
        return level(stop, rule.stopTicks, -1) to level(take, rule.targetTicks, 1)
    }
}

/** Ignore the pre-arm snapshot, then demand agreement between incremental fills and net positions. */
internal class CopyLedger(initial: List<Execution>) {
    private val seen = initial.associateByTo(mutableMapOf()) { it.id }
    var net = 0L
        private set
    fun observe(fills: List<Execution>, allow: (Execution) -> Boolean) {
        for (e in fills) {
            val old = seen[e.id]
            if (old != null) {
                require(old == e) { "历史成交发生修订，请核对" }
                continue
            }
            require(e.id.isNotBlank() && e.lotsHundredths > 0 && e.lotsHundredths % 100 == 0L && allow(e)) {
                "发现非跟单成交或保护单触发，禁止自动重开"
            }
            seen[e.id] = e
            net = Math.addExact(net, e.side.direction * e.lotsHundredths)
        }
    }
}
