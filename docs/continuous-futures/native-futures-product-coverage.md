# 自建连续品种规则

| 商品 | 交易所 | 主力候选月份 | 最后交易规则 | 开仓边界 |
| --- | --- | --- | --- | --- |
| ES、NQ、MES、MNQ | CME | 3、6、9、12 月 | 使用券商到期交易日与芝加哥 08:30 | 原有 Demo 条件及具体到期时刻 |
| GC | COMEX | 主力比较使用 2、4、6、8、10、12 月 | 交割月份倒数第三个营业日芝加哥 12:30，日期取已核实元数据 | 首次通知日之前，缺日期则限制新增订单 |
| CL | NYMEX | 每个连续月份 | 交割月上一月按交易所营业日规则确定，具体日期取券商元数据，芝加哥 13:30 截止 | 截止日开始前，较早的券商通知限制优先 |

所有时间线按券商对接的实际交易时段运行。合约代码中的月份使用交割年月。CL 的一月合约可在前一年十二月到期。点值和跳动单位从已核实的产品元数据读取。CL 实际价格为零或负数的 OHLC 可进入历史管线，线性轴和定点价格复权保留符号。既有实时报价与订单价格检查继续适用。

GC 采用交易所日结算说明中的活跃月份序列作为主力相邻候选。实际列表可包含更多交割月份。GC 和 CL 的 Tradovate 交割限制日期、实际成交量及端到端订阅仍需有权限的环境验证。[CME 股指到期规则](https://www.cmegroup.com/trading/equity-index/settlement.html) · [COMEX GC 合约规格](https://www.cmegroup.com/markets/metals/precious/gold/specs.html) · [GC 活跃月份结算说明](https://www.cmegroup.com/content/dam/cmegroup/notices/ser/2025/12/ser-9637.pdf#page=2) · [NYMEX CL 合约规格](https://www.cmegroup.com/trading/files/WTI-Fact-Card.pdf#page=2)
