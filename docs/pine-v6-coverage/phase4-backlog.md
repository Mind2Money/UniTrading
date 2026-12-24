# Phase 4 交接清单

1. 捕获四份 TA 导出脚本和动态 Math 的真实 TradingView 日志，保存脚本、品种会话和文件哈希。对每个差异保留逐柱的实际值及调用位置。补齐平坦、零量和实时收线场景。
2. 用 95 份原始脚本核对省略默认值、Table 和 Fill 实际绘制以及盘中 UDT。只有已观察到的行为才更新矩阵。
3. 在明确授权的只读会话中分别捕获 Tradovate、Rithmic 的实际及连续合约、ETH/RTH、补柱和逐笔字段。验证已确认绘图的状态恢复，调查 Rithmic 延迟断线后 5 分钟末柱的偶发断言。
4. 继续导入 CME 按产品、年度和时段发布的可追踪资料。对新假日先以正式交易时段和原始行情复核，再提交数据版本。
5. 跟踪 5,000 至 20,000 柱、多个指标在真实设备长时运行中的分配率、峰值、未确认延迟和缓存淘汰。先复测 10,000 根及 20,000 根的全历史 P50，并检查实时动态请求键的订阅回收。
6. 在同一候选 SHA 上完成 Windows 真机与 runner、Android 两种真机、macOS 构建及 iOS Candle Cache 编译。只有交齐平台及实盘验收后重新评估生产发布条件。

## PR54 本地第四阶段复测

用同一份 [plan.json](plan.json) 对第三、四阶段的应用 JAR 分别执行 `PineV6CoverageAudit`。两次各执行 6,333 个检查项，沿用原有成功、失败和跳过判定。此处记录本地复测，保留历史兼容矩阵和平台证据。

| 本地版本 | 通过 | 失败 | 跳过 |
| --- | ---: | ---: | ---: |
| 第三阶段 | 6,090 | 179 | 64 |
| 第四阶段 | 6,104 | 171 | 58 |

新增通过项包括 8 项合法调用和 6 项预期拒绝的错误调用。前者涉及 `ticker.heikinashi`、`runtime.calculation.mode` 及其两个常量、`display.pine_screener`。后者在合法对照脚本能够编译后才可判定。没有已通过项退回失败或跳过。计数包含同一 API 的多种调用，不能用来推算与 TradingView 的数值一致率。

- `PineSyntheticFeedTest` 检查合成 OHLC、内置 TA、同品种与跨品种报价精度、回放、盘中修订和显示位置。独立警报路径由 `IndicatorAlertTest` 验证。
- `PineMathConformanceTest.allMathBuiltinsMatchTradingViewPineLogs` 使用已有 12 行 TradingView 样本，覆盖 24 个函数和 4 个常量。
- `PineTaTradingViewTest.localCombinedAndPerFunctionEvaluationsAgreeForChartAndWeeklyWithMissingInputs` 比较同一引擎组合求值和逐函数求值。4 组日线及周线、含缺值及无缺值的本地样本各 160 根、113 列，共 72,320 项，按现有容差均一致。未提供 TA 平台日志，该项仍为 `no_reference`。
