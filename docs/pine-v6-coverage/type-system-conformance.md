# Pine v6 类型与限定符

| 规则 | Phase 3C 实现 | 回归断言 |
| --- | --- | --- |
| `const < input < simple < series` | 保留表达式的最低限定符和由有类型形参引入的来源。按类型、限定符选取可匹配的重载。 | `PineQualifierConformanceTest` 核对显式类型形参和省略类型形参的返回限定符，并验证不合法的实参。 |
| 有类型、未写限定符的形参 | 优先为 `series`。函数体调用需要 `simple` 时，将约束传播到相关形参及调用入口。 | 直接运算、条件、外层及内层函数传递的长度参数分别在合法和非法实参下执行。 |
| 元组与条件 | 采用参与值的最强限定符。 | 混合常量和价格序列，核对返回值及较弱限定符处的拒绝。 |
| 引用 | 引用值始终为 `series`。`const` 禁止重新绑定 ID，允许修改对象内容。 | 同一对象的别名观察字段变化，重绑得到明确的诊断。 |
| `math.random` | `seed` 接受 `series int`，继续保留独立调用点的随机状态。 | 同一历史独立执行结果相同、输出在区间内，错误限定及类型由编译测试覆盖。 |
| `na` 与布尔 | 拒绝直接与 `na` 比较。缺失值使用 `na()` 检查。 | 数值、引用和布尔历史有正向及负向断言。 |

基线限定符用例的 4 个失败由修复后的同一套用例覆盖。动态种子的本地序列可复现，当前没有 TradingView 动态种子序列的对照证据。用户函数和 Library 的复杂重载继续以逐声明报告为准。

[TradingView Type System](https://www.tradingview.com/pine-script-docs/language/type-system/) · [User-defined Functions](https://www.tradingview.com/pine-script-docs/language/user-defined-functions/) · [Pine v6 Reference](https://www.tradingview.com/pine-script-reference/v6/)
