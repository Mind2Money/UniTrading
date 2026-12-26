# 逐笔行情与订单流计算

本文描述 P1–P6 的只读接口。现有界面仍使用原有订阅。后续接入桌面和平板时，由可见面板或图层持有收集任务，关闭后取消任务。手机无需创建收集任务。

## 接入

`BrokerPlugin.marketData` 是可选的 `MarketDataSource`。从选定的行情连接获取它，计算层只依赖逐笔接口和通用模型。无需打开交易会话、创建图表或订阅 L2。合约必须已在当前连接的品种目录中。

```kotlin
import com.unitrading.broker.marketdata.MarketDataSource
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn

fun observe(source: MarketDataSource, symbol: String) =
    source.orderFlow(
        symbol,
        OrderFlowSettings(bubbles = BubbleSettings(30, BubbleWindow.MS_500))
    ).flowOn(Dispatchers.Default)
```

- `source.trades(symbol)` 提供逐笔增量。收到 `reset` 时先清空旧窗口，其余批次先删除 `removed`，再加入 `added`。消费者首次接入或落后多个批次时会收到完整窗口。用 `source.orderFlow(symbol, settings)` 可直接取得同一批次的足迹、分布与泡泡。
- 同一行情连接下，连续合约与其已确认的实际到期合约共用订阅。不同周期、价档或泡泡参数不增加网络请求。最后一个消费者退出后释放逐笔需求，已有自选、图表、持仓和委托继续持有所需行情。
- 断线、重连、换月和取消订阅后重新打开均有新的窗口。连续合约尚未确认时等待，不能用上一个报价合约替代。读取 `status` 区分未连接、待确认、订阅中、已订阅和无权限等失败。无成交和数据不可用需要分别处理。

## 数据口径

| 来源 | 成交与方向 | 边界 |
| --- | --- | --- |
| Rithmic | 复用 ticker 的 LAST_TRADE，优先使用 64 位成交量。按 TRANSACTION_TYPE 标为原生买、卖或未知 | 从订阅时开始。剔除快照和清空事件。缺少稳定成交 ID 时，同毫秒同价同量的两笔都保留 |
| Tradovate | 独立请求 Tick、1、UnderlyingUnits。按包内相对时间及价差还原成交。只有同一笔附带的有效买一低于卖一时才推断方向 | 请求最近 2,500 笔并衔接实时流，实际覆盖以服务端为准。历史与实时按成交 ID 去重。盘口数量、秒线和账户成交都不能补造逐笔 |

价位按实际合约的固定小数位和 tickSize 计算。两家价格整数的精度可能不同。TDV 在卖一及以上归主动买，在买一及以下归主动卖。价差内、缺边、锁盘或交叉盘保留未知。每笔保留方向来源。合约及行情源由批次携带，明细中可以追溯到原始成交。

## 窗口和统计

后台按 75 毫秒合并发布。按成交时间排序并保留最近 20,000 笔，`truncated` 表示发生正常淘汰。`gap` 表示发现丢包、数据异常或历史未按时结束等问题。该标记不能证明服务端提供了全部历史。

- 足迹按周期和每档跳数增量更新。未知方向只计入成交量。Delta 为主动买减主动卖。最近 120 根的 CVD 从整个保留窗口起算。
- POC 并列时取低价。70% 价值区从 POC 开始向相邻成交量较大的一侧扩展，左右相同则两边一起纳入。
- 泡泡默认单笔不少于 30 张。聚合可选 100、250、500 或 1,000 毫秒，按时间戳对齐左闭右开区间，只合并同价同方向成交，然后筛选。每组保留组成明细、笔数和最大单笔。聚合量不能用于判断单一委托大小。
- 该窗口只存在于内存中，不写 K 线缓存。断线期间的缺口不采用 OHLCV、盘口变化、个人成交或前一合约数据填补。
