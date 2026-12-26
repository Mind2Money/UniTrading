package com.unitrading.broker

/** The foreground time chart only. A working ticker is not proof that bar replay succeeded. */
enum class ChartHistoryIssue(val message: String) {
    EMPTY("交易商未返回历史 K 线"),
    TIMEOUT("历史行情请求超时"),
    UNAVAILABLE("历史行情服务暂不可用，请稍后重试"),
    REJECTED("交易商拒绝了历史行情请求，请检查行情权限"),
    FAILED("历史行情加载失败，请检查连接"),
    LIVE_UNAVAILABLE("实时 K 线订阅失败，图表仅显示历史数据"),
}

/** Queried on market revisions, by the data feed rather than by the trading account. */
interface ChartHistoryRecovery {
    fun chartHistoryIssue(symbol: String, timeframe: Timeframe): ChartHistoryIssue?
    fun retryChartHistory(symbol: String, timeframe: Timeframe)
}
