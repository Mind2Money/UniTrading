package com.unitrading.ui

import com.unitrading.app.UiLanguage
import kotlin.test.Test
import kotlin.test.assertEquals

class EnglishLabelsTest {
    @Test fun everyTourVariantHasEnglishTitlesAndCompleteInstructions() {
        val flags = listOf(false, true)
        val all = mutableListOf<GuideStep>()
        for (tabs in flags) for (detached in flags) for (range in flags) for (tablet in flags) for (compact in flags)
            all += workspaceGuideSteps(tabs, detached, range, tablet, compact)
        all += replaySetupGuideSteps
        all += replayGuideSteps
        for (step in all.distinct()) for (source in listOf(step.title, step.text)) {
            val result = UiLanguage.ENGLISH.render(source)
            kotlin.test.assertTrue(result.isNotBlank() && result.none { it in '一'..'鿿' }, "$source -> $result")
            assertEquals(source, UiLanguage.CHINESE.render(source))
        }
    }

    @Test fun compositeCaptionsIncludeTheSelectedLanguageAndKeepValues() {
        for ((zh, en) in mapOf(
            "检查并模拟买入" to "Review simulated buy",
            "拖动调整行情栏宽度" to "Drag to resize the watchlist",
            "成交均价／委托价 6421.50" to "Average fill／Order price 6421.50",
            "回放 · @NQ · 5分钟" to "Replay · @NQ · 5m",
        )) {
            assertEquals(en, UiLanguage.ENGLISH.render(zh))
            assertEquals(zh, UiLanguage.CHINESE.render(zh))
        }
    }

    @Test fun orderRowsKeepPricesCountsAndShortcuts() {
        val examples = mapOf(
            "买入市价 1 张" to "Buy market 1 contract",
            "卖出突破 11 张 @ 5490.00" to "Sell stop 11 contracts @ 5490.00",
            "买入限价 @ 5490.00 · 打开下单栏填写 SL" to "Buy limit @ 5490.00 · Open order entry to set SL",
            "平仓 卖出 2 张 #42" to "Close position Sell 2 contracts #42",
            "撤销止损 #23" to "Cancel stop loss #23",
            "以 5490.00 打开下单面板" to "Open order panel at 5490.00",
            "一键推保本" to "Move stop to break-even",
            "移除 1 个指标" to "Remove 1 indicator",
            "移除 12 个绘图" to "Remove 12 drawings",
            "✓  锁定价格与 K 线比例" to "✓  Lock price to bar ratio",
            "时间周期可见性" to "Interval visibility",
            "Alt + Shift + S" to "Alt + Shift + S",
            "ESZ6 · +3 ticks" to "ESZ6 · +3 ticks",
            "每个品种、周期和时段最多 10000 根 · 查看占用与清理" to
                "Up to 10000 bars per symbol, interval and session · View usage and clear",
            "简体中文" to "简体中文",
        )
        for ((original, expected) in examples) {
            assertEquals(expected, UiLanguage.ENGLISH.render(original), original)
            assertEquals(original, UiLanguage.CHINESE.render(original))
        }
    }
}
