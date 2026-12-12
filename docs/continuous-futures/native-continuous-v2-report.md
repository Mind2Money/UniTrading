# 自建连续合约 V2

自建连续历史从实际月份目录、成交量时间线和原始 K 线建立。应用保存原始月份快照及换月证据。连续投影和 Pine 计算依原有内存架构运行。图表底部的换月标记按对应柱定位，悬停或长按可查看交易日、新旧月份及合约代码。标记没有选择实际月份或下单的入口。

| 功能 | 验证位置 |
| --- | --- |
| 12 月 8 日前分页和取消、重试、上限 | `DesktopOlderHistoryTest` |
| 同日成交量、早晚换月、同向推进与跨两次换月 | `NativeVolumeHistoryTest` |
| 同日结算依据、旧账本隔离、累计复权、重启 | `NativeVolumeHistoryTest`、`NativeLedgerRevalidationTest`、`NativeFuturesTest` |
| 回放时点和 Pine 行情版本 | `NativeReplayPlanTest`、`ContinuousCacheConformanceTest`、`PinePhaseTwoMarketTest` |
| 新旧真实月份绑定和之前持仓保护 | `TradovateTests` 的 Mock 订单与重连场景 |
| 自选添加与迁移 | `MarketWatchPreferencesTest` |
| 底部标记和只读交互 | `NativeRollMarkerTest` |

Windows 和 Tradovate 真机行情与正式历史结算价验证尚未执行。旧性能验收保留原记录，Pine MTF 性能优化不在本轮范围。更多细节见 [历史分页](historical-pagination-conformance.md)、[成交量换月](volume-rollover-policy.md)、[同日结算价](settlement-back-adjustment.md)、[产品规则](native-futures-product-coverage.md)、[自选一次性迁移](default-market-watch-migration.md) 和 [真实行情](tradovate-history-validation.md)。
