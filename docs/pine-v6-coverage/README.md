# Pine v6 Semantic Conformance

本目录记录完整的 Pine v6 官方范围。`reference.json` 保存版本、官方模块地址、源模块 SHA-256、提取时间和声明内容哈希。同名函数、方法、变量与常量按分类独立计数。策略条目保留在全手册统计中，指标口径单列。[TradingView Pine v6 Reference Manual](https://www.tradingview.com/pine-script-reference/v6/)

| 文件 | 内容 |
| --- | --- |
| [PR #58 的 117 条失败用例复测](pr58-117.md) | 原始计划、修正参数、模拟外部数据的逐项对照及复现步骤 |
| [summary.md](summary.md) | 覆盖率、命名空间与实际测试结果 |
| [matrix.csv](matrix.csv) | 每个 API 的五个独立验证维度以及综合分类 |
| [overloads.csv](overloads.csv) | 逐重载标识、原生候选、位置与必选差异、可省略项、类型及返回值证据 |
| [probe-results.csv](probe-results.csv) | 每个探针的状态、实测类型、完整用例与源码的独立哈希、诊断 |
| [differences.csv](differences.csv) | 实现差异、探针问题、外部数据缺口与待查条目 |
| [registry.json](registry.json) | 从实际编译器注册表提取的原生绑定形状与稳定标识 |
| [evidence.json](evidence.json) | 源码、测试、探针、参考数据和环境的证据清单 |
| [plan.json](plan.json) | 每个探针的源码、有效对照及预期结果 |
| [phase3a-report.md](phase3a-report.md) | Phase 3A 历史报告和原始基线 |
| [phase3b-report.md](phase3b-report.md) | Phase 3B 实测、覆盖率差分与剩余限制 |
| [phase3b-difference-ledger.csv](phase3b-difference-ledger.csv) | 旧差异与最终结果的 ID、哈希及诊断对照 |
| [builtin-binding-conformance.md](builtin-binding-conformance.md) | 参数绑定和重载的验证范围 |
| [api-completeness.md](api-completeness.md) | 新增能力和市场数据来源 |
| [probe-conformance.md](probe-conformance.md) | 探针设计及证据分类 |
| [phase3c-backlog.md](phase3c-backlog.md) | Phase 3B 报告交接时的历史待办 |
| [phase3c-report.md](phase3c-report.md) | 本地验收、分阶段提交和剩余限制 |
| [phase3c-final-report.md](phase3c-final-report.md) | 时序及引用闭包复核、最终证据及 PR 检查点 |
| [phase3c-final-binding-review.csv](phase3c-final-binding-review.csv) | 24 条参数绑定差异与 56 条待复核用例的逐项判断 |
| [platform-probes.md](platform-probes.md) | 可独立运行的 Pine Editor 省略行为对照脚本 |
| [phase3c-difference-ledger.csv](phase3c-difference-ledger.csv) | 3B 剩余差异、9 项待验证条目及 677 个历史修复用例 |
| [type-system-conformance.md](type-system-conformance.md) | 类型限定符和参数约束 |
| [language-conformance.md](language-conformance.md) | 语言、作用域和函数回归 |
| [reference-semantics.md](reference-semantics.md) | UDT、集合及对象浅复制 |
| [runtime-conformance.md](runtime-conformance.md) | 实时回滚、并发运行与券商补柱 |
| [library-conformance.md](library-conformance.md) | 版本、导出和全局变量限制 |
| [phase3d-backlog.md](phase3d-backlog.md) | 后续 TA、MTF、市场上下文和残余差异清单 |
| [phase3d-report.md](phase3d-report.md) | TA 数值、MTF 状态及市场数据验收 |
| [phase3d-ta-declarations.csv](phase3d-ta-declarations.csv) | 84 条官方 TA 声明与本地参考列、执行结果的对应关系 |
| [phase3d-platform-scripts.csv](phase3d-platform-scripts.csv) | 95 份原始平台脚本的哈希、本地结果及 TradingView 状态 |
| [phase3d-binding-trace.csv](phase3d-binding-trace.csv) | 24 条绑定差异和 56 条待复核记录的逐项对照 |
| [phase3d-golden-tests.md](phase3d-golden-tests.md) | TA CSV 捕获、平台对照脚本和 CME 存档复跑 |
| [phase3e-backlog.md](phase3e-backlog.md) | 后续平台、券商和长时运行的验收清单 |
| [phase3e-report.md](phase3e-report.md) | 最终源码、缺陷修复、测试与覆盖率 |
| [phase3-final-report.md](phase3-final-report.md) | Phase 3 总验收与发布条件 |
| [production-validation.md](production-validation.md) | 回放、真实指标、CME、券商和 Footprint 证据 |
| [performance-baseline.md](performance-baseline.md) | 固定数据的性能与检查点测量 |
| [tradingview-conformance.md](tradingview-conformance.md) | 真实 Pine Logs 捕获及证据状态 |
| [platform-validation.md](platform-validation.md) | 各操作系统的构建和设备验收 |
| [known-limitations.md](known-limitations.md) | 当前可验证的兼容性范围 |
| [phase3e-difference-ledger.csv](phase3e-difference-ledger.csv) | 用稳定 ID 跟踪 Phase 3D 的剩余差异 |
| [phase4-backlog.md](phase4-backlog.md) | 后续平台、数据和长时验证顺序 |

## 判定口径

- `registered` 记录实际表项。关键字、运算符和注解归语法层。同一官方重载按一个原生候选检查形参名称、位置、必选项及接收者。候选差异逐条保存。
- `compilable` 和 `executable` 只看正向探针。负向探针先验证有效对照，再核对目标行的拒绝。`runtime.error()` 的指定异常可以成为执行通过和行为通过的证据。
- `behavior_verified` 要求有数值、对象状态或异常断言，也可记录经过归属的独立回归样本。`tradingview_verified` 只代表实际通过的参考样本。
- 每条可归属的 TA 声明还记录 `local_numeric_status`、输出列和本地测试。数值通过只提供行为证据。完整本地等级仍要求各重载的签名、类型、拒绝及边界满足相应标准。
- `local_full` 要求每个官方声明都通过已生成的正向编译、运行和行为断言。可检查的类型、返回值、接收者和可省略项要有证据。有默认参数的声明还需要默认值行为断言。`local_smoke` 表示已有正向运行证据。已确认或已声明的限制记为 `partial`，其余按证据分别记为 `unverified` 或 `unsupported`。
- 官方模块提供必选和可省略的机器字段。`observed_omissions` 记录实际验证可省略的参数，`observed_defaults` 记录已验证的默认值。复杂泛型与不完整的官方类型合约仍可能需要专门探针。
- 合成行情仅用于本地执行。缺少券商数据、无效探针与预期异常有各自分类。对照不足的诊断保留为 `needs_review`。

## 重新运行与生成

从干净的源码提交运行。需要 Python 3.10+、Gradle 配置所需的 JDK 21 和 Android SDK，以及桌面 Compose 测试需要的显示环境。

```bash
python3 -m unittest discover -s scripts -p test_pine_coverage.py -v
python3 scripts/pine-v6-coverage.py run build/pine-v6-audit
python3 scripts/pine-v6-coverage.py report build/pine-v6-audit docs/pine-v6-coverage
```

`run` 要求一个新的输出路径。它会复跑测试并产生独立的 JUnit XML、探针计划及 JVM 结果。`report` 复核已提交的源码、测试和工具指纹以及结果文件哈希。以同一份证据重复生成的报告字节一致。仅提交生成报告时，仍可使用内容完全一致的被测源码证据。

Math 从仓库内现有的 TradingView Pine Logs 读取参考数据。每列都要有至少一个有限值，JVM 用例通过后才计该 API 的参考样本通过。TA 对照需要真实的 TradingView CSV。未提供 TA 参考时，JVM 参考测试跳过，矩阵记录 `no_reference`。[TA 参考捕获及复跑](phase3d-golden-tests.md)

## 复核官方快照

```bash
mkdir -p build/pine-v6-reference
curl -fL https://static.tradingview.com/static/bundles/11967.d7098e74d419784b9397.js -o build/pine-v6-reference/reference.js
for asset in en.41280.071aea14315cb3dea680.js en.67754.33ad39a47727e87feeb3.js \
  en.66605.5fe19dfae863c7f72cf9.js en.77164.d7112bd48ab7709da68f.js; do
  curl -fL "https://static.tradingview.com/static/bundles/$asset" -o "build/pine-v6-reference/$asset" || break
done
node scripts/extract-pine-v6-reference.mjs build/pine-v6-reference/reference.js build/pine-v6-reference/reference.json 2026-12-09T08:49:54.192Z
cmp build/pine-v6-reference/reference.json docs/pine-v6-coverage/reference.json
```

提取器只接受固定哈希的官方模块。声明标识根据分类、名称和签名事实生成，保留官方重复声明的区分编号。一元及二元运算符按各自的语法生成证据。文档中的重载排序变化可以沿用原标识。

英文说明用于核对可省略项和可直接解析的默认值。返回类型由独立声明决定，例如 `math.round()` 的带精度版本保留精度参数。四个最高、最低系列接口的一参数调用在手册备注中有独立说明，纳入逐重载统计。

## 复现 Phase 3C 差分

使用 `63b6fcd98e4501882ac96c5d2b38921629f176cc` 的独立检出运行审计，保留 `report` 生成的完整目录。再针对本阶段被测源码运行审计，并把两个报告作为以下命令的输入。

```bash
PYTHONPATH=scripts python3 -m pine_coverage.phase3c \
  ../phase3c-base/build/pine-v6-report docs/pine-v6-coverage \
  --history docs/pine-v6-coverage/phase3b-difference-ledger.csv \
  --ledger docs/pine-v6-coverage/phase3c-difference-ledger.csv
```

`phase3c-difference-ledger.csv` 通过稳定的 API、重载和用例 ID 关联前后证据，保留两个版本的用例和源码指纹。历史用例仍须有实际重跑结果。平台不可观察的注解证据与文档未明确的省略行为有单独归因。

## 复现 Phase 3B 差分

在 PR #36 基线 `002514fec1c090b4c28408765c57877104ef91bb` 的独立检出中，先执行该提交的 `run` 和 `report`。请保留基线执行目录内原始 `plan.json`。回到 Phase 3B 检出，从本阶段的最新证据生成当前报告，再关联两个报告。

```bash
PYTHONPATH=scripts python3 -m pine_coverage.phase3b \
  ../phase3a-baseline/build/pine-v6-report \
  ../phase3a-baseline/build/pine-v6-audit/plan.json \
  docs/pine-v6-coverage \
  --base-sha 002514fec1c090b4c28408765c57877104ef91bb
```

`--stage` 可依次传入阶段名、阶段报告目录及该次探针计划。差分脚本以完全相同的官方 API 和重载标识进行比较，并保存原始及最终证据摘要。

## 复现 Phase 2 对照

在基线提交的独立检出中执行原有 Phase 2 脚本，再将其矩阵和 JUnit 目录作为 Phase 3A 报告的对照输入。

```bash
# 在 8138f7ca08ccf6397a1e9d952dce9bb9c2a25c20 的检出中执行
mkdir -p build/pine-v6-baseline
python3 scripts/pine-v6-coverage.py plan build/pine-v6-baseline/plan.json
./gradlew :composeApp:desktopTest --tests '*Pine*' \
  --tests com.unitrading.ui.IndicatorPickerUiTest --tests com.unitrading.app.IndicatorSettingsTest
./gradlew :composeApp:pineV6Coverage --args='build/pine-v6-baseline/plan.json build/pine-v6-baseline/evidence'
python3 scripts/pine-v6-coverage.py report build/pine-v6-baseline/plan.json build/pine-v6-baseline/evidence \
  composeApp/build/test-results/desktopTest build/pine-v6-baseline/report
```

回到 Phase 3A 将上一步的报告、测试目录和 SHA 同时传给 `report`。它会检查两版 API 范围一致并生成历史 75 项的对照。

```bash
python3 scripts/pine-v6-coverage.py report build/pine-v6-audit docs/pine-v6-coverage \
  --baseline ../phase2-baseline/build/pine-v6-baseline/report \
  --baseline-junit ../phase2-baseline/composeApp/build/test-results/desktopTest \
  --baseline-sha 8138f7ca08ccf6397a1e9d952dce9bb9c2a25c20
```

保留初次基线结果后重跑时，可同时传入 `--baseline-initial-junit`，记录初次实际结果及失败用例。
