# UniTrading Pine v6 Phase 3E 验收报告

## 基线和候选

本次开发分支为 `feature/pine-v6-semantic-conformance-phase-3e`。3D 原被测源码 `0d50922d64717ffe2e73e304c57b4ed8f81d7680`，3D 报告及开发基线 `b94dede64e52fa70da76ef339419ec900f459ffb`，3E 被测源码 `0bf4b79381a9f595bb862963453584f71acef870`。Phase 3D Evidence ZIP 逐项核对 240 个 SHA-256，已请求的报告与本地基线一致。3E 报告提交的完整 SHA 记录在交付 ZIP 的 `manifest.json`。[PR #36](https://github.com/Mind2Money/UniTrading/pull/36)

## 修复及验证

- 回放一致性测试在 3D 和早期 3E 均复现 Compose 全局空闲等待。最新测试通过受控帧、对按钮执行语义操作、按报告区块定位并等待本地记录状态，使八个结算用例可结束。保留原始超时、用户动作、保存及丢弃结果、盈亏与重新开局断言。图表坐标点击仍使用指针操作。
- 跨品种高周期更新只有明确未影响已确认历史时才共享图表前缀。最小复现旧路径重算七根，优化后只重算末柱。已确认历史修订仍重算并重新经过 EMA 预热。`lookahead_on` 保留重绘行为。
- 每指标目标检查点按结构成本设独立预算，包含历史页、对象引用图及集合状态。重复快照更新时间顺序，晚到快照可独立求值。失效、淘汰和超预算会明确降级。分享行情源与共享可变运行状态有各自的验证。
- `timeframe.change(timeframe="")` 使用当前执行周期，逐柱匹配 `timeframe.period`。显式非法周期继续拒绝。无参形式仍保留差异，等待真实默认语义证据。[TradingView Chart Information](https://www.tradingview.com/pine-script-docs/concepts/chart-information/#chart-timeframe)
- CME 节假日数据移入独立版本 TSV，并在构建中生成跨平台资源。用实际 IQFeed 归档验证已纳入的 2026 感恩节股指 ETH 数据。两种券商连接各自使用本地重连夹具。[生产验收与范围](production-validation.md)

## 审计结果

保留官方 1,171 个 API、1,459 条声明，其中指标范围 1,073 个 API、1,361 条声明。固定官方快照及重载 ID 保持一致。

| 指标维度 | 3D 复跑基线 | 3E |
| --- | ---: | ---: |
| 原生注册 | 974 | 974 |
| 编译通过 | 1,005 | 1,005 |
| 执行通过 | 1,016 | 1,016 |
| `behavior_verified` | 333 | 333 |
| `local_full` | 150 | 197 |
| `local_smoke` | 771 | 724 |
| `partial` | 95 | 95 |
| `unverified` | 8 | 8 |
| `unsupported` | 49 | 49 |

TA 独立本地计算已经关联 69 个 API、84 条官方声明、113 列输出。对照包含缺失值、等值和零量窗口、跨周期及实时回滚。47 个 API 的全部相应声明满足独立数值、正向编译运行、类型、重载形状和适用的拒绝要求，由 `local_smoke` 提升至 `local_full`。已有 API 级行为计数维持 333。新增 TradingView TA 参考为 0。已有 28 项 Math 固定参考继续作为平台证据。动态随机种子有本地参考和独立 TradingView 捕获脚本。[完整矩阵](matrix.csv) · [逐重载证据](overloads.csv) · [TradingView 对照](tradingview-conformance.md)

差异追踪保留 162 个旧差异 ID，其中 56 个待核查、24 个参数绑定差异、41 个未实现、33 个缺数据、8 个缺证据。95 份平台对照脚本继续按同一清单重验本地能力。`timeframe.change("")` 的修复单独记录，无参证据仍待取得。Table、Array、Fill、文档注解及复杂 `varip` 的平台缺口保持可追踪。[差异追踪](phase3e-difference-ledger.csv)

## 回归执行

| 任务 | 验收 |
| --- | --- |
| Pine JVM | 434 通过，0 失败，1 跳过。唯一跳过为缺少 TradingView TA CSV。 |
| Python 审计 | 21 通过，0 失败，0 跳过。 |
| 官方探针 | 6,090 通过，179 失败，64 跳过。已有失败和跳过保留其诊断。 |
| 历史差异回归及基线 | 677 项 3B 和 11 项 3C-Final 用例全部通过。72 根 K 线的 24 种随机路径通过。 |
| 回放、桌面和平板切页补充套件 | 226 通过，0 失败，0 跳过。部分用例与 Pine 主回归重复。 |
| 券商补充模块 | 首轮 209 通过，1 失败，0 跳过，最终候选同范围复跑 210 通过，0 失败，0 跳过。Phase 3D 基线同范围复跑 210 通过，0 失败，0 跳过。 |
| 内置指标 | 68 个全部通过已有历史、实时、回放和重载夹具。新增 VWAP 时间锚与百分比轨道数值对照。 |
| Android | Standard 和 GeckoView 调试构建通过。真机未执行。 |

`HistoricalReplayUiTest` 27 通过，0 失败，0 跳过。`ReplayConsistencyUiTest` 8 通过，0 失败，0 跳过。`DesktopWorkspaceTabsUiTest` 13 通过，0 失败，0 跳过。`TabletWorkspaceTabsUiTest` 14 通过，0 失败，0 跳过。

Rithmic 首轮失败发生在延迟检测断线后的 5 分钟末柱断言。已保留该次失败 XML。基线及候选的整组复跑均通过，另有六次本地 Rithmic 测试类执行未再次出现该失败。券商模块的生产代码和夹具与 3D 逐文件一致。本轮无法确定偶发失败根因，长时重连验收保持待验证。

95 份平台脚本的本地结果为 `behavior` 20 项，`compile_rejection` 56 项，`expected_compile_rejection` 1 项，`smoke` 18 项。脚本及日志状态见证据包。平台一致性结果待实际 TradingView 运行。

## 交付验收

见同批证据包中的 JUnit XML、原始中断栈、基准 JSON、实际源码收据及完整 SHA-256 清单。报告、补丁和 Git bundle 的提交关系逐一复核。[性能测量](performance-baseline.md) · [平台收据](platform-validation.md) · [总验收](phase3-final-report.md) · [Phase 4 后续清单](phase4-backlog.md)
