# Pine v6 API 覆盖率

官方条目 1171 个，声明 1455 条。
原生注册 896 个，语法条目 54 个。运行了 1557 个本地样例。
编译全部通过 846 个、部分通过 56 个。执行全部通过 841 个、部分通过 54 个。
有明确归属并通过回归的 API 共 127 个。
JVM 测试报告共 358 项，通过 357 项，失败 0 项，跳过 1 项。

| 状态 | 全部条目 | 指标范围 |
| --- | ---: | ---: |
| local_full | 80 | 80 |
| local_smoke | 698 | 698 |
| partial | 93 | 93 |
| unsupported | 225 | 127 |
| unverified | 75 | 75 |
| TradingView 数值验证通过 | 0 | 0 |

本轮没有可用于验证的 TradingView 导出。执行样例使用本地合成行情。

| 命名空间 | 官方条目 | 注册 | 注册覆盖率 | 本地完整 | 本地样例 | 部分支持 | 不支持 | 待验证 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| (global) | 144 | 86 | 59.7% | 0 | 109 | 12 | 5 | 18 |
| adjustment | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |
| aggressor | 2 | 0 | 0.0% | 0 | 0 | 0 | 2 | 0 |
| alert | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |
| array | 98 | 98 | 100.0% | 0 | 68 | 4 | 0 | 26 |
| backadjustment | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |
| barmerge | 4 | 4 | 100.0% | 0 | 4 | 0 | 0 | 0 |
| barstate | 7 | 7 | 100.0% | 0 | 7 | 0 | 0 | 0 |
| box | 58 | 56 | 96.6% | 0 | 55 | 1 | 2 | 0 |
| chart | 12 | 12 | 100.0% | 0 | 12 | 0 | 0 | 0 |
| chart.point | 9 | 9 | 100.0% | 0 | 8 | 1 | 0 | 0 |
| color | 24 | 24 | 100.0% | 0 | 24 | 0 | 0 | 0 |
| currency | 56 | 0 | 0.0% | 0 | 0 | 0 | 56 | 0 |
| dayofweek | 7 | 7 | 100.0% | 0 | 7 | 0 | 0 | 0 |
| display | 7 | 6 | 85.7% | 0 | 6 | 0 | 1 | 0 |
| dividends | 5 | 1 | 20.0% | 0 | 1 | 0 | 4 | 0 |
| earnings | 7 | 2 | 28.6% | 0 | 2 | 0 | 5 | 0 |
| extend | 4 | 4 | 100.0% | 0 | 4 | 0 | 0 | 0 |
| font | 2 | 2 | 100.0% | 0 | 2 | 0 | 0 | 0 |
| footprint | 18 | 18 | 100.0% | 0 | 0 | 18 | 0 | 0 |
| format | 5 | 5 | 100.0% | 0 | 5 | 0 | 0 | 0 |
| hline | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |
| input | 13 | 13 | 100.0% | 0 | 8 | 4 | 0 | 1 |
| label | 63 | 62 | 98.4% | 0 | 62 | 0 | 1 | 0 |
| line | 48 | 48 | 100.0% | 0 | 48 | 0 | 0 | 0 |
| linefill | 10 | 10 | 100.0% | 0 | 9 | 0 | 0 | 1 |
| location | 5 | 5 | 100.0% | 0 | 5 | 0 | 0 | 0 |
| log | 3 | 3 | 100.0% | 0 | 0 | 3 | 0 | 0 |
| map | 21 | 21 | 100.0% | 2 | 17 | 0 | 0 | 2 |
| math | 28 | 28 | 100.0% | 0 | 28 | 0 | 0 | 0 |
| matrix | 97 | 97 | 100.0% | 0 | 87 | 0 | 0 | 10 |
| order | 2 | 2 | 100.0% | 0 | 2 | 0 | 0 | 0 |
| plot | 14 | 10 | 71.4% | 0 | 10 | 0 | 4 | 0 |
| polyline | 4 | 4 | 100.0% | 0 | 4 | 0 | 0 | 0 |
| position | 9 | 9 | 100.0% | 0 | 9 | 0 | 0 | 0 |
| request | 11 | 6 | 54.5% | 0 | 0 | 3 | 8 | 0 |
| runtime | 4 | 1 | 25.0% | 0 | 0 | 0 | 3 | 1 |
| scale | 3 | 0 | 0.0% | 0 | 0 | 0 | 3 | 0 |
| session | 9 | 9 | 100.0% | 2 | 3 | 4 | 0 | 0 |
| settlement_as_close | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |
| shape | 12 | 12 | 100.0% | 0 | 12 | 0 | 0 | 0 |
| size | 6 | 6 | 100.0% | 0 | 6 | 0 | 0 | 0 |
| splits | 2 | 2 | 100.0% | 0 | 2 | 0 | 0 | 0 |
| str | 18 | 18 | 100.0% | 1 | 16 | 1 | 0 | 0 |
| strategy | 96 | 0 | 0.0% | 0 | 0 | 0 | 96 | 0 |
| syminfo | 42 | 14 | 33.3% | 6 | 1 | 7 | 28 | 0 |
| ta | 69 | 69 | 100.0% | 69 | 0 | 0 | 0 | 0 |
| table | 44 | 44 | 100.0% | 0 | 14 | 14 | 0 | 16 |
| text | 10 | 8 | 80.0% | 0 | 8 | 0 | 2 | 0 |
| ticker | 9 | 4 | 44.4% | 0 | 0 | 4 | 5 | 0 |
| timeframe | 14 | 14 | 100.0% | 0 | 13 | 1 | 0 | 0 |
| volume_row | 16 | 16 | 100.0% | 0 | 0 | 16 | 0 | 0 |
| xloc | 2 | 2 | 100.0% | 0 | 2 | 0 | 0 | 0 |
| yloc | 3 | 3 | 100.0% | 0 | 3 | 0 | 0 | 0 |

