package com.unitrading.app

import com.unitrading.broker.Execution
import java.time.Instant
import java.util.concurrent.TimeUnit

/** The observation is made before any contract search. Use one local monotonic
 * clock for durations. Broker timestamps are evidence, never a common clock. */
internal data class CopyTrigger(val fill: Execution, val seen: Long)

internal class CopyTiming(private val trigger: CopyTrigger?) {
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
        return "跟单耗时 · $label ${cumulative / 100}/${requested / 100} 张 · 主成交 ${trigger?.fill?.id} ${broker(trigger?.fill?.timeMs)}" +
            " · 本机首见 ${seen?.let(::local) ?: "未知"} · 入队 ${local(queued)} · 提交通道 ${local(dispatched)}" +
            " · 受理回报 ${local(acknowledged)} · 跟随成交 ${fill.orderId}/${fill.id} ${broker(fill.timeMs)}" +
            " · 额度核对 ${ms(queued - started)}ms · 排队及预检 ${ms(dispatched - queued)}ms" +
            " · 等待受理 ${ms(acknowledged - dispatched)}ms · 受理后至成交回报 ${ms(observed - acknowledged)}ms" +
            " · 首见至成交回报 $latency（本机计时）"
    }
}
