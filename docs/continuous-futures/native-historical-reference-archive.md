# 自建连续期货的换月、历史回填和诊断

换月比较实际相邻交割月份。程序用 `FGHJKMNQUVXZ` 和完整的交割年、月生成 Tradovate 两位及一位年份查询代码，再通过产品、合同 ID、到期日和交割月核实。CL 使用实际到期月份的下一个交割月。ES、MES、NQ、MNQ 使用季度主交割月，GC 使用双月主交割月。

历史通常只比较旧合约到期前 15 个交易日的两份实际月份日线 OHLCV。新月份第一次超过旧月份后，在下一个有效交易时段切换。成交量相同时保持旧主力。窗口起点已经发生反超时，程序逐步向前补证。切换前缺少必要的日比较会保留缺口。日线采用 Tradovate 的明确交易日期和现有历史确认机制。 [Tradovate API](https://api.tradovate.com/)

B-ADJ 的差值取确认日新月份日线 Close 减去旧月份日线 Close。所有较早月份累计之后的差值，仅作用于 OHLC。行情切换到新月份后该月份价格保留原值。新账本按市场来源隔离，价格依据为 `DAILY_CLOSE`。旧版结算价账本中的历史数据可以保留在磁盘上。

图表优先读取当前已核实月份，然后在向左分页时逐对补齐实际月份和换月证据。历史交易时段按当前页面、月份和换月窗口计算。单一实际交割月的常规历史窗口以核实的到期日为基准。ES、MES、NQ、MNQ 为 120 天，GC 为 150 天，CL 为 45 天。近期预取天数独立配置。已有边界支持更长主力区段时可按需读取并记录诊断。连续历史可跨任意多个已核实区段。

时段优先采用 Tradovate 已核实的交易时段。历史普通时段依据 CME 公布的芝加哥标准小时，异常节假日需要相应证据。单个未知交易日只会影响该日期以及依赖该日期的换月验证。 [CME Globex 时段](https://www.cmegroup.com/trading-hours) · [2026 劳动节时段](https://www.ironbeam.com/labor-day-trading-schedule-2026/) · [2026 感恩节时段](https://www.paragonglobalmarkets.com/wp-content/uploads/2026/11/PGM_Thanksgiving-Holiday-Schedule_2026.pdf)

每日主力检查单独记录上一完整交易日当前及之后两个交割月的成交量和实际 ID。后第二个月成交量最高、下一月提前反超或日线缺失时会报告具体情况。有效切换继续使用已核实的相邻月换月窗口。

向左分页沿用同一个图表加载器。新增仅影响早期区间的换月记录时继续显示最近 K 线。价格依据发生修订时，图表保留上一份完整显示，取得统一价格依据的历史和近期行情后再一起更新。

## 连续缓存格式与恢复

L1 保留实际月份 OHLCV、日量、月份身份及同一交易日的 Daily Close 证据。L2 用账户、API 和行情源、连续品种、源与目标周期以及 ETH 时段区分索引。文件 `native-continuous-v1-…-index-…` 包含版本、目标主力、账本指纹、覆盖范围、缺失范围、最后的完成柱和最近最多 384 根当前价格模式的快照。每个 `block` 文件按实际月份和时间分段只保存一次原始 OHLCV。索引记录每段真实合约 ID、到期日、价格规格、L1 内容签名、核实时段签名和累计偏移量。块先写入并校验，原子替换索引后才可被下次启动读取。已失去引用的块在后续提交后清理。

缓存首屏以历史只读状态显示。后台重新读取券商交易时段并核实实时主力后，才发布当前价格基准下的行情。实际订单路由使用实时核实结果。授权 Demo 订单启用时，月份目录继续重新核实。已核实的区间可从 L2 取源周期数据，缺失或签名不匹配时回到 L1。复权差值由当前可用的账本按月份累计，先对源周期按归属调整，再聚合高周期。回放由当时已生效的换月依据重新构建。图表运行快照与 Pine 指标结果保存在内存。

在图表缓存管理中选择「仅清理连续缓存」可以按品种删除 L2。普通清理可选择实际月份，或按连续品种清理关联的月份数据。清除操作会废止旧的缓存写入任务。L2 使用配置的图表缓存根数，并为单个品种与周期设置独立字节上限。

## Windows 只读诊断

打开 MES1! 或 ES1! 的 1 小时图，分别在原价与 B-ADJ 下向左分页。导出最近 80 条行情记录和最多 256 条图表分页事件，目标文件需使用新文件名。

```powershell
Start-Process -FilePath .\UniTrading.exe -Wait -PassThru -ArgumentList '--export-native-history','".\native-history-report.json"'
```

诊断包括 UTC、芝加哥交易所时区和导出时选定的图表时区，记录真实月份 ID、每对月份比较的日线窗口、换月确认日期、两份 Close、单次和累计差值、行情请求及过滤计数。每日三个月份的数据在 `reference.dailyVolumeCheck` 查阅。

图表分页事件位于 `chartPaging`。按 `requestId` 对照 `requested`、`returned` 和 `committed`，使用 `loaderId` 核对图表加载器是否被替换。`returnedBars` 是返回数量，`committedBars` 和 `earliestDisplayedBefore/After` 记录提交及显示边界。`notCommitted`、`cancelled` 和 `loaderDisposed` 分别记录未提交、取消和释放原因。分页时间字段为 UTC Unix 毫秒。

持有授权 Tradovate Demo 行情的操作人员可运行只读探针。探针检查实际月份、官方连续对照和自建连续的两个价格模式，拒绝所有订单写入。

```powershell
.\gradlew.bat :composeApp:tradovateReadOnlyLoginProbe -PconfirmTradovateReadOnly=true -PprobeNativeV2HistoryReadOnly=true
```
