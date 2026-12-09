# Pine v6 Semantic Conformance Phase 3A

## 基线与验证版本

- PR #36 基线 `8138f7ca08ccf6397a1e9d952dce9bb9c2a25c20`。以该版本实际重跑 Phase 2 探针与测试生成对照矩阵。
- Phase 3A 最终被测源码 `495410ee9dda27e3a248dfa0076670895dd9cd48`。本报告由随后提交的生成文件承载。
- Phase 2 重生成矩阵 SHA-256 `01e76ec00790fc571ddb90b662639610a26ba407de3ffc9a5aff8d1a448680a8`。
- JVM 基线 357 通过、0 失败、1 跳过。Phase 3A 362 通过、0 失败、1 跳过。
- 基线首次运行 356 通过、1 失败、1 跳过。
- 首次基线失败的用例 `com.unitrading.ui.TabletWorkspaceTabsUiTest#returningToAPineTabKeepsItsCandlesAndRealtimeStateDuringAFeedRefresh`。
- Python 审计工具测试 16 通过、0 失败、0 跳过。
- JVM 环境 Linux amd64，Java 21.0.13.1。
- 相对于重跑基线，新增 JVM 失败 0 项。

## 审计规则与覆盖率

- 保留官方分类和完整分母。重载使用内容标识。方法接收者由实际解析器记录，函数与方法分别比较。
- 逐原生签名记录形参、可省略项、位置、参数名及接收者。探针核对编译器返回的类型和限定符。
- 对有明确默认值的代表性形参记录行为断言。手册数据仅列出可省略项时，保留默认值待验证状态。
- 同时读取官方英文说明核对可省略项。四个最高、最低系列接口的一参数声明来自手册备注，分别有独立标识。
- 正向运行、受控拒绝、参数边界与对象状态断言分别记录。正常的预期异常计入通过。
- 注册、编译、执行、行为证据和 TradingView 对照单独报告。只有指定重载完整通过必要检查且有行为断言才计本地完整。
- Math Golden 仅覆盖已有参考样本。TA 在缺少参考输入时显式跳过。可核验的哈希与证据见 [evidence.json](evidence.json)。

| 指标范围 | Phase 2 重跑 | Phase 3A |
| --- | ---: | ---: |
| items | 1073 | 1073 |
| declarations | 1357 | 1361 |
| registered | 896 | 896 |
| local_full | 80 | 22 |
| local_smoke | 698 | 625 |
| partial | 93 | 286 |
| unverified | 75 | 13 |
| unsupported | 127 | 127 |

统计变化同时反映探针修复和证据分级。两版完整验证的门槛在上文列出。

## 确认差异与 Phase 3B 待办

优先处理有有效正向对照的拒绝错误、遗漏的类型校验和独立断言失败。逐探针包含可回找的声明标识、实测类型和诊断。

| 命名空间 | 已确认差异探针数 | 首批可复现接口 |
| --- | ---: | --- |
| table | 7 | `table.cell_set_text_formatting`（function，minimum_named）、`table.set_bgcolor`（function，minimum_named）、`table.set_border_color`（function，minimum_named）、`table.set_border_width`（function，minimum_named）、`table.set_frame_color`（function，minimum_named） |
| matrix | 67 | `matrix.add_col`（function，wrong_argument_type）、`matrix.add_row`（function，wrong_argument_type）、`matrix.avg`（function，wrong_argument_type）、`matrix.col`（function，wrong_argument_type）、`matrix.columns`（function，wrong_argument_type） |
| map | 10 | `map.clear`（function，wrong_argument_type）、`map.contains`（function，wrong_argument_type）、`map.copy`（function，wrong_argument_type）、`map.get`（function，wrong_argument_type）、`map.keys`（function，wrong_argument_type） |
| line | 33 | `line.new`（constructor，wrong_argument_type）、`line.copy`（function，wrong_argument_type）、`line.delete`（function，wrong_argument_type）、`line.get_price`（function，wrong_argument_type）、`line.get_x1`（function，wrong_argument_type） |
| label | 32 | `label.new`（constructor，wrong_argument_type）、`label.copy`（function，wrong_argument_type）、`label.delete`（function，wrong_argument_type）、`label.get_text`（function，wrong_argument_type）、`label.get_x`（function，wrong_argument_type） |
| box | 44 | `box.new`（constructor，wrong_argument_type）、`box.copy`（function，wrong_argument_type）、`box.delete`（function，wrong_argument_type）、`box.get_bottom`（function，wrong_argument_type）、`box.get_left`（function，wrong_argument_type） |
| (global) | 9 | `barcolor`（function，wrong_argument_type）、`bgcolor`（function，wrong_argument_type）、`hline`（function，wrong_qualifier）、`timestamp`（function，arity_below_min） |
| request | 1 | `request.splits`（function，wrong_argument_type） |
| str | 2 | `str.tostring`（function，wrong_argument_type） |

