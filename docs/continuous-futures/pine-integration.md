# Pine 与多周期

Pine 主图、预热、跨周期和跨品种使用 Tradovate 图表数据入口，同一月份时间线同时提供原价与复权视图。请求识别真实月份、连续模式、电子或常规时段，以及 `backadjustment.on/off`。`syminfo.current_contract` 取该上下文中的实际月份，真实月份的 `syminfo.expiration_date` 来自经核对的合约目录。

`ticker.modify`、`ticker.new` 及 `ticker.inherit` 可以传递适用的修饰符。`ticker.standard` 可取得自建连续原价视图。显式要求独立日线结算价时在当前 Tradovate 源返回缺失诊断。换月修订改变当前图表与跨品种版本，Pine 丢弃旧的历史缓存及实时 checkpoint。现有计算代码在版本稳定时继续使用增量更新。[Pine 数据修饰更新](https://www.tradingview.com/pine-script-docs/release-notes/)
