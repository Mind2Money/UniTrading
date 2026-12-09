# Phase 3D 验收报告

## 基线与本地结果

从 PR #36 的 Phase 3C-Final 报告提交 `460451b75aaf17253b133db346f8ad6e99b17973` 建立本地分支 `feature/pine-v6-semantic-conformance-phase-3d`。上一轮被测源码为 `87792d5baf7c5563d678468d564a7f62e1ac123b`，本轮被测源码为 `0d50922d64717ffe2e73e304c57b4ed8f81d7680`。证据包清单记录报告提交的完整 SHA。PR #36 核查时处于开放草稿状态，远程 HEAD 与开发基线一致。[PR #36](https://github.com/Mind2Money/UniTrading/pull/36)

完整官方快照保留 1,171 个 API 和 1,459 条声明，其中指标范围为 1,073 个 API 和 1,361 条声明。参考快照及统计规则保持原样。新增数值与时序证据单独追踪，矩阵的覆盖率前后相同。

| 指标维度 | Phase 3C-Final | Phase 3D |
| --- | ---: | ---: |
| 原生注册 | 974 | 974 |
| 编译通过 | 1,005 | 1,005 |
| 执行通过 | 1,016 | 1,016 |
| `behavior_verified` | 333 | 333 |
| `local_full` | 150 | 150 |
| `local_smoke` | 771 | 771 |
| `partial` | 95 | 95 |
| `unverified` | 8 | 8 |
| `unsupported` | 49 | 49 |

| 验证 | 实际结果 |
| --- | --- |
| Pine JVM 主回归 | 424 通过，0 失败，1 跳过。唯一跳过为缺少 TradingView TA CSV。 |
| Python 审计工具 | 20 通过，0 失败。 |
| 官方覆盖率探针 | 6,333 个，6,090 通过，179 失败，64 跳过。失败及跳过数量与基线相同，逐项保留在差异和探针表中。 |
| 历史回归 | 677 个 Phase 3B 用例按原 ID 通过，11 个 3C-Final 新增用例全部通过。 |
| 内置指标 | 68 个全部通过历史、实时、回放及重载夹具，65 个覆盖非默认参数。 |
| 历史与实时状态 | 72 根 K 线的 24 种随机分批与逐根结果保持一致。Pine Workers、Library、复杂引用、MTF、图表切页和两个券商重连夹具通过。 |
| 回放与切页专项 | 37 个本地 JVM 用例通过，覆盖回放时间线、跨周期回放、CME 存档以及桌面和平板切页。部分用例与主回归重复。 |
| Android | 同一被测源码的 Standard 和 GeckoView 调试构建通过。真机运行待验证。 |

主测试在 Linux x64、JDK 21 上运行。补充扩大范围的回放 UI 运行在 `ReplayConsistencyUiTest.gapToGoalClosesBeforeLaterIntrabarLoss` 等待后取消。该用例未取得 JUnit 结果，取消日志随证据包保留。官方审计报告两次生成的字节一致。[完整 API 矩阵](matrix.csv) · [声明级差异](overloads.csv) · [测试收据](evidence.json)

## TA 数值与参数重载

逐一绑定 69 个 API、84 条官方声明和 113 个输出列。使用独立参考计算逐柱比较预热、`na`、等值窗口、零量、官方支持的动态长度、高周期计算和同柱修改、收线、下一柱。固定长度接口保留其类型约束。另有长周期窗口与多调用点独立状态的回归。[TA 声明和本地结果](phase3d-ta-declarations.csv)