实施时可从 [differences.csv](differences.csv) 筛选 `compiler_defect` / `runtime_defect`，再按 `case_id` 查看 [probe-results.csv](probe-results.csv) 和生成的 `plan.json`。先修复并通过该重载用例，再重新运行 Pine 回归。

## 探针缺陷与待复核证据

类型不匹配、无效正向对照和无法归因的诊断留在差异清单。以下数量以探针计。

| 分类 | 探针数量 |
| --- | ---: |
| probe_defect | 472 |
| missing_data | 27 |
| needs_review | 270 |
| binding_shape_gap | 64 |

绑定差异以上述官方重载为单位，其他行按差异记录计数。

| 探针类型 | 待修正或复测的示例 |
| --- | --- |
| `all_named` | `label.new`（constructor）、`line.new`（constructor）、`polyline.new`（constructor） |
| `all_positional` | `label.new`（constructor）、`line.new`（constructor）、`polyline.new`（constructor） |
| `arity_above_max` | `chart.point.now`（constructor）、`array.get`（function）、`array.insert`（function） |
| `arity_below_min` | `array.insert`（function）、`array.slice`（function）、`box`（function） |
| `minimum_named` | `box.set_extend`（function）、`box.set_xloc`（function）、`fixnan`（function） |
| `minimum_positional` | `box.set_extend`（function）、`box.set_xloc`（function）、`fixnan`（function） |
| `unknown_named` | `chart.point.now`（constructor）、`array.insert`（function）、`array.slice`（function） |
| `wrong_argument_type` | `array.abs`（function）、`array.avg`（function）、`array.binary_search`（function） |
| `wrong_qualifier` | `input.price`（function）、`input.time`（function） |
| `wrong_receiver` | `array.insert`（method）、`array.slice`（method）、`box.set_text_formatting`（method） |

## Phase 2 历史未验证条目

Phase 2 已提交矩阵共 75 项，实际重跑仍有 75 项。实现差异 6 项，已获得有效运行证据 23 项，探针问题 36 项，缺乏验证证据 8 项，需最小化复现 1 项，预期异常已识别 1 项。

