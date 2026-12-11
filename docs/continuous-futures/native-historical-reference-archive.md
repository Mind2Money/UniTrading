# 自建连续期货的换月、历史回填和诊断

换月比较实际相邻交割月份。程序用 `FGHJKMNQUVXZ` 和完整的交割年、月生成 Tradovate 两位及一位年份查询代码，再通过产品、合同 ID、到期日和交割月核实。CL 使用实际到期月份的下一个交割月。ES、MES、NQ、MNQ 使用季度主交割月，GC 使用双月主交割月。

历史通常只比较旧合约到期前 15 个交易日的两份实际月份日线 OHLCV。新月份第一次超过旧月份后，在下一个有效交易时段切换。成交量相同时保持旧主力。窗口起点已经发生反超时，程序逐步向前补证。切换前缺少必要的日比较会保留缺口。日线采用 Tradovate 的明确交易日期和现有历史确认机制。 [Tradovate API](https://api.tradovate.com/)

B-ADJ 的差值取确认日新月份日线 Close 减去旧月份日线 Close。所有较早月份累计之后的差值，仅作用于 OHLC。行情切换到新月份后该月份价格保留原值。新账本按市场来源隔离，价格依据为 `DAILY_CLOSE`。旧版结算价账本中的历史数据可以保留在磁盘上。

图表优先读取当前已核实月份，然后在向左分页时逐对补齐实际月份和换月证据。历史交易时段按当前页面、月份和换月窗口计算。通常一个实际主力区段落在到期前 120 个自然日内，已有边界支持更长实际主力区段时可以按需读取并记录诊断。每个产品的连续行情可跨多个这样的区段。实际月份 OHLCV 和已核实的身份、换月证据持久化，连续或复权结果及 Pine 指标保存在内存。

时段优先采用 Tradovate 已核实的交易时段。历史普通时段依据 CME 公布的芝加哥标准小时，异常节假日需要相应证据。单个未知交易日只会影响该日期以及依赖该日期的换月验证。 [CME Globex 时段](https://www.cmegroup.com/trading-hours) · [2026 劳动节时段](https://www.ironbeam.com/labor-day-trading-schedule-2026/) · [2026 感恩节时段](https://www.paragonglobalmarkets.com/wp-content/uploads/2026/11/PGM_Thanksgiving-Holiday-Schedule_2026.pdf)

## Windows 只读诊断

打开 MES1! 或 ES1! 的 1 小时图，分别在原价与 B-ADJ 下向左分页。导出最近 80 条诊断记录，目标文件需使用新文件名。

```powershell
Start-Process -FilePath .\UniTrading.exe -Wait -PassThru -ArgumentList '--export-native-history','".\native-history-report.json"'
```

诊断包括 UTC、芝加哥交易所时区和导出时选定的图表时区，记录真实月份 ID、每对月份比较的日线窗口、换月确认日期、两份 Close、单次和累计差值、行情请求及过滤计数。

持有授权 Tradovate Demo 行情的操作人员可运行只读探针。探针检查实际月份、官方连续对照和自建连续的两个价格模式，拒绝所有订单写入。

```powershell
.\gradlew.bat :composeApp:tradovateReadOnlyLoginProbe -PconfirmTradovateReadOnly=true -PprobeNativeV2HistoryReadOnly=true
```
