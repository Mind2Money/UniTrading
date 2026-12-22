# Phase 3E 生产验收证据

## 回放与模拟下单

3D 的 `gapToGoalClosesBeforeLaterIntrabarLoss` 在独立 JVM 超时，线程栈停在 `runOnIdle → waitForIdle → advanceTimeByFrame`，AWT 正在绘制图表。首次 3E 复跑在另一条丢弃结算记录的用例捕获同一调用链。结算测试现在按本地保存或丢弃完成来推进 Compose 帧，并核对弹窗消失、盈亏、已保存记录和退出状态。自动测试通过持仓止损、跨跳空达标、收盘结算、恢复、丢弃及写入失败校验本地状态。[跨平台收据](platform-validation.md)

券商连接场景用 `HistoricalReplayUiTest.openingReplayFromConnectedWorkspaceNeverSendsBrokerOrders` 的假连接检查下单调用次数。所有回放下单和结算均使用本地模拟订单。本轮证据采集使用本地夹具和只读历史存档。

## Pine 实时与资源

- 5,000、10,000、20,000 根合成 K 线使用固定种子，两个品种、两个高周期与两组独立参数和图表状态。逐柱核对窗口均值、前一已确认高周期收盘、绘图数量和独立参数。
- 每组 24 次未收线更新检查历史值和绘图不变。再执行批量补柱、已确认历史修订、删除与重新添加，以及含已知异常未来价格的回放跳转，检查结果恢复及截止时间。
- 既有 72 根、24 组随机分批路径、对象引用回滚、集合身份、Library 及并发 worker 测试保留。同内容快照可命中目标缓存，并推进缓存的时间戳。迟到快照的计算结果不会替换目标缓存中更新的状态。
- 可复用高周期目标检查点独立按调用点、品种和周期分配。每个指标的上限包含 8 个结果项、24,000 个加权单元和 8 MiB 估算检查点成本。释放、淘汰与超预算降级都能在测试中观察。独立请求共享行情输入，各自恢复可变对象。嵌套、聚合和墙钟表达式的盘中持久性限制会显式记录。

`PineRealtimeSession` 延续历史请求键直到重建。合成压力测试仅固定覆盖四个键。真实持续动态切换下的订阅清退和长时间运行仍待验证。[性能基准](performance-baseline.md) · [已知限制](known-limitations.md)

## 内置指标和重点断言

| 范围 | 证据 |
| --- | --- |
| 当前仓库内置源码 | `PineIndicatorPackTest` 读取指标清单，运行全量列表、默认参数及可生成的替代参数，校验各指标在测试行情上的输出和绘图。 |
| FVG MTF、SMT Divergence | 包内 FVG MTF 与 SMT 的流程测试，另有同周期、跨周期匹配、未确认小时柱与回放截止的特定数值和信号断言。 |
| Anchored VWAP、Supertrend | 包内 VWAP 分别对照 Session、Week 和百分比上下轨。Supertrend 有 TA 本地数值及实时重算对照。 |
| Volume Profile、Footprint | 成交量、价格行、成交方向、POC、Value Area、Imbalance 和回放截止以独立夹具验证。历史逐笔和实际绘制的 TradingView 对照仍待补。 |
| HTF Candles、Market Structure、MTF Dashboard | 验证高周期合并、Pivot、绘图和表格等共用路径。单独的同名真实脚本在本轮缺少逐指标完整验收证据。 |
| UDT、Library、集合 | 通过复杂对象与集合状态、对象身份、参考隔离以及 Library 独立回归覆盖。 |

## 真实历史行情与只读券商验收

| 来源 | 本轮覆盖 | 证据边界 |
| --- | --- | --- |
| IQFeed 存档 | 按存档原始哈希复跑股指期货 ES/MES、NQ/MNQ，核对节假日提前收市、芝加哥 DST、跨午夜及周月聚合。 | 真实历史 OHLCV。ZIP 保留成员文件哈希和断言输出。 |
| Tradovate | 本地重连夹具验证缺口补柱、目标缓存失效、绘图恢复和未确认值变化。 | 尚无真实只读会话。 |
| Rithmic | 本地重连夹具验证缺口补柱、目标缓存失效、绘图恢复和未确认值变化。 | 尚无真实只读会话。 |

CME 交易日历数据独立为 `cme-sessions.tsv`，包含版本、发布日期、公开来源、产品和时段。解析器验证时区、重叠规则、早收盘和跳过的交易日。2026 年感恩节的 ES、MES、NQ、MNQ 分别配置 ETH 和 RTH。RTH 按芝加哥当地日期跳过 11 月 26 日，11 月 27 日在 12:15 收盘，保留 12:14 开始的最后一分钟。其它年度和产品需要额外的日历数据。正式日历页面没有覆盖的日期继续按常规时段处理并保留数据限制。[CME Holiday and Trading Hours](https://www.cmegroup.com/trading-hours.html)

## Footprint

`CLASSIFIED_TAPE` 表示有完全分类的逐笔数据，`PARTIALLY_CLASSIFIED_TAPE` 保留未知方向量，`OHLCV_ESTIMATE` 表示低周期估算，`UNAVAILABLE` 表示数据不足。合成逐笔夹具检查买、卖、未知和总成交量守恒，并检查 Delta、POC、Value Area、Imbalance、价格行、实时更新和回放截止。原始 IQFeed 存档只验证 OHLCV。两家券商的历史逐笔深度、方向字段可用性和 TradingView 足迹值需要独立对照。

当前 Tradovate 实现向应用发布盘口深度和低周期 OHLCV，缺少 Pine 可用的分类逐笔。Rithmic 的实时逐笔最多保留 20,000 笔，券商 BUY/SELL 字段用于分类，其他值保留为未知。两种管道均需以账户权限和数据源实测确认历史逐笔、Bid/Ask 分类及深度。[Tradovate API](https://api.tradovate.com/) · [Rithmic APIs](https://www.rithmic.com/apis)