## 专项审计

| API | 状态 | 差异与数据条件 |
| --- | --- | --- |
| `session.extended` (constant) | local_full |  |
| `session.regular` (constant) | local_full |  |
| `footprint.buy_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.delta` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.get_row_by_price` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.poc` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.rows` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.sell_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.total_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.vah` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.val` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `request.currency_rate` (function) | unsupported | No foreign-exchange conversion feed. |
| `request.dividends` (function) | unsupported | Registered signature. Runtime rejects it because brokers do not supply the data. |
| `request.earnings` (function) | unsupported | Registered signature. Runtime rejects it because brokers do not supply the data. |
| `request.economic` (function) | unsupported | No economic data feed. |
| `request.financial` (function) | unsupported | No financial statements feed. |
| `request.footprint` (function) | partial | Real live trades when coverage permits, lower-period reconstruction otherwise. Historical TradingView footprint parity is unverified. |
| `request.quandl` (function) | unsupported | No Nasdaq Data Link feed. |
| `request.security` (function) | partial | Supported timeframes, instruments and broker histories only. Currency conversion and unsupported target data are rejected. currency |
| `request.security_lower_tf` (function) | partial | Requires lower-period data and supported instrument contexts. Currency conversion is unavailable. currency |
| `request.seed` (function) | unsupported | No Pine Seeds data feed. |
| `request.splits` (function) | unsupported | Registered signature. Runtime rejects it because brokers do not supply the data. |
| `syminfo.prefix` (function) | unsupported |  |
| `syminfo.ticker` (function) | unsupported |  |
| `volume_row.buy_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.delta` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.down_price` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.has_buy_imbalance` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.has_sell_imbalance` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.sell_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.total_volume` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.up_price` (function) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.buy_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.delta` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.get_row_by_price` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.poc` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.rows` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.sell_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.total_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.vah` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint.val` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.buy_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.delta` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.down_price` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.has_buy_imbalance` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.has_sell_imbalance` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.sell_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.total_volume` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `volume_row.up_price` (method) | partial | Depends on available live trades or lower-period reconstruction. TradingView values are unverified. |
| `footprint` (type) | local_smoke |  |
| `volume_row` (type) | local_smoke |  |
| `session.isfirstbar` (variable) | local_smoke |  |
| `session.isfirstbar_regular` (variable) | local_smoke |  |
| `session.islastbar` (variable) | partial | Requires a bar that reaches the known session end. Calendar and missing-last-bar behavior depend on the feed. |
| `session.islastbar_regular` (variable) | partial | Requires a bar that reaches the known regular session end. Holidays and shortened sessions depend on the feed. |
| `session.ismarket` (variable) | local_smoke |  |
| `session.ispostmarket` (variable) | partial | CME futures model. This flag returns false, without equity postmarket session data. |
| `session.ispremarket` (variable) | partial | CME futures model. This flag returns false, without equity premarket session data. |
| `syminfo.basecurrency` (variable) | unsupported |  |
| `syminfo.country` (variable) | unsupported |  |
| `syminfo.currency` (variable) | local_smoke |  |
| `syminfo.current_contract` (variable) | unsupported |  |
| `syminfo.description` (variable) | unsupported |  |
| `syminfo.employees` (variable) | unsupported |  |
| `syminfo.expiration_date` (variable) | unsupported |  |
| `syminfo.industry` (variable) | unsupported |  |
| `syminfo.isin` (variable) | unsupported |  |
| `syminfo.main_tickerid` (variable) | partial | Uses the original UniTrading chart symbol, without all TradingView feed modifiers. |
| `syminfo.mincontract` (variable) | partial | Uses broker futures specifications when available. Unknown product metadata returns na. |
| `syminfo.minmove` (variable) | local_full |  |
| `syminfo.mintick` (variable) | local_full |  |
| `syminfo.pointvalue` (variable) | partial | Uses broker futures specifications when available. Unknown product metadata returns na. |
| `syminfo.prefix` (variable) | partial | Uses the broker exchange and configured futures catalog. |
| `syminfo.pricescale` (variable) | local_full |  |
| `syminfo.recommendations_buy` (variable) | unsupported |  |
| `syminfo.recommendations_buy_strong` (variable) | unsupported |  |
| `syminfo.recommendations_date` (variable) | unsupported |  |
| `syminfo.recommendations_hold` (variable) | unsupported |  |
| `syminfo.recommendations_sell` (variable) | unsupported |  |
| `syminfo.recommendations_sell_strong` (variable) | unsupported |  |
| `syminfo.recommendations_total` (variable) | unsupported |  |
| `syminfo.root` (variable) | local_full |  |
| `syminfo.sector` (variable) | unsupported |  |
| `syminfo.session` (variable) | partial | CME regular and us_regular mapped. Other exchange-specific sessions depend on the feed. |
| `syminfo.shareholders` (variable) | unsupported |  |
| `syminfo.shares_outstanding_float` (variable) | unsupported |  |
| `syminfo.shares_outstanding_total` (variable) | unsupported |  |
| `syminfo.target_price_average` (variable) | unsupported |  |
| `syminfo.target_price_date` (variable) | unsupported |  |
| `syminfo.target_price_estimates` (variable) | unsupported |  |
| `syminfo.target_price_high` (variable) | unsupported |  |
| `syminfo.target_price_low` (variable) | unsupported |  |
| `syminfo.target_price_median` (variable) | unsupported |  |
| `syminfo.ticker` (variable) | local_full |  |
| `syminfo.tickerid` (variable) | partial | Uses the active UniTrading broker symbol, without all TradingView feed modifiers. |
| `syminfo.timezone` (variable) | partial | Exchange zone is available for recognized contracts. Other products depend on mapped metadata. |
| `syminfo.type` (variable) | local_full |  |
| `syminfo.volumetype` (variable) | unsupported |  |
