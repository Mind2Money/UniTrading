# 自建连续期货

本分支从 UniTrading v1.9.2 的 `a92112e40a07a529cb1fffd003706b7664c862ea` 重建。Tradovate 原有 `@品种` 图表把连续代码交给 `md/getChart`，订单端独立用日线指纹、近期 5 分钟价格和手动绑定确定实际月份。切换时间及依据各自独立，因此同一图表和订单可以落到不同月份。实际故障发生时采用了哪条路径，需要对应的券商会话记录。

自建 `ES1!`、`MES1!`、`NQ1!`、`MNQ1!` 从券商真实月份行情组成。CME 日历和经验证的会话定义确定时间线，账本保存复权依据。Tradovate 适配器发布同一代月份映射及历史价格版本，图表、Pine、回放以及 Demo 下单确认使用这份映射。账户持仓、订单和成交继续由券商按合约 ID 维护。

| 层 | 源码 |
| --- | --- |
| 产品、月份及订单凭据 | `broker-api/NativeFuturesContracts.kt` |
| 交易日、月份时间线、价差及投影 | `FuturesRollPolicy.kt`、`FuturesRollLedger.kt`、`NativeContinuousEngine.kt` |
| Tradovate 目录、原始行情和发布 | `TradovateNativeFutures.kt`、`TradovateBroker.kt` |
| 图表、Pine、回放 | `NativeFuturesControls.kt`、`PineTicker.kt`、`NativeReplayPlan.kt` |
