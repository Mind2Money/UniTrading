# 实际合约核实

产品身份包含交易所、根品种和时区。券商身份包含券商实例、产品 ID、月份 ID、合约 ID 和券商原始代码。适配器从 `product/item`、`contractMaturity/deps`、`contract/ldeps` 和 `tradingSession/ldeps` 核对关联，拒绝重复月份、重复合约和不同产品的条目。产品的整个时间线要求价格精度、跳动单位、币种及点值一致。

目录刷新失效或断线时停止使用旧映射。Tradovate 新单发送前查询 `contract/find` 验明数字 ID 与月份，并核对实际月份实时 Bid/Ask。ES 与 MES、NQ 与 MNQ 的时间线和账本彼此独立。

本地测试目录中的 200 为 MESZ6，201 为 MESH7。这两个数字是测试数据。生产环境应以实际券商查得的 ID 为准。[Tradovate API](https://api.tradovate.com/)