新用例复现了滑动窗口进入完全横盘后，残余方差使标准差、布林带及带宽偏离参考值的问题。完全相等的窗口现在可精确归零。CCI 零平均偏差时返回 `na`，相关系数在判断零协方差之前先判定分母方差，零方差返回 `na`。保留了修复前的 JUnit 失败输出。[TradingView CCI 公式](https://www.tradingview.com/support/solutions/43000502001-commodity-channel-index-cci/) · [TradingView 相关系数说明](https://www.tradingview.com/support/solutions/43000502022-correlation-coefficient-cc/)

四个 Pine v6 导出脚本覆盖图表和 `1W` 请求，有带缺失值和直接行情两种输入。每个脚本有校验哈希，独立执行 Gradle 导出任务所得文件字节一致。图表版本可以捕获同柱多个 `U`、收线 `C` 和随后更新。TradingView 图表可打开，编辑器本次仍停留在加载状态。TA 和参数平台验收保持待取得参考数据，TA 样本通过数为 0。库内已有 28 项 Math 的真实固定参考样本继续通过，动态随机种子仍缺平台数据。[脚本和 CSV 指南](phase3d-golden-tests.md)

## 跨周期对象和请求状态

- `request.security()` 返回 Map、Matrix 或含这些集合的 UDT 时，快照按接收方运行时重新分配对象，同一快照内保持共享子对象关系。`request.security_lower_tf()` 支持把集合封装在 UDT 中返回，直接返回集合仍有诊断。循环对象图跨请求传递仍有明确限制。[TradingView 跨周期数据说明](https://www.tradingview.com/pine-script-docs/concepts/other-timeframes-and-data/)
- 每个请求调用点、品种和周期维护独立的状态。已确认柱保存常规字段，滚动中的目标柱恢复 `varip` 并回滚普通字段。防止过时快照取代较新的状态。额外测试覆盖独立品种、收线、下一柱和请求指定的 RTH 会话。
- 补柱、前缀修订、时间窗平移变化会重新评估相关历史。已有独立测试覆盖动态品种和周期、嵌套请求、`gaps`、`lookahead`、两种请求的回放截止及跨品种数据修正。嵌套、聚合和墙钟路径沿用重新评估机制，它们的盘中 `varip` 连续性仍待平台验证。目标缓存按原容量淘汰，淘汰后的盘中连续性也未认证。

## 真实 CME 市场数据

| 场景 | 证据与结论 |
| --- | --- |
| 连续合约与跨品种对齐 | 用既有发布包的 IQFeed 分钟线验证 `ES/MES`、`NQ/MNQ` 两组 1 分钟对齐，同一时间戳读到相应品种的原始收盘价。带到期月的合约需要独立行情。 |
| 芝加哥夏令时 | 四个品种均覆盖 2026-03-08 切换后的 17:00 CT 开盘，对应 22:00 UTC，以及 2026-11-01 切换后的 17:00 CT 开盘，对应 23:00 UTC。 |
| 感恩节、跨午夜和提前收市 | 验证 2026-11-26 12:00 至 17:00 CT 暂停和 2026-11-27 12:15 CT 结束。每品种验证 2,295 根分钟线。电子盘的两段都归入 11 月 27 日交易日。应用在回放到达收市时发布 15 分钟长的最后一根小时柱，并在此前继续返回上一根已确认小时柱。 |
| 周、月边界 | 用 MES 日线验证感恩节周收市落在提前收市时刻，以及 11 月月线起止与最后一根日线收盘价。 |
| ETH/RTH 与券商 | RTH 路由和两个券商断线补柱有本地夹具支持。原始 IQFeed 行情支持所列 ETH 窗口。Tradovate、Rithmic 实时样本、当月合约及 RTH 对照仍未取证。 |

应用侧仅加入经日历和存档核对的 2026 年感恩节股指 ETH 例外。其它节假日、年度更新、RTH 假日口径及自动交易日历接入仍待完成。存档及分文件 SHA-256 随测试证据保留。[CME Globex 节假日](https://www.cmegroup.com/trading-hours.html) · [2026 感恩节产品时段表](https://www.paragonglobalmarkets.com/wp-content/uploads/2026/11/PGM_Thanksgiving-Holiday-Schedule_2026.pdf)

## Footprint 来源审计

| 来源 | 券商公布能力和当前应用链路 | 待确认 |
| --- | --- | --- |
| Tradovate | 官方 API 提供 `md/getChart` Tick 流。当前应用把盘口发布为 L2，行情解析保留最新成交价，秒及分钟图提供低周期 OHLCV，尚无供 Pine 使用的逐笔成交或 Bid/Ask 成交分类。 | 账户权限、实际 Tick 深度和方向字段的可靠性。[Tradovate Market Data API](https://api.tradovate.com/) |
| Rithmic | 当前应用接收逐笔及券商 BUY/SELL 方向，其他值保留为未知。应用内实时窗口最多 20,000 笔，L2 依赖权限。官方说明产品提供历史 Tick 接口，当前 Pine 回放管道尚未接入历史成交方向。 | 账户的实时与历史权限、方向字段的覆盖率及盘口同步。[Rithmic APIs](https://www.rithmic.com/apis) |
| IQFeed 回放存档 | 本轮所用文件为分钟线和日线 OHLCV。 | 当前存档缺逐笔、方向和 Bid/Ask 成交分类。 |

Pine Logs 标明逐笔且有券商方向、逐笔但含未知方向、低周期 OHLCV 估算或缺数据。OHLCV 估算优先使用实际低周期量，起始平盘且缺少方向线索时保留未知方向。未知部分仍计入总成交量。`Volume Delta Table` 将买卖已分类量相加，已更新该例的预期值。真实逐笔及估算仅在各自的数据条件成立时提供，回放继续遵守数据截止。

## 剩余平台验证与交接

通过原包 SHA-256 和逐文件哈希恢复 81 份参数脚本和 14 份盘中脚本。本地 20 个显式对照通过行为断言，17 个脚本通过基础执行，1 个禁止把绘图引用放入 `varip` 集合的用例按预期拒绝。省略形式有 56 个编译拒绝，显式 `timeframe.change("")` 产生 1 个运行期诊断。24 条绑定差异、56 条待复核、8 项编辑器文档注解保留原分类。独立记录普通容器盘中新增、共享源数组的 `varip` 切片以及含绘图引用的 UDT，仍需实际多 tick 平台证据。[平台脚本索引](phase3d-platform-scripts.csv) · [参数差异](phase3d-binding-trace.csv)

本地工程回归通过，TradingView 新增一致性验收待真实参考数据，真实市场数据验收仅覆盖文件中所列 IQFeed 场景。两家券商实盘对齐、真实历史 Footprint、完整市场日历和设备验证已列入交接。Phase 3D 提交留在本地。[Phase 3E 交接清单](phase3e-backlog.md)
