# Pine v6 实时与回滚

`PineIntrabarConformanceTest` 核对普通 `var`、`varip`、确认柱及下一柱。跳过一轮执行的作用域保留此前的盘中值，经普通别名写入已保留对象的更新继续可见。测试覆盖首次在未收线柱创建的多层 UDT、引用集合、共享 Array/Map/Matrix、带 `varip` 字段的双向循环以及回滚后的独立分配。

回滚按稳定身份恢复数组及其底层视图、其他集合、坐标对象和 UDT，再覆盖 `varip` 字段。新 UDT 的普通字段按构造基线还原，已确认对象保留此前的收线状态。从历史初始化的保留集合在第一根实时柱开始跟踪新元素，覆盖变量及对象字段。嵌套切片保留中间视图边界。两个独立保留的切片共享同一普通源数组时，如果修改了切片结构，运行时给出明确诊断。源数组声明为 `varip` 时，多个切片使用同一份保留状态。现有容量约束继续生效。

`PineRuntimeDifferentialTest` 使用固定种子的 72 根 K 线与 24 种分批边界，比较完整历史、EMA、Box、Line、Label 和 UDT 结果。`PineRealtimeTest` 覆盖补柱后再次更新、确认历史修正、数组别名、历史窗口、回放和同一周期的缓存命中。

`PineChartWorkersTest` 使用两个独立图表与同源脚本，观察同时运行的 `var` 历史及 `varip` 盘中累积。改变参数、更换图表上下文和删除指标后，检查旧任务取消和当前结果隔离。测试复用现有每图表状态与并发调度。

`PineBrokerReconnectTest` 在现有 Tradovate 和 Rithmic 测试基础设施上覆盖行情缺口、历史补柱、MTF 缓存失效、确认值及绘图恢复。数据来自测试 fixture。真实账号和真实断线恢复需要独立设备与行情证据。

[TradingView Execution Model](https://www.tradingview.com/pine-script-docs/language/execution-model/) · [Variable Declarations](https://www.tradingview.com/pine-script-docs/language/variable-declarations/)
