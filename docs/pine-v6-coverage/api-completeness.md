# 新增 API 与运行边界

| 领域 | 实现 | 本地验收 |
| --- | --- | --- |
| `currency.*` | 固定手册中的 56 项 `const string` | 每项独立验证常量的字符串和值。使用无转换默认值和需要汇率的请求检查对应路径。 |
| Plot 样式 | `area`、`areabr`、`steplinebr`、`stepline_diamond` | 位图检验区域填充、透明度、间断、台阶、菱形、标记连接及末值跟踪线。区域间断样式按实际值缩放。 |
| Label 与 Box | `label.style_text_outline`、`text.wrap_auto/none`、`box.new(text_wrap=…)` 及两种 setter 调用 | 检验描边颜色、换行、窄框裁剪、无换行时横向延伸，以及末柱临时修改后的回滚。 |
| Scale | 独立副图的 `scale.left/right`，叠加指标的 `scale.none` | 检验独立叠加缩放和主图价格范围。主图上新增多个可见价格轴仍需图表布局支持，给出明确诊断。 |
| 可编辑输入 | 会话选项、source 及 enum 添加前确认、图表锚点流程 | 确认使用原设置组件，初始参数随图表指标保存。时间及价格锚点沿用图表选择。外部指标作为 source 尚需建立跨指标输入连接。 |
| 转换 | `string()`、`table()` | 检查合法引用、`na`、编译期字符串及错误参数。 |
| 品种函数 | `syminfo.prefix(symbol)`、`syminfo.ticker(symbol)` | 从规范品种代码和 UniTrading 品种修饰符中提取前缀及代码。简单与动态符号分别验证。 |

[TradingView 绘图手册](https://www.tradingview.com/pine-script-docs/visuals/plots/) · [线和框](https://www.tradingview.com/pine-script-docs/visuals/lines-and-boxes/) · [输入参数](https://www.tradingview.com/pine-script-docs/concepts/inputs/)

## 合约数据来源

| 接口 | 来源和缺失处理 |
| --- | --- |
| `syminfo.description` | 当前上下文的券商品种名称。 |
| `syminfo.current_contract` | 连续合约已确认的 `tradeSymbol`，保留行情所用的交易所前缀。普通合约及未完成映射时为缺失值。 |
| `syminfo.expiration_date` | Tradovate 合约到期字段及 Rithmic 合约参考数据。按已知 CME 集团交易所时区取日初。未知时区、无日期、占位日期及连续合约返回 `na`。 |
| `syminfo.country` | 已确认的 CME 集团美国交易所为 `US`，未映射交易所保留缺失值。 |
| `syminfo.basecurrency` | 已知非货币期货及股票取空字符串。其余品种依赖券商基准货币字段。 |
| `syminfo.volumetype` | 行情接口暂缺官方体量单位分类，采用文档中的 `n/a`。 |
| 报价精度及最小交易单位 | 沿用券商价格单位、合约乘数和数量规格。合约元数据在各 `request.security` 上下文按对应品种读取。 |

`currency.*` 的常量测试独立于汇率转换。公司行为、经济数据、实时汇率、Pine Screener 运行模式与逐笔方向相关接口缺少必要供应商或运行环境，保持对应的缺失或部分支持状态。[TradingView 图表信息](https://www.tradingview.com/pine-script-docs/concepts/chart-information/) · [其他周期及数据](https://www.tradingview.com/pine-script-docs/concepts/other-timeframes-and-data/)
