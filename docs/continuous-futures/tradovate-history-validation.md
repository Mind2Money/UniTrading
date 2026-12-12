# Tradovate 自建连续合约历史验证

## 历史交易日历

`tradingSession/ldeps` 提供券商交易时段。历史回看同时读取按市场来源隔离的日历快照、已核验月份目录和 `cme-globex-2026-12-11.1` 规则。交易日历层根据芝加哥当地时间计算开收盘，交易日和原始行情时间戳统一记录于日志。已核验的经纪商交易时段和规则版本随历史快照保存。

- 2026 年常规 Globex 时段依据 ES、NQ、金和 WTI 的交易时段。日历对 CME 2026 年公告涉及但未核实开收盘的节假日保留未知状态。未知时段可能包含成交量交叉，历史时间轴需要证据才能穿过这些缺口。 [CME ES](https://www.cmegroup.com/markets/equities/sp/e-mini-sandp500.timeAndSales.html?videoId=6392288721112) · [CME NQ](https://www.cmegroup.com/markets/equities/nasdaq/e-mini-nasdaq-100.contractSpecs.html) · [CME GC](https://www.cmegroup.com/markets/metals/precious/gold/specs) · [CME CL](https://www.cmegroup.com/education/courses/event-contracts-underlying-markets/wti-overview)
- 感恩节两段电子交易归同一周五交易日。暂停与提前收盘按权益指数、能源和金属各自时段处理。 [CME 2026 假日日历](https://www.cmegroup.com/trading-hours) · [分品种交易时段表](https://www.paragonglobalmarkets.com/wp-content/uploads/2026/11/PGM_Thanksgiving-Holiday-Schedule_2026.pdf)
- 真实月份 ID 已核验时，市场数据可先进入待验证缓存。历史时段、真实月份归属和完成状态核验通过后才进入相应的连续原价序列。B-ADJ 使用账本中同日正式结算价。
- 实时订阅和订单映射继续使用当前券商目录中的交易时段和已核验主力。日历向前补齐和历史换月证据独立于订单路由。

## 运行日志

`NATIVE_HISTORY` 输出每次近期构建、左拖分页及历史源请求的结构化记录，包含 UTC 和 `America/Chicago` 时间。应用数据目录中，以 `native-history-diagnostics-v1` 结尾的快照保留最近 80 条记录。`mdGetChartSent` 根据 WebSocket 发送回执记录；`bounds` 提供裁剪前后的四个时间界限和最终范围。`calendarFiltered`、`unattributed`、`settlementFiltered` 和 `published` 分别记录各层筛选结果。证据只包含公开的品种和月份 ID、行情主机与统计字段。

## 授权只读对照

运行需要在 Windows 已保存的、授权访问对应行情的 Tradovate Demo 会话。环境缺少该会话时，真实行情验收为 BLOCKED。

从本分支运行以下命令。诊断在独立内存缓存中用 1 小时周期查询 2026 年 12 月 1 日至 11 日，同时读取 `ESZ6`、`@ES`、`ES1!`、`NQ1!`、`GC1!` 和 `CL1!`。自建连续结果分别输出原价和正式结算价复权的最早柱、柱数及完整性。请求端禁用订单写入。

```powershell
.\gradlew.bat :composeApp:tradovateReadOnlyLoginProbe -PconfirmTradovateReadOnly=true -PprobeNativeV2HistoryReadOnly=true
```

记录两版的源码提交、同一行情环境、最早最晚柱和实际柱数。在应用图表中分别截图 `ESZ6`、`@ES`、`ES1!` 原价与 `ES1!` B-ADJ，并核对早于 12 月 8 日的历史。提供截图与 `NATIVE_HISTORY`、`NATIVE_CALENDAR_COMPARISON`、`NATIVE_V2_HISTORY` 输出。离线回归数据只用于复现应用路径。
