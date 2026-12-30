# TA 分批采集与逐柱对照

同一套探针覆盖 69 个 TA 接口、84 条声明和 113 列结果。用小批次定位具体问题时选 `UTTA2`，要验证未收线更新和回滚时用已有的完整 `UTTA1` 脚本。两种格式共用数值比较器。只有取得真实的 TradingView 日志，才能判断对应场景的平台一致性。

## 导出脚本

在仓库根目录执行下列命令。Windows 使用 `gradlew.bat`，并用双引号包住 `--args` 的参数。

```bash
./gradlew :composeApp:pineTaGolden --args="export-batches build/ta/export"
./gradlew :composeApp:pineTaGolden --args="export build/ta/full"
```

第一条命令生成 16 份 Pine v6 脚本和 `batch-manifest.json`。四种模式各有四批，依次覆盖第 1–30、31–56、57–88、89–113 列。同一函数的各重载和元组成员始终在同一批。文件名中的 B1 至 B4 后缀标记本批探针布局。清单中的 `offset`、`output_offset` 和重载列号从 0 开始，报告中的 `output_1based` 从 1 开始。

| 模式 | 计算周期 | 输入 |
| --- | --- | --- |
| daily-clean | 当前图表周期 | 原值 |
| daily | 当前图表周期 | 按固定规律注入缺值 |
| weekly-clean | 日线图请求 1W | 原值 |
| weekly | 日线图请求 1W | 按固定规律注入缺值 |

`daily` 沿用旧格式名称。主图也可为分钟图，运行对照时传入正确的分钟数。第二条命令保留[原有四份完整脚本](phase3d-golden-tests.md)，每份覆盖全部 113 列。

## 采集

1. 选择标准 K 线和整数成交量品种。记录交易所、精确合约、时段、图表周期、价格调整设置和采集时间。保留脚本、清单及其 SHA-256。选择已收线且不会在采集中推进的窗口。
2. 在 TradingView 的 Pine Editor 分别运行同一模式的 B1 至 B4。每份脚本单独保存 [Pine Logs](https://www.tradingview.com/pine-script-docs/writing/debugging/#pine-logs) 原始 CSV 或完整日志文本。必须保留含 `UTTA2|` 的完整消息。图表 OHLCV 导出缺少脚本输出。
3. 每批应从编号 0 开始，至少有 60 根连续编号的已确认柱。不同批次的品种、主图周期、时间、OHLCV 和行数必须相同。交易时段之间允许有自然间隔。每批只记录收线值，若四次采集之间新增了 K 线，需要重新采集相同窗口。
4. 盘中对照单独运行完整图表脚本，勾选 `Include open-bar updates`。保留同柱至少两次 `U`、该柱的 `C` 和下一根的记录。每次运行使用独立文件并保留顺序。

## 生成报告

以下命令分别演示日线批次和一分钟盘中日志。文件名由采集者指定，工具从日志中识别模式与批次。同模式一次只提供一组完整脚本日志或四个批次，批次顺序不限。不同分钟数分别运行。报告目录中的同名输出会更新。

```bash
./gradlew :composeApp:pineTaGolden --args="report 1440 build/ta/report-d1 captures/b1.csv captures/b2.csv captures/b3.csv captures/b4.csv"
./gradlew :composeApp:pineTaGolden --args="report 1 build/ta/report-live captures/live.csv"
```

| 文件 | 核查内容 |
| --- | --- |
| `summary.json` | 输入文件哈希、预期脚本哈希、四种模式状态、缺少的批次、已确认柱数、盘中记录、连续更新覆盖与重算差异 |
| `columns.csv` | 各模式各 113 列的接口、重载、表达式、有限值和缺值数量、差异总数及最大绝对误差 |
| `differences.csv` | 每处不一致的文件、物理行号、柱号、同柱更新序号、状态、毫秒时间、结果列、期望与实际值、误差及容差 |

按 `input_file`、`line` 回到原始记录。按模式、接口、`output_1based` 搜索全部差异。`reference_vs_engine` 表示输入日志和本地计算的比较，`rollback_vs_rebuild` 表示本地增量状态与重新计算的比较。后者不产生平台证据。接收到首个 `U` 后，比较器同时逐次检查后续增量和重新计算的结果。

- `na` 和 `NaN` 都代表缺值，只有两边均缺值才一致。空列、截断、非数值、无穷值和非整数成交量均拒绝。OHLC 价格统一换算到九位小数。
- 数值容差取绝对容差与 `abs(expected) × 2e-10` 的较大者。日志比较的绝对容差起点为 `1e-10`。保留既有的 III、VWAP 通道、BBW、相关系数舍入修正。回滚重算使用 `1e-8` 绝对容差。每处差异都附有该次实际阈值。
- `matched` 只说明本次提供的模式全部通过。四种模式是否全匹配看 `all_modes_matched`，盘中覆盖另看 `live_sequence`。缺批、缺乏任何有限参考值的列、数值不一致或格式错误都会写入报告并以非零状态结束。单批也可检查，未采集的列标记为 `no_reference`。
- 省略所有 CSV 会生成 `no_reference` 空报告。工具只记录用户提供的输入及预期导出脚本哈希，无法证明日志来源或保证实际执行的脚本未经修改。报告不会更改兼容性矩阵。

## 本地回归

```bash
./gradlew :composeApp:desktopTest --tests '*PineTaReportTest' --tests '*PineTaTradingViewTest'
```

回归将合成行情和模拟日志放在临时目录，检查各批次与组合脚本的输出、错误定位、容差和报告可重复性。无外部 CSV 时，原有平台验证用例跳过。要将真实数据纳入原证据审计，仍使用[完整 UTTA1 采集流程](phase3d-golden-tests.md)。
