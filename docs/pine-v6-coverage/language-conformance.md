# Pine v6 语言及函数行为

| 用例 | 核对内容 |
| --- | --- |
| `callerShadowingCannotChangeAFunctionParameterDefault` | 默认表达式取函数声明作用域的名称。调用者的局部同名变量与显式命名参数走各自的路径。 |
| `skippedBooleanOperandsDoNotAdvanceTheirTaInstances` | `and`、`or` 短路跳过的调用保持原本的累计状态。 |
| `localParameterHistoryReadsTheLastCommittedValueAtTheRequestedBar` | 本柱未调用时，局部历史引用按 K 线偏移读取此前提交的值，各调用点独立。 |
| `numericConversionsDynamicLoopsAndBoolHistoryUseV6Rules` | 动态循环边界、整数和浮点提升、布尔历史及非法转换。 |
| `onceIsConditionalHasAnIndependentCallScopeAndReturnsNoValue` | 条件可省略，多个调用点分别维护执行状态。结果不可赋值，条件必须为布尔。 |
| `onceCommitsOnlyOnAClosingTickAndRetainsLogSideEffects` | 价格来回穿过条件时的执行次数、日志、普通 `var` 回滚、`varip` 盘中累积和收线提交。 |

本轮修复了默认参数的作用域及 `once` 实现。局部历史、短路及动态循环保留已有实现并增加断言。递归和定义位置限制继续由现有函数、编译器与负向用例验证。当前诊断主要定位到源码行，缺少端到端列号和完整调用链。

[TradingView User-defined Functions](https://www.tradingview.com/pine-script-docs/language/user-defined-functions/) · [Execution Model](https://www.tradingview.com/pine-script-docs/language/execution-model/) · [once](https://www.tradingview.com/pine-script-reference/v6/#kw_once)
