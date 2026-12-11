# 自建连续合约重建验证

基线为 `main` 上的 v1.9.2。原先的本地源码未恢复，本次以重建提交和本次测试作为审查依据。传统 Tradovate 连续图表订阅和下单合约识别异步运行，确切的事故仍需故障会话日志复现。

## TradingView 逐根对照

用本次编译的 `broker-api-desktop.jar` 与 `verification/VerifyNativeFutures.java` 核对两份用户原始 ES1! 60 分钟导出。共同范围内 3,699 根已收线柱的 14,796 个 OHLC 值全部相同。原价投影和反向从复权重建原价的误差同样为零。排除 1 根未收线柱，另有 812 根复权文件独有的早期柱。用导出首值作 EMA(20) 种子，两种模式各对照 3,698 值，最大绝对误差约 $3.64\times10^{-12}$ 点。

| 样本 | 观察到的 TradingView 边界（北京时间） | 样本复权差值 |
| --- | --- | ---: |
| 2026 年 6 月 | 6 月 15 日 06:00 | +62.25 |
| 2026 年 9 月 | 9 月 15 日 06:00 | +67.75 |

CME 日历的 9 月惯例切换是 9 月 14 日交易日的开盘。实现沿用各自规则，分别保留 CME 日历与 TradingView CSV 的实际观察边界。样本回归只验证同一时间线下价差运算。导出缺少成交量，因此 VWAP 的独立外部数值对照仍待进行。[CME 惯例日期](https://www.cmegroup.com/trading/equity-index/rolldates.html) · [TradingView 复权算法](https://www.tradingview.com/support/solutions/43000685266-how-can-i-enable-backadjustment-for-continuous-futures/)

## 本地回归

| 模块 | 通过 | 失败 | 跳过 |
| --- | ---: | ---: | ---: |
| broker-api | 41 | 0 | 0 |
| Tradovate | 368 | 0 | 0 |
| Rithmic | 190 | 0 | 0 |
| 本地模拟券商 | 41 | 0 | 0 |
| Compose 通用、桌面 app 和 Pine | 1,005 | 2 | 4 |
| 合计 | 1,645 | 2 | 4 |

失败为 `DesktopLayoutTest` 和 `ThemeSettingsTest` 的初始化读取断言。两者都因启动时额外读取 `candle-cache-settings-v1` 而失败，并在本次基线复跑中核对。覆盖范围不含完整桌面 UI 套件、移动端签名及真实券商会话。

## 订单和回放

本地自动化包含目录、账本存储失败、重复证据、时点可用性、旧月与新月相同时间的原始成交量归属、Pine 价格模式和模拟撮合。假网关使用独立的 MESZ6 与 MESH7 数字 ID，检查过期确认与身份变化拒绝、新订单价格、Bracket、重复请求和旧月平仓。

真实 Tradovate Demo 与 2026 年 12 月实际切换需要后续验证。当前 PR 可进行源码审查与本地模拟验收，实盘发布待验证。
