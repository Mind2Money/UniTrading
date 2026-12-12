# 已确认月份行情修订

PR #38 基线 `d4ac744` 能识别部分已有 K 线改价，但下载合并和实时归档会漏掉缓存中从未出现的历史时间戳。连续序列已发布时，补齐缺柱和向前扩展预热区都会改变历史计算。

| 变更 | 证据与行为 |
| --- | --- |
| `LIVE_UPDATE` | 未收线柱，交给实时尾段。 |
| `APPEND_BAR` | 超过已发布历史范围的确认柱，照常增量。 |
| `HISTORICAL_INSERT` | 日历确认的新增旧时间戳落入已发布范围，计入最早和最晚受影响时间。 |
| `HISTORICAL_CORRECTION` | 同时间戳 OHLCV 变化，对仅成交量修订也推进版本。 |
| `HISTORICAL_DELETE` | 可缓存的明确撤回记录，持久记录该时间戳，过滤过期实时回包。 |
| `NO_CHANGE` | 同时间戳和 OHLCV，沿用版本。 |

`NativeRawCandleCache` 按券商、行情主机、数值合约身份、ETH 口径及周期隔离读写。批量回包经 `NativeRawChangeBatch` 合并，只为同一次读取发布一条事件。旧月份归档需要核实月份 ID、当前连接、有效交易时段和已确认区间。部分区间回包中的空白仅表示缺数据。删除路径依赖 `removedBarTimes`。当前 Tradovate 解码器没有填这个字段，真实撤回消息格式尚待取得。

`TradovateBroker` 收到按产品分组的修订后撤下旧视图，安排重新构建原价、复权与依赖周期。`CandleCache` 的原始价格和覆盖范围保存在现有存储，来源切换会拒绝过期下载结果。连续 K 线和 Pine 状态由这些输入重新生成。

`NativeRawCandleCacheTest` 覆盖实时更新、增量尾柱、旧月份迟到插入、前缀、多个间隔合并、同批修订和插入、重复、明确撤回及重启、不完整回复、确认恢复、首次读取已发布旧月、过期源回包。完整类还覆盖缓存隔离、迁移与已确认柱重启。

```sh
./gradlew :tradovate-broker:desktopTest --tests '*NativeRawCandleCacheTest*'
./gradlew :composeApp:desktopTest --tests '*ContinuousCacheConformanceTest*'
```

相关架构见 [缓存版本协议](cache-revision-protocol.md) 和 [缓存迁移](cache-migration.md)。
