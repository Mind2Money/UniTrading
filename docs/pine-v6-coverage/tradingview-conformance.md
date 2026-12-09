# TradingView 对照验收

本轮打开了已登录的 Pine Editor 和独立编辑器。新建指标时会要求保存或放弃现有草稿，现场保留了草稿。当前缺少四个 TA 导出脚本的编译、运行及 Pine Logs 证据。3D 证据包中的四个脚本继续使用原脚本哈希，矩阵中 TradingView TA 仍为 `no_reference`。已有 Math 固定样本继续通过。

## 最短捕获步骤

1. 先处理现有草稿，再在 Pine Editor 新建验证指标。用标准 K 线和整数成交量品种，例如 `CME_MINI:ES1!`。记录图表周期、行情会话、连续合约及调整设置。
2. 从证据包的 `golden/ta/` 顺序使用 `ta69-chart-clean.pine`、`ta69-chart.pine`、`ta69-request-weekly-clean.pine` 和 `ta69-request-weekly.pine`。每个脚本单独添加到图表，保留编译诊断或运行状态。两个 `request-weekly` 使用日线主图。
3. 在编辑器的 Pine Logs 打开完整输出，分别保存原始 `UTTA1` 数据。历史至少保留 60 根已确认柱，首条 `bar_index` 为 0。同柱测试在 1 分钟图开启 `Include open-bar updates`，保留至少两个 `U`、同柱 `C` 和下一根柱的日志。
4. 运行下列比较。请把不同的图表分钟数分开执行。真实截图、脚本哈希、日志哈希和品种配置一起保存。某个场景缺少平盘或零量输入时，该边界继续待验证。[TradingView Pine Editor](https://www.tradingview.com/support/solutions/43000763320-how-to-work-with-pine-editor/) · [Pine Logs](https://www.tradingview.com/pine-script-docs/writing/debugging/#pine-logs)

```bash
./gradlew :composeApp:pineTaGolden --args='compare 1440 build/captures/ta69-chart-clean.csv build/captures/ta69-chart.csv build/captures/ta69-request-weekly-clean.csv build/captures/ta69-request-weekly.csv'
./gradlew :composeApp:pineTaGolden --args='compare 1 build/captures/ta69-chart-live.csv'
```

`math-dynamic-seed.pine` 使用交替种子、两个独立调用点和条件调用点。用相同的方式保存 `UTMR1` 连续日志，供已确认历史柱对照。实时分支独立性有本地测试。动态 `seed` 的 TradingView 收线和未收线行为仍需平台日志。

```bash
PYTHONPATH=scripts python3 -m pine_coverage.phase3e math build/captures/math-dynamic.csv
```

95 份参数和盘中脚本依原 ID 复用。查阅 `phase3e-difference-ledger.csv` 后先运行显式对照，再单独记录省略形式。Table 和 Fill 需要截图，独立 `varip` 引用需要保留跨多次 tick 的输出。[参数和盘中脚本](phase3d-platform-scripts.csv) · [TA 原始说明](phase3d-golden-tests.md)
