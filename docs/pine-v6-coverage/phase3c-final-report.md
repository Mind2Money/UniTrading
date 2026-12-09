# Phase 3C-Final 引用闭包验收

以 Phase 3B 报告基线 `63b6fcd98e4501882ac96c5d2b38921629f176cc` 为祖先，保留 Phase 3C 源码 `aa1a2c9cfd912c2a74821f6b1a15b426ce7050f2` 和原报告 `753b4dd1e353d17d12d1351ffcde51adc523c855`。本轮最终被测源码为 `87792d5baf7c5563d678468d564a7f62e1ac123b`。验收包清单绑定报告提交及远程检查收据。

## 修复及回归

- 首次在未收线柱创建的多层 UDT 与浅复制对象能恢复同一组共享 Array、Map、Matrix。普通字段使用构造或确认基线，标记字段延续到同一根柱的后续 tick。回滚后再分配的对象拥有独立身份。
- 验证了合法集合保留坐标对象及满足字段规则的 UDT，并验证 `footprint`、`volume_row` 的集合类型和空容器。两个新 UDT 通过 `varip` 字段形成双向循环，收线及下一根柱复查了同一组身份和累计数。包含绘图引用的 UDT 集合收到类型诊断。独立 `varip` UDT 仍采用独立声明的规则。
- 条件作用域跳过 tick 时保留前次 `varip` 更新。盘中切片仍指向原数组。共同保留源数组时可以恢复多个切片的结构编辑。
- 历史初始化的两种保留集合会从第一个未收线柱开始记录新元素的构造引用。复查了普通容器回滚、收线提交及下一根 K 线累积。嵌套切片跨 tick 保留中间视图的边界及原数组的内容。
- 两个独立保留的切片共享普通源数组且改变长度时，给出明确的兼容性诊断。复杂盘中普通子对象在首次保留前的突变、绘图存续及多视图编辑的 TradingView 逐 tick 对照列入后续清单。

11 个新用例均有修复前失败与修复后通过的配对 JUnit。回归参考官方文档对盘中数据、对象身份、类型递归和集合元素的约束。[Variable Declarations](https://www.tradingview.com/pine-script-docs/language/variable-declarations/) · [Type System](https://www.tradingview.com/pine-script-docs/language/type-system/) · [Objects](https://www.tradingview.com/pine-script-docs/language/objects/) · [Execution Model](https://www.tradingview.com/pine-script-docs/language/execution-model/)

## 本地验收

| 检查 | 结果 |
| --- | --- |
| 全量 Pine JVM | 417 通过，0 失败，1 跳过 |
| Python 审计 | 19 通过 |
| Phase 3B 历史差异 | 677 个用例复跑通过且 ID 全部配对 |
| 内置指标 | 68 个通过，65 个验证了非默认参数 |
| 盘中回滚、Workers、Library、基础 MTF、Replay、图表切页 | 对应 JVM 测试通过 |
| Tradovate 与 Rithmic 重连 | 两组本地夹具通过 |
| 72 根 K 线、24 种随机分批 | 差分回归通过 |
| Android Standard 和 GeckoView | Debug 本地产物构建及归档校验通过 |

API 探针 6090 项通过，179 项失败，64 项跳过。原有差异保留在逐项矩阵。TA TradingView 数值对照因缺少参考数据保留跳过。Math 继续使用已校验的 TradingView 数值样本。

## 参数绑定及平台对照

指标 Registry 保持 1,073 项。参考文件与 Phase 3C 基线逐字节一致。参数绑定差异 24 条，待复核 56 条。

| 指标审计 | Phase 3C 原报告 | Phase 3C-Final |
| --- | ---: | ---: |
| 原生注册 | 974 | 974 |
| 可编译 | 1005 | 1005 |
| 可执行 | 1016 | 1016 |
| 本地行为已验证 | 333 | 333 |
| TradingView 已对照 | 28 | 28 |
| local_full | 150 | 150 |
| local_smoke | 771 | 771 |
| partial | 95 | 95 |
| unverified | 8 | 8 |
| unsupported | 49 | 49 |

| 复核分类 | 数量 |
| --- | ---: |
| API 参数契约缺少 TradingView 对照 | 66 |
| API 明确可选但默认行为缺少 TradingView 对照 | 8 |
| MTF 参数默认行为缺少 TradingView 对照 | 2 |
| 探针无法区分省略参数 | 4 |

表格背景的全参数对照发现 Pine 的 `color.blue` 色值与手册有差异。常量和已使用该默认色的绘图路径现在使用 `#2196F3`。函数与方法两种 setter 形式以及默认 `plot` 色值均由回归断言。[TradingView 颜色常量](https://www.tradingview.com/pine-script-docs/visuals/colors/#constant-colors)

逐项复核表关联官方说明、用例及原始诊断。生成了 81 个 Pine Editor 脚本，其中 24 个显式对照通过本地编译及运行，20 个核对了逻辑或单元格属性。平台结果保持待验证。八项编辑器注解继续保留平台证据限制。 [逐项复核表](phase3c-final-binding-review.csv) · [对照脚本](platform-probes.md)

## PR 检查点与交接

Phase 3A、3B、3C 提交保留在原始祖先链。本报告对应本地验证时间点。最终 PR HEAD、推送结果及 CI 状态以验收包中的远程收据为准。Windows runner 测试与真机验证分别记录。

本地具备 Phase 3D 交接条件。PR 检查点的状态另行核对。本轮交付停在 Phase 3C-Final。 [Phase 3D 验收清单](phase3d-backlog.md)
