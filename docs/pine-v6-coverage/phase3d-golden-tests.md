# Phase 3D 平台对照与市场存档复跑

## 生成 TA 脚本

```bash
./gradlew :composeApp:pineTaGolden --args='export build/pine-ta-golden'
```

`manifest.json` 记录四个 Pine v6 文件的 SHA-256、69 项 API 的输出表达式和每条官方重载对应的列。113 个输出列包括元组成员与适用的可选参数调用。

| 文件 | 行情和测试输入 |
| --- | --- |
| `ta69-chart.pine` | 当前图表周期，周期性注入 `na`，支持记录未收线更新 |
| `ta69-chart-clean.pine` | 当前图表周期，直接使用可用的行情源值，支持记录未收线更新 |
| `ta69-request-weekly.pine` | 在日线图请求 `1W`，周期性注入 `na` |
| `ta69-request-weekly-clean.pine` | 在日线图请求 `1W`，直接使用可用的行情源值 |

## 捕获 TradingView 参考数据

1. 使用标准 K 线和成交量为整数的品种，例如 CME 期货。记录交易所、精确品种代码、连续或当月合约、常规或电子盘、图表周期、价格调整设置以及捕获时间。每个文件保留对应的脚本哈希。
2. 在 Pine Editor 粘贴一个导出脚本并添加到图表。周线版本使用日线图。直接图表版本可先使用日线，也可用 1 分钟图捕获盘中更新。四个版本分别保留各自的完整 Pine Logs。
3. 对直接图表版本需要盘中对照时，勾选 `Include open-bar updates`，等待同一根柱至少两次 `U` 记录、该柱的 `C` 收线记录与下一柱的更新。收线前后均留在同一图表和脚本执行会话。
4. 从 Pine Logs 导出或完整复制日志 CSV。每个文件保留 `UTTA1` 原文，从 `bar_index` 0 开始，至少有 60 根连续的已收线样本。保留同一 `bar_index` 的所有 `U` 记录、`na` 输出和时间列。独立导出每个脚本和周期，核对文件 SHA-256。图表通用导出缺少脚本所需的逐 tick 日志字段。[TradingView 的 Pine Logs 说明](https://www.tradingview.com/pine-script-docs/writing/debugging/#pine-logs)

以图表分钟数运行比较。不同图表周期的文件分开执行。

```bash
./gradlew :composeApp:pineTaGolden --args='compare 1440 build/captures/ta69-chart.csv build/captures/ta69-request-weekly.csv'
./gradlew :composeApp:pineTaGolden --args='compare 1 build/captures/ta69-chart-live.csv'
```

需要将实际平台结果写回兼容性矩阵时，用现有证据审计重新捕获。`UNITRADING_TA_TRADINGVIEW_LOG` 支持以操作系统路径分隔符分开的多个文件，Windows 为分号，Linux 和 macOS 为冒号。同一次审计的直接图表文件使用相同周期。

```bash
UNITRADING_TA_CHART_MINUTES=1440 \
UNITRADING_TA_TRADINGVIEW_LOG=build/captures/ta69-chart.csv \
python3 scripts/pine-v6-coverage.py run build/pine-v6-audit-with-tv
python3 scripts/pine-v6-coverage.py report build/pine-v6-audit-with-tv docs/pine-v6-coverage
```

比较器用原始日志中的 OHLCV 重建相同历史，逐柱核对输出，包括预热期的 `na`。盘中还会比较增量更新和独立重算。缺列、时间逆序、样本不足、数值不一致或某输出列完全没有有限值都会显式失败。没有 CSV 时，JVM 平台用例跳过，证据记录为 `no_reference`。

## 复用 3C-Final 的平台脚本

```bash
PYTHONPATH=scripts python3 -m pine_coverage.phase3d prepare-platform \
  "$HOME/Downloads/UniTrading-Pine-v6-Phase3C-Final-Evidence.zip" build/pine-platform
./gradlew :composeApp:pineV6Coverage --args='build/pine-platform/plan.json build/pine-platform-local'
```

`prepare-platform` 比较存档和各脚本哈希，恢复 `parameters/` 下的 81 份和 `intrabar/` 下的 14 份原始脚本。参数省略以 `phase3d-binding-trace.csv` 的原始用例 ID 配对显式调用。捕获平台证据时对每一对保存脚本、编译诊断、日志和绘图或表格截图。盘中对象要捕获连续两个以上实际更新、收线及下一柱，保留共享对象和字段分支的输出。一次历史加载只能记录本地编译和运行行为。

## 复跑真实市场存档

```bash
UNITRADING_PINE_CME_ARCHIVE="$HOME/Downloads/UniTrading-1.9.1-Pine-63b6fcd-Windows-x64-Portable.zip" \
  ./gradlew :composeApp:desktopTest --tests '*PineCmeArchiveTest'
```

测试用应用现有 IQFeed 存档解码器读取 ES、MES、NQ 和 MNQ 的分钟线与 MES 日线。JUnit XML 记录使用的文件成员哈希。完整审计在收据中记录整个输入 ZIP 的 SHA-256。输入未提供时，这两项用例跳过。券商重连夹具单独运行，结果只代表本地场景。
