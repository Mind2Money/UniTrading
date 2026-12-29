# Pine 库数值对照

用同一份 [Pine v6 脚本](../scripts/pine-library-probe.pine) 和相同的 1 分钟 OHLC，逐根比较 TradingView 与 UniTrading 的库函数输出。脚本只依赖价格和时间，成交量填零不影响计算。导出后的整理、回放和比较均在本机完成。

| 导入库 | CSV 列 | 默认计算 |
|---|---|---|
| `TradingView/ta/12` | `UT_dema2` | 双重指数均线，长度交替取 8 和 9 |
| `TradingView/ta/12` | `UT_trima` | 长度 8 的三角均线 |
| `TradingView/ta/12` | `UT_atr2` | 长度 8 的平均真实波幅 |
| `TradingView/ta/12` | `UT_er` | 长度 8 的效率比率 |
| `TradingView/RelativeValue/3` | `UT_cumulative` | 每 7 根重置一次的收盘价累计值 |
| `TradingView/ValueAtTime/2` | `UT_lookback` | 从当前 K 线开盘时间向前查找 2 分钟的收盘价 |

## 取得参考文件

1. 在 TradingView 选择普通 1 分钟 K 线，使用已收盘的数据。建议 200 根以上，桌面回放上限为 5,000 根。保留最初的预热区间。
2. 将上述脚本添加到图表，保留默认参数，移除其他同名指标。按 [TradingView 导出说明](https://www.tradingview.com/support/solutions/43000537255-how-to-export-chart-data/) 下载包含指标的 CSV。可选 Unix 秒，或包含时区偏移的 ISO 8601 时间。
3. 核对原始文件含 `time,open,high,low,close`、从 0 连续递增的 `UT_index` 和表中六列。若缺少开头数据，请重新载入图表后导出。文件过长时可保留表头与最初的 5,000 行数据。删除最初的数据或重排索引会改变递推指标的初值。

## 离线回放与比较

从仓库根目录执行，使用 Python 3.10+ 和本项目的桌面测试环境。请将示例中的路径改为实际导出文件。输出目录放在仓库外，准备步骤会拒绝覆盖已有文件。

```bash
chart=/absolute/path/to/chart.csv
work=$(mktemp -d)
python3 scripts/pine-library-compare.py prepare "$chart" "$work/bars.csv"
export UNITRADING_PINE_LIBRARY_INPUT="$work/bars.csv"
export UNITRADING_PINE_LIBRARY_OUTPUT="$work/local.csv"
./gradlew :composeApp:desktopTest --tests '*PineLibraryComparisonTest' --rerun
python3 scripts/pine-library-compare.py compare "$chart" "$work/local.csv"
```

Windows PowerShell 可用下列命令，每一步成功后再继续。

```powershell
$chart = 'C:\data\chart.csv'
$work = New-Item -ItemType Directory -Path (Join-Path $env:TEMP ([guid]::NewGuid().ToString()))
$env:UNITRADING_PINE_LIBRARY_INPUT = Join-Path $work.FullName 'bars.csv'
$env:UNITRADING_PINE_LIBRARY_OUTPUT = Join-Path $work.FullName 'local.csv'
python scripts/pine-library-compare.py prepare $chart $env:UNITRADING_PINE_LIBRARY_INPUT
.\gradlew.bat :composeApp:desktopTest --tests '*PineLibraryComparisonTest' --rerun
python scripts/pine-library-compare.py compare $chart $env:UNITRADING_PINE_LIBRARY_OUTPUT
```

## 判断结果

- 准备步骤仅提取 `time_ms,open,high,low,close`，原始参考列不会传入本地引擎。价格支持最多 9 位小数，时间为 UTC 毫秒，允许跨交易时段的缺口。
- 比较前逐行核对数量、时间戳和 OHLC。时间必须按分钟对齐且严格递增，至少有一对相邻 K 线间隔恰为一分钟。每列必须至少有一个有效参考值。
- 空单元格、`na` 和 `NaN` 代表缺值。两侧同为缺值才算匹配。预热期参与核对，任一侧单独缺值都会记为差异。
- 数值默认满足 `abs(a - b) <= max(1e-8, 1e-9 * max(abs(a), abs(b)))` 即匹配。可向 `compare` 传入 `--atol` 与 `--rtol`，记录结果时请同时注明实际阈值。
- 每列输出有限参考值个数、差异根数和首次差异的 UTC 毫秒时间及双方数值。退出码 0 表示本次数据全部匹配，1 表示存在数值差异，2 表示文件、输入对齐或参数有误。

仓库不包含 TradingView 导出样本。执行 `python3 scripts/test_pine_library_compare.py` 可用合成数据检查文件格式和比较规则。只有使用实际导出的参考文件完成比较，才能报告该品种、周期和时段的数值一致性。
