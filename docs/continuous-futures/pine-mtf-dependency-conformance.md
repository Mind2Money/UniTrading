# Pine 行情版本与跨周期依赖

基线 `d4ac744` 把部分源指纹保存在图表快照旁边。Pine 传递的 `NativeHistoryVersion` 未带完整指纹，尾柱与时间戳相同的源修订可能继续命中旧状态。

`NativeContinuousEngine` 计算版本身份。`TradovateBroker` 发布 `NativeChartSnapshot` 后，`TradingScreen` 把图表和请求周期的身份传给 `PineHistoryVersions`。原始源指纹跟随版本进入 `PineRealtimeSession` 和 `PineTargetCache`。正常 Tick 沿用历史身份和已确认 checkpoint，依赖于已确认修订与缓存区间的指纹在重建时确定。

| 身份维度 | 用途 |
| --- | --- |
| 实际月份 | 确定时间戳归属及真实执行月份。 |
| 历史修订及源指纹 | 识别原始历史补齐、修订、撤回和源身份。 |
| 账本修订 | 区分复权依据变化与原始月份行情变化。 |
| 价格口径、行情源及会话 | 分隔原价、B-ADJ、行情环境以及周期的兼容性。 |
| Worker 任务及最近输入 | 只接受当前实例、依赖版本及回放时钟匹配的结果。 |

跨品种缓存按脚本运行时实际请求的品种与周期判断。接受迟到计算前，`ChartPineState` 检查具体任务，按最新输入再验证。无关品种的改变不进入当前脚本依赖键。

`PinePhaseTwoMarketTest` 用完全相同的尾部和时间戳修订被请求品种，暖算与冷算对照，并检查行情源隔离。`ChartPineTest` 覆盖旧任务、回放时钟及组合指标输出。`ContinuousCacheConformanceTest` 比较七条路径的历史数值、信号和绘图。真实脚本语料与数据结构执行结果见 [回归差分台账](regression-difference-ledger.csv)。历史重新加载沿用 Pine 的 `varip` 语义，盘中状态的完全重现需要原始 Tick。

真实 SMT 脚本的两版超时堆栈显示 `PineRealtimeSession.securityUpdate` 将同周期目标末柱变化归入主图历史修订。本轮放宽了这一个判断。只有目标柱已开始且尚未收线、已确认主图历史无法看到该柱、确认区间内容完整一致时，才重算主图末柱。回放、较低周期、嵌套、墙钟依赖和启用历史前视的场景沿用更严格的判断。新增测试用相同工作流比较冷计算和增量结果，同时核对确认柱修订必须重算。

完整 SMT 的对照元组 `[high, low, time]` 在默认 5,000 根目标窗口上占用估算 25,000 个缓存单元，其中每个目标柱 1 个、每个三字段元组 4 个。该值超过 `PineTargetCache` 的 24,000 单元上限。此表达式也没有需要延续盘中变量的目标 checkpoint。对照末柱变化时仍会较重地重算目标历史。最终基准分别记录主图与目标的工作量。

另一个独立发布探针阻塞 100 次运行中的旧历史评估，随后提交新版本再放行旧计算。测试使用实际图表 Worker，旧结果发布 0 次，100 个新结果均被接纳。对应 CSV 和运行驱动随 Evidence 提供。

```sh
./gradlew :composeApp:desktopTest --tests '*PinePhaseTwoMarketTest*' --tests '*ChartPineTest*' --tests '*ContinuousCacheConformanceTest*' --tests '*PineSmtDivergenceTest*'
```

相关说明见 [跨周期失效](mtf-cache-invalidation.md) 和 [Runtime 内存](pine-runtime-memory.md)。