| 分类 | API | 重跑基线 | Phase 3A 状态 | 实测证据 |
| --- | --- | --- | --- | --- |
| 缺乏验证证据 | `@description`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@enum`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@field`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@function`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@param`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@returns`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@type`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 缺乏验证证据 | `@variable`（annotation） | unverified | unverified | 编译 not_verified，执行 not_verified，0 个探针 |
| 已获得有效运行证据 | `linefill.new`（constructor） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `array.binary_search`（function） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 探针问题 | `array.binary_search_leftmost`（function） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 探针问题 | `array.binary_search_rightmost`（function） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 探针问题 | `array.fill`（function） | unverified | local_smoke | 编译 passed，执行 passed，10 个探针 |
| 探针问题 | `array.includes`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `array.indexof`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `array.lastindexof`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `array.push`（function） | unverified | local_full | 编译 passed，执行 passed，8 个探针 |
| 探针问题 | `array.set`（function） | unverified | local_full | 编译 passed，执行 passed，7 个探针 |
| 探针问题 | `array.sort`（function） | unverified | local_smoke | 编译 passed，执行 passed，16 个探针 |
| 探针问题 | `array.sort_indices`（function） | unverified | local_smoke | 编译 passed，执行 passed，16 个探针 |
| 探针问题 | `array.unshift`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `box`（function） | unverified | unverified | 编译 failed，执行 not_verified，6 个探针 |
| 探针问题 | `input.enum`（function） | unverified | unverified | 编译 not_verified，执行 not_verified，16 个探针 |
| 探针问题 | `label`（function） | unverified | unverified | 编译 failed，执行 not_verified，6 个探针 |
| 已获得有效运行证据 | `library`（function） | unverified | local_smoke | 编译 passed，执行 passed，1 个探针 |
| 探针问题 | `line`（function） | unverified | unverified | 编译 failed，执行 not_verified，6 个探针 |
| 已获得有效运行证据 | `linefill`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 实现差异 | `map.put`（function） | unverified | partial | 编译 passed，执行 passed，8 个探针 |
| 实现差异 | `matrix.add_col`（function） | unverified | partial | 编译 passed，执行 passed，10 个探针 |
| 实现差异 | `matrix.add_row`（function） | unverified | partial | 编译 passed，执行 passed，10 个探针 |
| 实现差异 | `matrix.fill`（function） | unverified | partial | 编译 passed，执行 passed，12 个探针 |
| 实现差异 | `matrix.set`（function） | unverified | partial | 编译 passed，执行 passed，8 个探针 |
| 实现差异 | `matrix.sort`（function） | unverified | partial | 编译 passed，执行 passed，19 个探针 |
| 探针问题 | `nz`（function） | unverified | local_smoke | 编译 passed，执行 passed，42 个探针 |
| 预期异常已识别 | `runtime.error`（function） | unverified | local_full | 编译 passed，执行 passed，5 个探针 |
| 已获得有效运行证据 | `table.delete`（function） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 已获得有效运行证据 | `as`（keyword） | unverified | local_full | 编译 passed，执行 passed，1 个探针 |
| 已获得有效运行证据 | `export`（keyword） | unverified | local_full | 编译 passed，执行 passed，1 个探针 |
| 已获得有效运行证据 | `import`（keyword） | unverified | local_full | 编译 passed，执行 passed，1 个探针 |
| 需最小化复现 | `once`（keyword） | unverified | unverified | 编译 failed，执行 not_verified，1 个探针 |
| 已获得有效运行证据 | `array.binary_search`（method） | unverified | local_smoke | 编译 passed，执行 passed，14 个探针 |
| 已获得有效运行证据 | `array.binary_search_leftmost`（method） | unverified | local_smoke | 编译 passed，执行 passed，14 个探针 |
| 已获得有效运行证据 | `array.binary_search_rightmost`（method） | unverified | local_smoke | 编译 passed，执行 passed，14 个探针 |
| 已获得有效运行证据 | `array.fill`（method） | unverified | local_smoke | 编译 passed，执行 passed，10 个探针 |
| 已获得有效运行证据 | `array.includes`（method） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 已获得有效运行证据 | `array.indexof`（method） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 探针问题 | `array.insert`（method） | unverified | partial | 编译 mixed，执行 passed，8 个探针 |
| 已获得有效运行证据 | `array.lastindexof`（method） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 已获得有效运行证据 | `array.push`（method） | unverified | local_full | 编译 passed，执行 passed，8 个探针 |
| 已获得有效运行证据 | `array.set`（method） | unverified | local_full | 编译 passed，执行 passed，8 个探针 |
| 探针问题 | `array.slice`（method） | unverified | partial | 编译 mixed，执行 passed，8 个探针 |
| 探针问题 | `array.sort`（method） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 探针问题 | `array.sort_indices`（method） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 已获得有效运行证据 | `array.unshift`（method） | unverified | local_smoke | 编译 passed，执行 passed，6 个探针 |
| 已获得有效运行证据 | `map.put`（method） | unverified | local_full | 编译 passed，执行 passed，8 个探针 |
| 已获得有效运行证据 | `matrix.add_col`（method） | unverified | local_smoke | 编译 passed，执行 passed，8 个探针 |
| 已获得有效运行证据 | `matrix.add_row`（method） | unverified | local_smoke | 编译 passed，执行 passed，8 个探针 |
| 已获得有效运行证据 | `matrix.fill`（method） | unverified | local_smoke | 编译 passed，执行 passed，12 个探针 |
| 已获得有效运行证据 | `matrix.set`（method） | unverified | local_full | 编译 passed，执行 passed，9 个探针 |
| 探针问题 | `matrix.sort`（method） | unverified | local_smoke | 编译 passed，执行 passed，15 个探针 |
| 探针问题 | `table.cell_set_bgcolor`（method） | unverified | partial | 编译 mixed，执行 passed，10 个探针 |
| 探针问题 | `table.cell_set_height`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_text`（method） | unverified | partial | 编译 mixed，执行 passed，10 个探针 |
| 探针问题 | `table.cell_set_text_color`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_text_halign`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_text_size`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_text_valign`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_tooltip`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 探针问题 | `table.cell_set_width`（method） | unverified | partial | 编译 mixed，执行 passed，9 个探针 |
| 已获得有效运行证据 | `table.delete`（method） | unverified | local_smoke | 编译 passed，执行 passed，4 个探针 |
| 探针问题 | `table.set_bgcolor`（method） | unverified | partial | 编译 mixed，执行 passed，6 个探针 |
| 探针问题 | `table.set_border_color`（method） | unverified | partial | 编译 mixed，执行 passed，6 个探针 |
| 探针问题 | `table.set_border_width`（method） | unverified | partial | 编译 mixed，执行 passed，6 个探针 |
| 探针问题 | `table.set_frame_color`（method） | unverified | partial | 编译 mixed，执行 passed，6 个探针 |
| 探针问题 | `table.set_frame_width`（method） | unverified | partial | 编译 mixed，执行 passed，6 个探针 |
