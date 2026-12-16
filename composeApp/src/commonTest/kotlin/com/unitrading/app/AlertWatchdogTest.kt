package com.unitrading.app

import com.unitrading.broker.Timeframe
import kotlin.test.*

class AlertWatchdogTest {
    private val rule = AlertRule("price", "offline", "MNQ", 2, 25, Timeframe.M1, "MNQ 26600",
        AlertCondition.UP, 2660000)
    private val checker = AlertWatchdog()
    private fun check(now: Long, state: String, active: AlertRule = rule, health: AlertHealth? = null) =
        checker.check(now, listOf(active), mapOf(active.id to state),
            if (health == null) emptyMap() else mapOf(active.id to health))

    @Test fun shortOutagesAreQuietAndLongOnesRequireAFreshQuoteForRecovery() {
        assertNull(check(0, "行情已断开"))
        assertNull(check(9_999, "行情已断开"))
        assertNull(check(10_000, "监控中"))
        assertNull(check(20_000, "行情已断开"))
        val notice = assertNotNull(check(30_000, "行情已断开"))
        assertEquals("行情已断开", notice.changes.single().label)
        assertNull(check(90_000, "行情已断开"))
        assertNull(check(95_000, "等待行情"))
        assertNull(check(100_000, "行情已断开"))
        assertNull(check(110_000, "行情已断开"))
        assertNull(check(115_000, "等待行情"))
        assertNull(check(225_000, "等待行情"))
        assertTrue(assertNotNull(check(230_000, "监控中")).recovered)
        assertNull(check(235_000, "监控中"))
    }

    @Test fun silentInitialAndStalledQuotesAreDistinctAndDoNotSpam() {
        assertNull(check(0, "等待行情"))
        assertNull(check(119_999, "等待行情"))
        assertEquals("尚未收到有效行情", check(120_000, "等待行情")?.changes?.single()?.label)
        val sample = AlertHealth(11L, 120_001L)
        assertTrue(assertNotNull(check(120_001, "监控中", health = sample)).recovered)
        assertNull(check(240_000, "监控中", health = sample))
        assertEquals("行情静默", check(240_001, "监控中", health = sample)?.changes?.single()?.label)
        assertNull(check(300_000, "监控中", health = sample))
        assertNull(check(310_000, "行情静默", rule.copy(enabled = false)))
        assertNull(check(311_000, "监控中"))
    }

    @Test fun onlyActiveFailuresAreReportedAndMatchingSymbolsAreGrouped() {
        val rules = listOf(rule, rule.copy(id = "other", channels = setOf(AlertChannel.SYSTEM)),
            rule.copy(id = "paused", enabled = false), rule.copy(id = "expired", expires = 20L))
        val states = rules.associate { it.id to "指标暂不可用" }
        val notice = assertNotNull(checker.check(20, rules, states, emptyMap()))
        assertEquals(2, notice.changes.size)
        assertEquals(1, notice.changes.count { it.system })
        assertEquals("指标暂不可用  offline · MNQ", notice.message { it })
        assertNull(checker.check(30, rules, states, emptyMap()))
        assertNull(check(40, "等待进入绘图时间范围"))
        assertNull(check(50, "等待指标数据"))
        assertEquals("绘图不存在或不可用", check(60, "绘图不存在或不可用")?.changes?.single()?.label)
    }
}
