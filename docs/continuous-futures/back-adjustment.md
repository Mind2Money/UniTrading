# B-ADJ 向后复权

每次换月取同一已收盘交易日、同一时段的新旧月份收盘价，计算 $\Delta=C_{\mathrm{new}}-C_{\mathrm{old}}$。旧月份 OHLC 整段加到当前月份之间的所有价差。当前月份价差为零。原始价格、小数精度、时间与成交量单独保存。内存投影采用整数定点运算。

Tradovate 输入使用实际月份 `DailyBar.close`，相同参考日的两个原始日线都要取得可完成的历史响应。独立结算价的真实历史来源尚待验收。缺少一段价差时，B-ADJ 显示仍能验证的较新连续区段。多小时由分钟线在选月和复权后聚合。周、月 Pine 请求使用同一复权后的日线。与 TradingView 的 CSV 对照采用样本观察到的切换时间。[TradingView B-ADJ 规则](https://www.tradingview.com/support/solutions/43000685266-how-can-i-enable-backadjustment-for-continuous-futures/)
