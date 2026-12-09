# 内置参数绑定验收

逐重载对照以 [overloads.csv](overloads.csv) 的官方 `overload_id` 为准。[差异追踪表](phase3b-difference-ledger.csv) 保留原始诊断、源码和探针哈希、现行结果以及首次复现通过的提交。有效对照先编译，再检查负向用例在指定行报出对应错误。[TradingView 类型系统](https://www.tradingview.com/pine-script-docs/language/type-system/)

| 领域 | 实现与验证 |
| --- | --- |
| 集合及接收者 | 共用参数校验检查数组、矩阵、映射和绘图对象引用。元素约束保留在集合各自的检查器。矩阵区分标量、矩阵和向量右操作数。覆盖命名参数、错误引用和索引边界。 |
| 绘图对象 | `line`、`label`、`box`、`polyline`、`linefill` 按引用类型检查。数字坐标与 `chart.point` 分别绑定。字号保留字符串常量及整数两种类型。 |
| Table | 表格级颜色、框线及边线宽度和单元格文本格式已验证可省略形式及恢复行为。整表改动使用同一实时回滚机制。 |
| 全局绘图 | `fill` 有 `hline`、`plot`、渐变三个独立签名。绘图验证覆盖可见性、继承与显式格式、颜色及作用窗格。 |
| Array | `array.concat` 绑定官方的 `id1` 和 `id2`，兼容已保存的旧参数名。函数和方法各有单独用例。 |
| 时间 | `timestamp()` 分开绑定文本时间、隐含交易所时区日历和显式时区日历。`chart.point.now()` 缺省价格取当前柱 `close`。 |
| 可变参数 | `log.info/warning/error` 和 `str.format` 检查固定参数及可用的格式参数。占位符和格式错误必须得到明确诊断。本地格式输入的上限保留登记。 |
| 数据请求 | 财报、分红及拆股参数可独立验证绑定。非默认货币请求在缺少汇率数据时给出诊断，失败路径在读取目标数据之前发生。 |

官方资料中存在缺少必填标志又未说明默认值的形参。保留 `array.insert(index)`、`array.slice(index_from, index_to)`、表格单元格更新值及部分 `fill` 颜色的差异，等待可复现的官方省略调用与行为证据。绑定通过和执行通过分别记录。Pine Editor 的样式表编辑语义及发布功能仍有相应缺口。[TradingView Pine v6 Reference Manual](https://www.tradingview.com/pine-script-reference/v6/)
