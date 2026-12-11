# 自建连续期货的历史交易时段和正式结算价

正常登录和恢复已保存账户时，Tradovate 连接都会读取本地获准导入的交易所参考档案。档案的交易时段用于历史回填。结算价按交易所、产品、四位交割年份、交割月份及交易日连接到 Tradovate 已核实的实际月份。复权依据齐全前，B-ADJ 保留已有依据的最近区段，原价仍可读取已确认归属的月份。

## 数据来源

Tradovate 当前实际月份报价可带 `SettlementPrice`。本次可得资料未证实可通过 Tradovate 查询任意指定交易日或已到期月份的正式结算价、初次发布时间及修订。现有 `md/getChart` 的 `DailyBar` 读取 OHLCV。CME 的延时结算历史接口保留滚动七天的快照。多年历史来源可使用获授权的 CME DataMine 正式结算档案。[Tradovate API](https://api.tradovate.com/) · [CME 结算历史接口](https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/1891434502/Settlements%2BHistory%2BFutures%2Band%2BOptions%2BWebsite%2BInformation%2BREST%2BAPI) · [CME DataMine API](https://www.cmegroup.com/datamine/datamine-api.html)

内置历史时段依据 CME Globex 按产品发布的时段、芝加哥时区及逐日审核的假日窗口。劳动节及感恩节依据公开交易时段按合并交易日处理。未审核的历史节假日仍须券商或正式档案补证。交易所宣布假日结算价沿用前一交易日时，不能把该价格当作新的同日正式参考。 [CME Globex 时段](https://www.cmegroup.com/trading-hours) · [2026 劳动节时段](https://www.ironbeam.com/labor-day-trading-schedule-2026/) · [2026 感恩节时段](https://www.paragonglobalmarkets.com/wp-content/uploads/2026/11/PGM_Thanksgiving-Holiday-Schedule_2026.pdf)

## Windows 导入

退出 UniTrading。将获授权的正式资料转换为 UTF-8 JSON。在可信渠道核对原始来源、交易所发布日及修订信息后，将转换文件和经独立核对的 SHA-256 一起交付给操作人员。校验摘要验证文件完整性，来源身份由取得档案及交付摘要的可信流程证实。导入工具会验证格式、来源字段、时序及重复条目，并保留摘要和资料版本。它不连接 CME、下载数据或保存 CME 凭据。

```powershell
Start-Process -FilePath .\UniTrading.exe -Wait -PassThru -ArgumentList '--import-native-history','".\exchange-references.json"','<64位SHA-256>'
```

完成后检查退出状态，`0` 表示导入成功。启动 UniTrading 后重新加载图表。后续导入按合约和日期合并，修订需带更新的官方发布时间。原始 OHLCV 不受影响。

| 字段 | 含义 |
| --- | --- |
| `schema` 和 `revision` | 文件格式版本为 `1`，资料批次使用独立版本 |
| `settlementSource` | 导入结算价时使用 `CME-DataMine-Final` |
| `settlements[]` | 每项含 `exchange`、`root`、交割 `year`、交割 `month`、`date`（`YYYY-MM-DD`）、`priceMicros`（结算价 × 1,000,000）、`publishedAt`（首次正式发布时间的 UTC 毫秒）和可选 `revisedAt`（修订发布时间） |
| `calendarSource` | 导入交易时段时使用 `CME-Globex-Official` |
| `sessions[]` | 每项含 `exchange`、`root`、`date` 及 `session`。已核实全日休市填 `null`。开放时段填对象，含 `tradingDate`、`opensAt`、`closesAt`，可选 `pauses` 中每项为 `start`、`end`。时间均用 UTC 毫秒 |
| `exchange` | CME 对应 ES、MES、NQ、MNQ，NYMEX 对应 CL，COMEX 对应 GC |

同一换月两个月份均须提供参考交易日的真实正式结算价。假日档案可跨年份导入，仍需有实际月份目录、日成交量和原始 K 线才会显示完整连续历史。

## Windows 只读诊断

在 1 小时图打开 MES1! 或 ES1!，向左拖动并分别检查原价与 B-ADJ。导出保留的最近 80 条历史诊断，目标文件需使用新文件名。

```powershell
Start-Process -FilePath .\UniTrading.exe -Wait -PassThru -ArgumentList '--export-native-history','".\native-history-report.json"'
```

日志保留 UTC、芝加哥交易所时区，导出时追加当时的图表时区。显示区间边界、真实月份 ID、缺失日历和成交量、正式依据、历史请求、缓存命中及过滤计数。仅包含历史诊断字段。

持有授权的 Tradovate Demo 登录可另运行回归探针。它分别请求 ESZ6、@ES、MESZ6、MESU6、MESM6、@MES，以及自建别名的原价和 B-ADJ 投影。诊断请求拒绝所有订单写入。

```powershell
.\gradlew.bat :composeApp:tradovateReadOnlyLoginProbe -PconfirmTradovateReadOnly=true -PprobeNativeV2HistoryReadOnly=true
```
