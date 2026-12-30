package com.unitrading.app

import com.unitrading.broker.Execution
import com.unitrading.broker.Instrument
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import kotlinx.serialization.Serializable
import java.util.concurrent.TimeUnit

/** The observation is made before any contract search. Use one local monotonic
 * clock for durations. Broker timestamps are evidence, never a common clock. */
internal data class CopyTrigger(val fill: Execution, val seen: Long)

/** Quantity fields use the broker model's hundredths. Positive drift is adverse
 * for both directions. Partial receipts are separate updates for the same order. */
@Serializable
internal data class CopyReceipt(
    val masterFill: String, val childFill: String, val orderId: String,
    val cumulative: Long, val requested: Long, val latencyMs: Long?,
    val quotaMs: Long, val queueMs: Long, val ackMs: Long, val fillMs: Long,
    val driftTicks: Double?,
    val action: CopyOperation? = null,
    val sources: List<String> = emptyList(),
    val quantity: Long? = null,
    val masterTime: Long? = null,
    val childTime: Long? = null,
    // Formatted at receipt time with the follower's own price scale. Older journal rows have no fill price.
    val fillPrice: String? = null,
)

internal class CopyTiming(
    private val trigger: CopyTrigger?,
    private val destination: Instrument,
    private val basis: BigDecimal?,
    private val onReceipt: (CopyReceipt) -> Unit,
    private val action: CopyOperation,
    private val sources: List<String> = emptyList(),
) {
    val masterId get() = trigger?.fill?.id
    fun missed(reason: String, record: (List<String>, CopyOperation, String) -> Unit) {
        val id = masterId ?: return
        record(sources.ifEmpty { listOf(id) }, action, reason)
    }
    private val started = System.nanoTime()
    private var queued = started
    private val epoch = System.currentTimeMillis()
    private var dispatched = queued
    private var acknowledged = queued

    // Session boundary only. The broker may delay the actual network write.
    fun enqueue() { queued = System.nanoTime() }
    fun dispatch() { dispatched = System.nanoTime() }
    fun acknowledge() { acknowledged = System.nanoTime() }

    private fun ms(ns: Long) = TimeUnit.NANOSECONDS.toMillis(ns)
    private fun local(ns: Long) = Instant.ofEpochMilli(epoch + ms(ns - started))
    private fun broker(at: Long?): String = when {
        at == null || at <= 0 -> "未知"
        at !in (epoch - 60_000)..(epoch + 60_000) -> "时钟待核对($at)"
        else -> Instant.ofEpochMilli(at).toString()
    }

    fun receipt(fill: Execution, cumulative: Long, requested: Long): String {
        val observed = System.nanoTime()
        val label = if (cumulative == requested) "全部成交" else "部分成交"
        val seen = trigger?.seen
        val latency = if (seen != null) "${ms(observed - seen)}ms" else "未知"
        val drift = basis?.let {
            (fill.price.toBigDecimal() - it).divide(destination.tickSize.toBigDecimal(), MathContext.DECIMAL64).toDouble() * fill.side.direction
        }
        onReceipt(CopyReceipt(masterId.orEmpty(), fill.id, fill.orderId, cumulative, requested,
            seen?.let { ms(observed - it) }, ms(queued - started), ms(dispatched - queued),
            ms(acknowledged - dispatched), ms(observed - acknowledged), drift, action, sources,
            fill.lotsHundredths, trigger?.fill?.timeMs, fill.timeMs, destination.formatPrice(fill.price)))
        return "复制耗时 · $label ${cumulative / 100}/${requested / 100} 张 · 主成交 ${trigger?.fill?.id} ${broker(trigger?.fill?.timeMs)}" +
            " · 本机首见 ${seen?.let(::local) ?: "未知"} · 入队 ${local(queued)} · 提交通道 ${local(dispatched)}" +
            " · 受理回报 ${local(acknowledged)} · 跟随成交 ${fill.orderId}/${fill.id} ${broker(fill.timeMs)}" +
            " · 额度核对 ${ms(queued - started)}ms · 排队及预检 ${ms(dispatched - queued)}ms" +
            " · 等待受理 ${ms(acknowledged - dispatched)}ms · 受理后至成交回报 ${ms(observed - acknowledged)}ms" +
            " · 首见至成交回报 $latency（本机计时）"
    }
}
