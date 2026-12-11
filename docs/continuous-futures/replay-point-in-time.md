# Replay 可见时点与原始行情版本

基线 `d4ac744` 对参考证据已有截止时钟，尚无可靠历史发布时间与本地首次观测的区分。后续原始月份分页也缺少修订身份约束。

| 字段 | 含义 |
| --- | --- |
| `effectiveAt` | 计划月份交割映射生效时点。 |
| `marketAvailableAt` | 有证据的首次市场公布时点，可选。 |
| `observedAt` | UniTrading 首次取得数值的时点，沿用旧存储字段 `availableAt`。 |
| `revisionAvailableAt` | 有证据的事后修订公布时点，可选。 |
| `recordedAt` | 本地提交时点。 |

`FuturesRollLedger` 为新旧月份分别保存来源与时点。`NativeFuturesHistory` 在换月有效且两腿可见后允许应用该记录。缺少公布证据时使用两腿较晚的观测时刻。现在首次下载历史时，历史回放通常只能读到完整、在该时点有依据的区段。

`NativeReplayPlan` 固定本次会话的月份时间线、参考账本、行情源和原始修订身份。回退和跳转重新按时钟取得可见证据。懒加载返回其他版本时停止拼接，提示重新开始。回放创建自己的 Pine 和 MTF 计算状态，对未收线目标周期使用回放时钟，模拟订单按所属月份原价撮合。

`NativeReplayPlanTest` 覆盖事后证据、恢复早期价格、旧月份止损保护和跨版本分页拒绝。`PinePhaseTwoMarketTest` 与 `PineSmtDivergenceTest` 验证跨品种截止。Tradovate 历史接口在本轮未提供逐版原始行情档案。新开回放可能包含首次读取以前发生的历史 K 线修订，无法从现有档案消除这类事后偏差。

| 验证情形 | 观察结果 |
| --- | --- |
| 换月前、跨边界、参考未就绪及就绪 | 固定时钟用例逐个检查月份识别和可复权范围。 |
| 今天首次获得旧行情、参考价后续修订 | 缺少可靠公布证据的两腿按观测时刻生效。重启回放可回到旧账本证据有效的时点。 |
| 倒退、跳转、重启 | 回放计划按当前时刻从固定账本取视图。原始行情版本变化时拒绝续接分页。 |
| 实盘和回放共享原始行情、跨品种请求 | 两路从实际月份行情取得输入。回放单独按时钟计算并隔离 Pine Worker，压力测试重复开始和退出回放。 |

```sh
./gradlew :composeApp:desktopTest --tests '*NativeReplayPlanTest*' --tests '*PinePhaseTwoMarketTest*' --tests '*PineSmtDivergenceTest*'
```

其他回放场景见 [Replay 验证](replay-conformance.md)。
