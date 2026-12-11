# 指定历史换月参考价重验

基线 `d4ac744` 的周期性校验主要复查最近一次符合条件的换月。在自建连续图的月份状态菜单选取特定账本记录并重新校验，可请求该事件新旧月份的同一参考交易日和价格类型。

`TradovateNativeFutures.refreshLedger` 以 `effectiveAt` 限定重验对象，校验合约身份、行情源、参考日和 ETH 口径。`FuturesRollLedger` 在存储成功后追加记录并用 `supersedes` 指向上一条。同价重复读取复用原记录及原观测时间。证据不足、连接改变或旧结果过期时保留原账本，界面显示重验结果。

以原始月份收盘价为输入，较早换月由 +40 修订为 +45，最近一次仍为 +50 时，各段价差如下。

| 月份 | 首次计算 | 修订后 |
| --- | ---: | ---: |
| U26 | +90 | +95 |
| Z26 | +50 | +50 |
| H27 | 0 | 0 |

`TradovateBroker.nativeRevalidateRoll` 发布同产品的新历史视图，触发高周期聚合与依赖重算。当前实际执行月份和交易确认代次沿用现有路由。`NativeLedgerRevalidationTest` 检查单次只访问目标事件的两腿，`NativeFuturesTest` 检查月份累计值、原始价和旧时点结果。完整账本可从磁盘重读。真实券商参考价事后修订仍待外部验收。

```sh
./gradlew :tradovate-broker:desktopTest --tests '*NativeLedgerRevalidationTest*'
./gradlew :broker-api:desktopTest --tests '*NativeFuturesTest*'
```

账本结构及规则见 [Roll Ledger](roll-ledger.md) 和 [换月规则](roll-policy.md)。
