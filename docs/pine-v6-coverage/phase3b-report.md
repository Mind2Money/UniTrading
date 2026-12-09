# Pine v6 Semantic Conformance Phase 3B

本轮覆盖内置参数绑定、局部兼容功能和验证证据。基线与最终报告沿用同一份 TradingView 官方快照，并以原 `overload_id`、`case_id` 对照。原始 Phase 3A 提交与所用基线复跑提交的 Git 树一致，树 SHA 为 `9539a4dd95f6a9f32b1ffd20f3424203cb31129c`。[原基线](phase3b-baseline.json) · [官方 v6 Reference Manual](https://www.tradingview.com/pine-script-reference/v6/)

## 阶段和提交

| 阶段 | 主要提交 | 内容 |
| --- | --- | --- |
| 3B-1 | `25e2228` | 共用类型契约、引用类型与多个 `timestamp()` 绑定 |
| 3B-2 | `a12969c`、`cc806d0`、`768e2aa` | 默认参数、绑定签名、格式化可变参数及缺数据诊断 |
| 3B-3 | `a83b322`、`1d26a3f`、`d92b6a5`、`fe1184f`、`888be38`、`d54519a` | 货币、券商元数据、绘图和设置交互 |
| 3B-4 | `9b63966`、`718ed9e`、`0c64d93`、`199cca7`、`664c416`、`f094fd7`、`817ef4d` | 行为探针、确认输入、官方指标历史及回放测试、常量和品种调用修正 |
| 3B-5 | `44dff3c`、`dd84905`、`bc5f284`、`c22436e` | 差分可追溯、发布说明及并行图表发布回归 |

## 实现与证据

- 内置绑定修复解决集合、绘图和字符串等 API 的实参误接收。可证明的缺省调用分别由正向编译、实际运行及状态断言验证。[绑定验收](builtin-binding-conformance.md)
- 新增货币、真实合约元数据及四种绘图样式。Box 自动换行、描边文字、价格轴选项和输入确认接入图表及设置入口。[能力和数据限制](api-completeness.md)
- 探针修复涉及集合/矩阵的构造、历史案例中使用错误参数、正确诊断的识别，以及无法观察编辑器元数据的注解。覆盖率变化分别反映实现、证据和探针质量。[探针说明](probe-conformance.md)
- 全部 68 个内置指标使用 1m、5m、1h、日线做历史编译和执行。追加未收线更新和受限时间的回放。历史输出、实时区别、绘制状态、MTF 恢复和 72 根 K 线的 24 组随机分批测试分别有独立用例。
- 新增六个 Pine 工作器的并发状态测试。Phase 3A 已有一次最大化测试初始化超时。3B-4 两项 UI 测试在初始化时超时，其中诊断记录了副图已出现、预期叠加指标数为 0 且无 Pine 错误。更新以工作器身份原子合并结果，覆盖同步发布、当前柱刷新和移除指标。
- 切页基线首次及 3B-1 曾等待盘中计数超时。回归增加线程安全的空行情标记，并等到行情接口实际读过空主周期后再发下一次更新。仍断言历史视窗保留及计数准确增加一次。

## 可复现的审计差分

PR #36 基线为 `002514fec1c090b4c28408765c57877104ef91bb`。复跑基线所用源码树的提交为 `ccd0e6c2546637fa8ad7f4d319ebe5ed6772061a`。
最终被测源码为 `c22436ea82129a1259755423baac94c7489d171e`。生成报告的提交以此提交为直接父提交。
官方清单共有 1171 个条目及 1459 条声明。
指标范围包含 1073 个条目及 1361 条声明。

| 指标范围 | Phase 3A | Phase 3B |
| --- | ---: | ---: |
| 原生注册 | 896 / 1073 (83.5%) | 974 / 1073 (90.8%) |
| 编译通过 | 865 / 1073 (80.6%) | 999 / 1073 (93.1%) |
| 编译结果混合 | 59 / 1073 (5.5%) | 27 / 1073 (2.5%) |
| 执行通过 | 919 / 1073 (85.6%) | 1015 / 1073 (94.6%) |
| 执行结果混合 | 2 / 1073 (0.2%) | 0 / 1073 (0.0%) |
| 有行为断言通过 | 177 / 1073 (16.5%) | 318 / 1073 (29.6%) |
| TradingView 对照通过 | 28 / 1073 (2.6%) | 28 / 1073 (2.6%) |
| local_full | 22 / 1073 (2.1%) | 147 / 1073 (13.7%) |
| local_smoke | 625 / 1073 (58.2%) | 771 / 1073 (71.9%) |
| partial | 286 / 1073 (26.7%) | 97 / 1073 (9.0%) |
| unverified | 13 / 1073 (1.2%) | 9 / 1073 (0.8%) |
| unsupported | 127 / 1073 (11.8%) | 49 / 1073 (4.6%) |

| JVM 审计批次 | 被测提交 | 通过 | 失败 | 跳过 | 探针通过 | 探针失败 | 探针跳过 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 基线 | `ccd0e6c25466` | 362 | 0 | 1 | 5116 | 779 | 283 |
| 3B-1 | `25e222898dd7` | 365 | 1 | 1 | 5310 | 581 | 287 |
| 3B-2 | `768e2aac2961` | 372 | 0 | 1 | 5630 | 460 | 98 |
| 3B-3 | `fe1184ffc1fd` | 377 | 2 | 1 | 5802 | 313 | 73 |
| 3B-4 | `f094fd75e1db` | 378 | 2 | 1 | 6015 | 196 | 66 |
| 最终 | `c22436ea8212` | 381 | 0 | 1 | 6063 | 191 | 64 |

| 原差异 | 原数量 | 最终各分类及数量 |
| --- | ---: | --- |
| `binding_shape_gap` | 64 | `binding_matched` 38、`binding_shape_gap` 26 |
| `compiler_defect` | 205 | `expected_compile_rejection` 198、`smoke` 7 |
| `missing_data` | 27 | `missing_data` 27 |
| `needs_review` | 270 | `missing_data` 6、`needs_review` 65、`smoke` 199 |
| `no_evidence` | 8 | `no_evidence` 8 |
| `probe_defect` | 472 | `expected_compile_rejection` 271、`smoke` 201 |

| 命名空间（指标范围） | 条目 | 3A 注册 | 3B 注册 | 3A 完整 | 3B 完整 |
| --- | ---: | ---: | ---: | ---: | ---: |
| (global) | 142 | 86 / 142 (60.6%) | 88 / 142 (62.0%) | 6 | 9 |
| adjustment | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| aggressor | 2 | 0 / 2 (0.0%) | 0 / 2 (0.0%) | 0 | 0 |
| alert | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| array | 98 | 98 / 98 (100.0%) | 98 / 98 (100.0%) | 9 | 25 |
| backadjustment | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| barmerge | 4 | 4 / 4 (100.0%) | 4 / 4 (100.0%) | 0 | 0 |
| barstate | 7 | 7 / 7 (100.0%) | 7 / 7 (100.0%) | 0 | 0 |
| box | 58 | 56 / 58 (96.6%) | 58 / 58 (100.0%) | 0 | 8 |
| chart | 12 | 12 / 12 (100.0%) | 12 / 12 (100.0%) | 0 | 0 |
| chart.point | 9 | 9 / 9 (100.0%) | 9 / 9 (100.0%) | 0 | 0 |
| color | 24 | 24 / 24 (100.0%) | 24 / 24 (100.0%) | 0 | 4 |
| currency | 56 | 0 / 56 (0.0%) | 56 / 56 (100.0%) | 0 | 56 |
| dayofweek | 7 | 7 / 7 (100.0%) | 7 / 7 (100.0%) | 0 | 0 |
| display | 7 | 6 / 7 (85.7%) | 6 / 7 (85.7%) | 0 | 0 |
| dividends | 5 | 1 / 5 (20.0%) | 1 / 5 (20.0%) | 0 | 0 |
| earnings | 7 | 2 / 7 (28.6%) | 2 / 7 (28.6%) | 0 | 0 |
| extend | 4 | 4 / 4 (100.0%) | 4 / 4 (100.0%) | 0 | 0 |
| font | 2 | 2 / 2 (100.0%) | 2 / 2 (100.0%) | 0 | 0 |
| footprint | 18 | 18 / 18 (100.0%) | 18 / 18 (100.0%) | 0 | 0 |
| format | 5 | 5 / 5 (100.0%) | 5 / 5 (100.0%) | 0 | 0 |
| hline | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| input | 13 | 13 / 13 (100.0%) | 13 / 13 (100.0%) | 0 | 0 |
| label | 63 | 62 / 63 (98.4%) | 63 / 63 (100.0%) | 0 | 4 |
| line | 48 | 48 / 48 (100.0%) | 48 / 48 (100.0%) | 0 | 8 |
| linefill | 10 | 10 / 10 (100.0%) | 10 / 10 (100.0%) | 0 | 0 |
| location | 5 | 5 / 5 (100.0%) | 5 / 5 (100.0%) | 0 | 0 |
| log | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| map | 21 | 21 / 21 (100.0%) | 21 / 21 (100.0%) | 2 | 14 |
| math | 28 | 28 / 28 (100.0%) | 28 / 28 (100.0%) | 0 | 0 |
| matrix | 97 | 97 / 97 (100.0%) | 97 / 97 (100.0%) | 3 | 9 |
| order | 2 | 2 / 2 (100.0%) | 2 / 2 (100.0%) | 0 | 0 |
| plot | 14 | 10 / 14 (71.4%) | 14 / 14 (100.0%) | 0 | 0 |
| polyline | 4 | 4 / 4 (100.0%) | 4 / 4 (100.0%) | 0 | 0 |
| position | 9 | 9 / 9 (100.0%) | 9 / 9 (100.0%) | 0 | 0 |
| request | 11 | 6 / 11 (54.5%) | 6 / 11 (54.5%) | 0 | 0 |
| runtime | 4 | 1 / 4 (25.0%) | 1 / 4 (25.0%) | 1 | 1 |
| scale | 3 | 0 / 3 (0.0%) | 3 / 3 (100.0%) | 0 | 0 |
| session | 9 | 9 / 9 (100.0%) | 9 / 9 (100.0%) | 0 | 0 |
| settlement_as_close | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |
| shape | 12 | 12 / 12 (100.0%) | 12 / 12 (100.0%) | 0 | 0 |
| size | 6 | 6 / 6 (100.0%) | 6 / 6 (100.0%) | 0 | 0 |
| splits | 2 | 2 / 2 (100.0%) | 2 / 2 (100.0%) | 0 | 0 |
| str | 18 | 18 / 18 (100.0%) | 18 / 18 (100.0%) | 1 | 9 |
| syminfo | 42 | 14 / 42 (33.3%) | 22 / 42 (52.4%) | 0 | 0 |
| ta | 69 | 69 / 69 (100.0%) | 69 / 69 (100.0%) | 0 | 0 |
| table | 44 | 44 / 44 (100.0%) | 44 / 44 (100.0%) | 0 | 0 |
| text | 10 | 8 / 10 (80.0%) | 10 / 10 (100.0%) | 0 | 0 |
| ticker | 9 | 4 / 9 (44.4%) | 4 / 9 (44.4%) | 0 | 0 |
| timeframe | 14 | 14 / 14 (100.0%) | 14 / 14 (100.0%) | 0 | 0 |
| volume_row | 16 | 16 / 16 (100.0%) | 16 / 16 (100.0%) | 0 | 0 |
| xloc | 2 | 2 / 2 (100.0%) | 2 / 2 (100.0%) | 0 | 0 |
| yloc | 3 | 3 / 3 (100.0%) | 3 / 3 (100.0%) | 0 | 0 |

新增原生注册 78 项。
- (global)（2） `string`、`table`
- box（2） `box.set_text_wrap`、`box.set_text_wrap`
- currency（56） `currency.AED`、`currency.ARS`、`currency.AUD`、`currency.BDT`、`currency.BHD`、`currency.BRL`、`currency.BTC`、`currency.CAD`、`currency.CHF`、`currency.CLP`、`currency.CNY`、`currency.COP`、`currency.CZK`、`currency.DKK`、`currency.EGP`、`currency.ETH`、`currency.EUR`、`currency.GBP`、`currency.HKD`、`currency.HUF`、`currency.IDR`、`currency.ILS`、`currency.INR`、`currency.ISK`、`currency.JPY`、`currency.KES`、`currency.KRW`、`currency.KWD`、`currency.LKR`、`currency.MAD`、`currency.MXN`、`currency.MYR`、`currency.NGN`、`currency.NOK`、`currency.NONE`、`currency.NZD`、`currency.PEN`、`currency.PHP`、`currency.PKR`、`currency.PLN`、`currency.QAR`、`currency.RON`、`currency.RSD`、`currency.RUB`、`currency.SAR`、`currency.SEK`、`currency.SGD`、`currency.THB`、`currency.TND`、`currency.TRY`、`currency.TWD`、`currency.USD`、`currency.USDT`、`currency.VES`、`currency.VND`、`currency.ZAR`
- label（1） `label.style_text_outline`
- plot（4） `plot.style_area`、`plot.style_areabr`、`plot.style_stepline_diamond`、`plot.style_steplinebr`
- scale（3） `scale.left`、`scale.none`、`scale.right`
- syminfo（8） `syminfo.prefix`、`syminfo.ticker`、`syminfo.basecurrency`、`syminfo.country`、`syminfo.current_contract`、`syminfo.description`、`syminfo.expiration_date`、`syminfo.volumetype`
- text（2） `text.wrap_auto`、`text.wrap_none`

现有 TradingView 参考数据重跑通过 28 项。新增 TradingView 通过证据 0 项，旧有证据中本轮未通过 0 项。

## 测试与构建

| 执行项 | 当前源码证据 |
| --- | --- |
| Python 审计工具 | 18 项通过，0 项失败。报告以不同 Python 哈希种子重生，逐字节一致。 |
| Linux Compose UI | 全量中含图表回归。追加复跑 28 项通过，覆盖并行工作器、双击绘图与最大化及快速切页。 |
| Tradovate、Rithmic 和 Broker API | Broker API 36 项、Tradovate 364 项、Rithmic 190 项通过。包含新到期日映射和既有重连回归。 |
| Android 基础版 / GeckoView 版 | Android SDK 37.2 与 Build Tools 36.0.0 下，`assembleStandardDebug`、`assembleGeckoDebug` 均通过。两个 APK 的 ZIP 完整性和调试签名均已校验。手机真机测试待执行。 |
| Windows CI、打包与真机 | 未执行。本阶段使用 Linux 工作区，本次改动尚未推送。 |
| macOS 构建及 iOS 编译 | 未执行。当前没有 macOS、Xcode 或对应 runner。 |
| TradingView | Math 采用仓库已保存的实际 Pine Logs，并在当前提交重跑。缺少真实 TA Logs 的对照项明确跳过。 |

Android 首次构建无法解析未登记的 SDK 37.2，也缺少 Build Tools 36.0.0。依据官方仓库描述和校验值补齐本地 SDK 后，重新执行两个 Debug 变体。基础版 SHA-256 为 `3e1d4a7d741a01cd48d2495358fb95ee893bc5ca93078b6ed76256a8b3b241ee`，GeckoView 版为 `b62f83fb4ba8b47af103932d0fdf3b1f68e1d696eb30ff445d626befb9a75f5a`。

本地资金账户或手机登录未作为该阶段测试依据。基线、历次失败和最终产物的哈希均保留在验证收据或原始记录中。[最终收据](evidence.json) · [逐条差分](phase3b-difference-ledger.csv)

## 剩余问题与后续

最终仍有 26 条绑定差异、68 条待复核、33 条缺数据及 8 条缺证据。新分类中记录的编译、运行与探针缺陷分别为 0、0 和 0。八项注解和 `once` 保留未验证。

剩余绑定差异主要是手册没有可验证缺省结果的 Table 单元格 setter、`array.insert/slice`、`fill` 以及 `timeframe.change`。保留原义并列出逐重载诊断。未闭合的类型差异还包括动态 `math.random(seed=…)`、完整限定符传播和某些复合引用。

外部限制仍包括汇率、财报、经济及分拆数据，独立的主图左右价格轴，以及 Pine Editor/发布的注解元数据。跨周期和盘中数据验证根据实际券商能力开展。当前未测的功能保留其原分类或缺失证据记录。

本地验收通过。相同证据生成一致报告，所有既有 JVM 用例没有新增失败，缺失的 TradingView 参考数据单独记录。原生注册率与不支持条目数量达到工程目标，本地完整验证 147 项、待复核 68 条及未验证 9 项仍留有差距。

Phase 3C 建议优先处理限定符传播、泛型和引用对象语义，再实现官方 `once` 的收线提交与盘中回滚。[Phase 3C 待办](phase3c-backlog.md)
