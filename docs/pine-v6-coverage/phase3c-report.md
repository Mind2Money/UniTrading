# Pine v6 Semantic Conformance Phase 3C

本页保留 Phase 3C 原始验收记录。盘中引用补充验证及最新汇总见 [Phase 3C-Final](phase3c-final-report.md)。

开发基线 `63b6fcd98e4501882ac96c5d2b38921629f176cc`。最终被测源码 `aa1a2c9cfd912c2a74821f6b1a15b426ce7050f2`。本报告提交的直接父提交为被测源码，完整报告提交 SHA 记录在验收 ZIP 的 `manifest.json`。
PR #36 的 `002514f`、Phase 3B 被测提交 `c22436e`、报告提交 `63b6fcd` 按顺序保留在本阶段祖先链。开发、审计及平台构建均使用本地检出。

## 本地提交

- `043e7d32` Propagate Pine v6 qualifiers through typed parameters and references
- `71652fa0` Align Pine once and function default scope semantics
- `cc6691b9` Conform Pine collection iteration and object reference checks
- `a84cf887` Restore Pine intrabar aliases and enforce library global const access
- `aa1a2c9c` Validate documented table defaults and packaged Pine indicators

## 语义和缺陷修复

- 类型限定符传播覆盖有类型形参、`simple` 约束、用户重载、元组及引用。支持官方 `math.random()` 的 `series int` 种子。 [类型报告](type-system-conformance.md)
- `once` 按调用点独立运行并在收线提交。默认参数引用函数的声明作用域。短路、函数局部历史和动态循环补充行为断言。 [语言报告](language-conformance.md)
- 检查集合类型、函数和方法接收者、UDT 字段默认值及 `na` 比较。支持映射和矩阵的迭代。通过绘图对象图证明两层浅复制和别名在实时回滚中的状态。 [引用报告](reference-semantics.md)
- 实时回滚前恢复 `varip` 对象和别名。盘中新建 UDT 的普通字段回滚，标记字段保留。多工作器、多图表、参数变更及删除验证了旧任务取消与结果归属。 [运行时报告](runtime-conformance.md)
- 库链接器识别条件及表达式分支对模块全局变量的重新赋值。拒绝把可变全局量当成常量，保留局部遮蔽及每调用点的状态。 [库报告](library-conformance.md)
- 表格字号 setter 增加有官方说明的省略行为，函数和方法均使用 14。纠正 `indicator` 的条件参数探针及 `ta.vwap` 带标准差重载的对照。有效负向用例须先编译通过对照。

## 审计差分

官方快照按固定源哈希重新提取，逐字节匹配仓库。API 和逐重载数保留原分母，共 1,171 个条目及 1,459 条声明，指标范围分别为 1,073 和 1,361。报告和差异台账以相同收据重新生成，输出逐字节一致。

| 指标范围 | Phase 3B 基线 | Phase 3C |
| --- | ---: | ---: |
| 原生注册 | 974 / 1073 | 974 / 1073 |
| 编译通过 | 999 / 1073 | 1005 / 1073 |
| 执行通过 | 1015 / 1073 | 1016 / 1073 |
| 有行为证据 | 318 / 1073 | 333 / 1073 |
| TradingView 对照通过 | 28 / 1073 | 28 / 1073 |
| local_full | 147 / 1073 | 150 / 1073 |
| local_smoke | 771 / 1073 | 771 / 1073 |
| partial | 97 / 1073 | 95 / 1073 |
| unverified | 9 / 1073 | 8 / 1073 |
| unsupported | 49 / 1073 | 49 / 1073 |

| 审计差异 | Phase 3B 基线 | Phase 3C |
| --- | ---: | ---: |
| binding_shape_gap | 26 | 24 |
| needs_review | 68 | 56 |
| compiler_defect | 0 | 0 |
| probe_defect | 0 | 0 |
| runtime_defect | 0 | 0 |

| 3B 已修复用例 | 总数 | Phase 3C 重跑通过 | 未通过或未配对 |
| --- | ---: | ---: | ---: |
| compiler_defect | 205 | 205 | 0 |
| probe_defect | 472 | 472 | 0 |

3B 剩余声明及探针差异逐项归因 `binding_fixed` 6 条、`default_unconfirmed` 80 条、`language_fixed` 1 条、`platform_unobservable` 8 条、`probe_fixed` 3 条、`type_fixed` 4 条。

差异表保留 3B 的 26 条绑定差异、68 条待复核用例及 9 项 API 待验证分类。每行关联重载 ID、用例 ID、旧/新源码哈希、诊断及官方依据。剩余的 Table、Array、Fill、Timeframe 省略行为需要可复现平台证据。编译器、探针和运行时缺陷计数只反映本轮审计的已归因差异。

## 实际测试与构建

| 测试 | 通过 | 失败 | 跳过 |
| --- | ---: | ---: | ---: |
| 基线 JVM | 381 | 0 | 1 |
| 最终 JVM | 406 | 0 | 1 |
| 基线 Python 审计 | 18 | 0 | 0 |
| 最终 Python 审计 | 19 | 0 | 0 |
| 基线 API 探针 | 6063 | 191 | 64 |
| 最终 API 探针 | 6090 | 179 | 64 |

从仓库清单动态发现并验证 68 个指标。默认编译、历史运行、盘中更新、回放边界和重新加载均覆盖。65 个指标运行了一个有效非默认参数及之后的 tick。未找到适用替代参数的指标为 `accumulation-distribution`、`awesome-oscillator` 和 `bollinger-bars`。
预修复 JUnit 收据显示限定符组 4 项失败、语言组 2 项失败、集合与引用组 6 项失败。运行时、库及并发等 34 项相关测试随后通过。验收 ZIP 中的阶段收据绑定各自的被测实现。
原有 72 根 K 线、24 种随机分批条件下的差分回归继续纳入测试。Tradovate 与 Rithmic 重连均运行本地夹具，覆盖确认历史、补柱、MTF 缓存及绘图。
TradingView Math 参考状态为 `available`。TA 参考状态为 `no_reference`，相应 Golden Test 保留跳过。兼容性矩阵中的 TradingView 通过数只计可复核的参考结果。
Android 构建使用本地 Linux x86-64、JDK 21 与现有 SDK。

| Android 变体 | 构建 |
| --- | --- |
| Standard Debug | 通过 |
| GeckoView Debug | 通过 |

本轮未运行 Windows/macOS/iOS 专用 runner、GitHub Actions、真机及真实券商会话。桌面 UI 回归运行于 Linux/Xvfb。

## 限制与本地结论

- 仍有合法重载及数据条件的缺口，详细项见 [逐重载报告](overloads.csv) 与 [差异台账](phase3c-difference-ledger.csv)。注解的编辑器提示与发布语义仍待平台验证。
- 复杂盘中对象图、引用类型集合、Map 循环中的结构改动、诊断列号及调用链仍有限制。动态随机种子的交易平台序列、TA 全量数值及 MTF 专项验证仍缺参考。
- 建议的量化目标用于后续排序。规则、官方声明 ID 及分母沿用 Phase 3B。
- [Phase 3D 可执行待办](phase3d-backlog.md) 聚焦 TA、跨周期、会话、数据与残余语义。

本地交付验收通过。保留上列兼容性和平台验证限制。
