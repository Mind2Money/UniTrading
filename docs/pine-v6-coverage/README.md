# Pine v6 API Coverage Phase 2

基于 PR #36 的最终提交 `87e5c4ded1f217188218bcf8a1cbb91bd60a1439`。官方清单来自 2026 年 12 月 9 日的 Pine v6 Reference Manual 数据，原始模块地址和 SHA-256 记录在 `reference.json`。清单包含函数、构造器、方法、变量、常量、类型、字段、注解、关键字和运算符。同名函数、方法和变量各自计一项。同一项的各条官方声明各自计数。

- [Reference Manual](https://www.tradingview.com/pine-script-reference/v6/)
- [覆盖率及专项审计](summary.md)
- [逐 API 兼容性矩阵](matrix.csv)
- [逐声明、命名参数及运行诊断](overloads.csv)
- [待核实差异及缺失功能](differences.csv)
- [UniTrading 扩展与注册别名](unitrading-only.csv)
- [从编译器导出的注册表快照](registry.json)

## 如何读矩阵

| 字段或状态 | 统计口径 |
| --- | --- |
| `registered` | `yes` 表示存在于编译器的函数、方法、类型或名称表。语法特性标记 `parser`，单看其编译与执行证据。 |
| `compile`、`execute` | 独立记录本地探针结果。样例包含必填参数调用及可生成的完整命名调用。成功执行只说明运行时完成该样例。 |
| `regression` | 归属到该 API 的独立行为测试全部通过时标为 `passed`。 |
| `tradingview` | 读取显式提供的 TradingView 导出，逐 API 比较数值。通过要求每条输出有有限参考值且和解释器一致。资料缺失为 `no_reference`。已核对的日线、周线、已确认柱和盘中快照样本数记录在同一行。 |
| `local_full` | 注册无已知参数缺口，全部声明通过可生成的完整本地探针，相关行为回归通过。这个状态的适用范围是本轮本地样例及其断言。 |
| `local_smoke` | 已通过生成的本地样例，全部重载或独立行为仍待验证。 |
| `partial` | 已知存在参数、行为或行情来源限制。 |
| `unsupported` | 缺少解释器注册，或运行明确依赖暂不可用的数据。 |
| `unverified` | 样例不足以作出结论。逐声明表保留失败诊断、无法生成的用例以及各阶段结果。 |

策略条目保留在全手册分母中，指标范围另计。注册率按命名空间所有条目计算。所有自动探针均使用本地构造的确定性 K 线。真实行情语义由券商数据路径和回归断言共同约束。

## 行情范围

- `ticker.new`、`ticker.modify` 和 `ticker.inherit` 解析券商可用的期货代码和对应时段。`ticker.standard` 移除品种修饰符。支持已识别合约的电子盘和美盘常规时段。在 CME 期货上，`session.regular` 对应电子盘，`us_regular` 对应美盘常规时段。回放请求使用已揭示的分钟数据。日线结算价切换、连续合约回溯调整和分红拆股序列缺少数据时明确报错。
- `request.security` 和 `request.security_lower_tf` 依赖可用的品种、周期、预热和回放截止时间。货币转换、财务、经济数据及其他供应商序列的缺口列在专项审计中。
- `request.footprint`、`footprint.*`、`volume_row.*` 优先使用覆盖对应时间段的成交记录。缺少成交记录时，现有回退路径使用已收线的低周期 K 线重建，参考数据不足时返回 `na`。精确成交方向、价位分配以及历史 TradingView 足迹数值有待实测。
- `syminfo.*` 从券商合约规格和现有期货目录读取。交易所专用元数据仍有缺口。`session.*` 布尔值依赖 CME 周历及现有图表时段定义。逐合约节假日、特殊休市和股票盘前盘后缺少行情依据。

## 复现

在仓库根目录执行。Compose 测试需要可用的桌面显示或虚拟显示。

```bash
mkdir -p build/pine-v6
python3 scripts/pine-v6-coverage.py plan build/pine-v6/probe-plan.json
./gradlew :composeApp:desktopTest --tests '*Pine*' \
  --tests com.unitrading.ui.IndicatorPickerUiTest \
  --tests com.unitrading.app.IndicatorSettingsTest
./gradlew :composeApp:pineV6Coverage \
  --args="build/pine-v6/probe-plan.json build/pine-v6/evidence"
python3 scripts/pine-v6-coverage.py report build/pine-v6/probe-plan.json build/pine-v6/evidence \
  composeApp/build/test-results/desktopTest docs/pine-v6-coverage
cp build/pine-v6/evidence/registry.json docs/pine-v6-coverage/registry.json
```

校验官方清单时，将 `reference.json` 所列模块下载到本地，再交给提取器。脚本只读固定 SHA-256 对应的模块，写入声明事实。

```bash
curl -fL https://static.tradingview.com/static/bundles/11967.d7098e74d419784b9397.js -o build/pine-v6/reference-module.js
node scripts/extract-pine-v6-reference.mjs build/pine-v6/reference-module.js build/pine-v6/reference.json
cmp build/pine-v6/reference.json docs/pine-v6-coverage/reference.json
```

使用真实平台导出时，在测试和导出覆盖率证据的进程中设置 `UNITRADING_TA_TRADINGVIEW_LOG`。用系统路径分隔符传入多个 CSV。日线默认 1440 分钟，盘中图可设 `UNITRADING_TA_CHART_MINUTES`。Gradle 证据记录每份参考文件的 SHA-256、运行模式、收线数、更新数及逐 API 的比较结果。未提供参考时 JVM 测试会显示跳过。

- [TA 参考导出方法](../pine-indicators.md#原生-ta-数值对照)
- [TradingView 命名时段](https://www.tradingview.com/pine-script-docs/concepts/sessions/)
