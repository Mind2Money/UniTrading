# Pine v6 实时与回滚

`PineIntrabarConformanceTest` 分别核对普通 `var`、`varip`、确认柱及下一柱。数组通过普通别名先于 `varip` 声明访问时，按当前 tick 的保留值读取。基本类型 Map、Matrix 的盘中保留与共同引用有断言。本轮验证了盘中新建 UDT 的普通字段复原至初值及 `varip` 字段延续。仍需继续验证盘中新分配的 UDT 和多个新引用互相指向的恢复条件。现有容量约束继续生效。

`PineRuntimeDifferentialTest` 使用固定种子的 72 根 K 线与 24 种分批边界，比较完整历史、EMA、Box、Line、Label 和 UDT 结果。`PineRealtimeTest` 覆盖补柱后再次更新、确认历史修正、数组别名、历史窗口、回放和同一周期的缓存命中。

`PineChartWorkersTest` 使用两个独立图表与同源脚本，观察同时运行的 `var` 历史及 `varip` 盘中累积。改变参数、更换图表上下文和删除指标后，检查旧任务取消和当前结果隔离。测试复用现有每图表状态与并发调度。

`PineBrokerReconnectTest` 在现有 Tradovate 和 Rithmic 测试基础设施上覆盖行情缺口、历史补柱、MTF 缓存失效、确认值及绘图恢复。数据来自测试 fixture。真实账号和真实断线恢复需要独立设备与行情证据。

[TradingView Execution Model](https://www.tradingview.com/pine-script-docs/language/execution-model/) · [Variable Declarations](https://www.tradingview.com/pine-script-docs/language/variable-declarations/)
