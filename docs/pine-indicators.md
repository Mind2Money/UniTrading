# Pine 指标与绘图

在图表工具条点 **指标**，选择 **收藏指标**、**内置指标** 或 **Pine 指标**。Pine 源码可直接粘贴，也可导入 `.pine` 或 `.txt` 文本。点 **添加到图表** 后校验编译，成功的源码会保存到 **已保存的 Pine 指标**，可以在不同图表重新添加。

**内置指标**提供 66 个 TradingView 公开内置 Pine v6 指标。**Pine 指标 → 随附指标**提供 **FVG IFVG** 和 30 个开源社区脚本。15 个原生 v6 脚本按 TradingView 公开助推数降序显示，每类保留通过本地回归且助推数最高的候选。另有 15 个从 v5 迁移到 v6 的脚本。两个入口都支持名称和缩写搜索，点击名称即可添加，点击星标可收藏。

已保存指标右侧的垃圾桶删除本地保存的源码，图表中已添加的实例继续使用自身保存的源码。旧图表可继续加载此前保存的 UniTrading 指标与 SMT 脚本。

随附目录的 `index.json` 记录标识、版本、许可、校验值和社区助推数快照。社区脚本的署名、原始发布页、随附版本和迁移调整记录在 `NOTICE.txt`。MPL 2.0 和 GPL 3.0 许可文本与源码一同打包。**FVG IFVG** 沿用原文件的 CC BY-NC-SA 4.0 许可及署名。WaveTrend 3D 和 Nadaraya-Watson Envelope 随附所需的 `jdehorty/KernelFunctions/2`。跨品种脚本依赖券商可用行情。每个指标最多同时读取 16 组额外的品种与周期数据，其中同周期和低周期合计最多 8 组。相同数据源重复读取只计一组，日线合成的周线和月线共用日线数据源。

顶层 `request.security()` 只读取开高低收、成交量、时间等行情字段，且返回的整组变量从未使用时，引擎在完成语法和类型检查后跳过这组读取。任一列被引用或重新赋值，都保留整组请求。此优化不会提高单根 K 线或整份脚本的计算额度。

指标列表左下角的上箭头收起列表。收起后，下箭头旁显示指标数量，点击可展开。桌面悬停与手机、平板点按指标行可显示可见、设置与删除按钮。指标弹窗右上角可调整当前图表的指标顺序。

指标设置分为 **输入**、**样式** 和 **可见范围**。Pine 参数、分组、选项和说明直接显示脚本原文，按 `group` 和 `inline` 排列。同一个 `inline` 里的开关、无标题数值和可选颜色可排成一档，空间充足时一行显示两档。色块可直接调色，仍遵循脚本的 `active` 条件。会话起止时间采用 24 小时制，例如 20:00–01:00。可见范围可按秒、分钟、小时、日和 Range 图表设置。参数和可见范围随当前图表保存在本机，保存图表模板时也会带上脚本源码。同一行情源和图表周期内切换子账户时，指标复用现有历史和实时状态。回放水印格式为“回放 · 商品代码 · 周期”。

Pine 设置顶部的搜索框和 **仅看已修改** 只筛选当前页。输入和样式页可按组折叠，搜索时临时展开匹配组，清除筛选后恢复。分组状态按实例保存在本机，与参数保存和图表模板分开。编辑源码时，校验失败会提示指标名称、出错行和原因，并保留上一次通过校验的参数。新源码通过校验后，能识别且兼容的输入和绘图样式会沿用原设置。

时间图表有 Pine 指标时，点击图例收起按钮旁的 **Pine 性能**，可查看每个实例首次和最近一次成功计算的耗时、实际计算的历史根数和跨周期请求。计算耗时不包括编译、等待行情和绘制。**计算 P95** 取最近最多 64 次成功更新，**调度与准备** 单独记录从提交到解释器开始执行的时间。**主图 / 请求** 显示本次实际执行的主图和目标周期根数，另列目标缓存命中率与累计淘汰次数。桌面运行环境支持时，**本次分配** 显示计算线程分配的内存量，单位为 KiB。无法获取时显示“—”。隐藏已启动的指标后可在面板查看后台状态。图表上的等待和错误提示以浮窗显示，出现或消失时图表高度保持不变。点击提示可打开性能面板，点对应行的设置按钮可编辑该指标。点击浮窗的关闭按钮只会收起提示，指标继续运行。授权指标仅显示简要错误，不显示受保护的源码或日志。

底部的 **恢复默认** 同时恢复当前指标的输入、样式和可见范围。Pine 指标按当前编辑的源码恢复参数，源码本身、指标的整体显隐状态和其他实例保持不变。点 **保存** 应用更改，点 **取消** 放弃本次编辑。

## 导入旧版指标

在 **指标 → Pine 指标** 中粘贴或导入带有 `//@version=5` 的指标源码，点击 **检查并转换 v5**。检查通过后可以先读修改提示，再点 **添加到图表**。点 **恢复 v5 原稿** 可以撤回本次转换。手动修改或替换转换后的源码会清除撤回记录。编译失败时保留原稿，并显示出错行。旧布局不会自动改写。

- 没有识别出版本差异的简单脚本会生成 v6 草稿。编译通过仍需核对图形和信号。
- 对含条件、历史引用、请求或循环等版本差异的脚本，编辑器在原版本行写入 `// unitrading:compat-v5`，保留 v5 声明和行号。重新加载时按 v5 兼容模式编译。该模式支持数值条件、布尔缺失值、逻辑运算两侧求值、计数循环固定终点和常量整数除法。动态请求默认关闭，可以在 `indicator()` 中显式启用。v6 脚本仍使用原有语义。
- 转换范围限于本地支持的指标语法。策略和旧式 `transp` 参数仍需手动处理。含 `import` 的指标保留 v5 兼容标记。库源码按各自的版本处理。复杂重载和对象行为需要逐项核实。可对照 [TradingView 的版本迁移说明](https://www.tradingview.com/pine-script-docs/migration-guides/to-pine-version-6/) 检查旧脚本。

## 动态请求与可选参数

使用动态跨周期请求的指标可在 **设置 → 输入 → 计算** 中开启 **严格检查动态请求**。默认关闭。开启后，同一调用点和作用域须在历史柱上执行过相应的表达式，且品种、周期、时段与价格类型一致。盘中首次请求新的组合时会显示出错行。可在历史计算时预先读取需要的组合，再在实时分支选择结果。恢复默认设置会关闭严格检查。

以下是本地实现采用的省略规则，尚需完整的 TradingView 运行结果验证。

- `array.slice(a)` 默认取整个非空数组。指定上限时不含该位置。省略插入位置用 `array.insert(a, value=x)` 或 `a.insert(value=x)`，默认插在首位。仅传 `a.insert(x)` 时按参数位置处理，缺少要插入的值。
- `timeframe.change()` 使用当前执行周期。表格的文本、颜色、宽高、对齐和提示设置函数可省略新值，重置相应字段。颜色显式传 `na` 会清除颜色。
- 两个同类引用可以调用 `fill`。普通填充未传颜色时透明。渐变填充缺少边界或颜色时，保留数据并跳过该柱绘制。

需要核对技术指标数值时，可使用[逐柱对照工具](pine-v6-coverage/ta-batch-comparison.md)分批采集 69 项 TA 接口的 113 列输出。

## 主图、副图和绘图对象

`indicator(…, overlay=true)` 与 K 线共用价格轴；省略 `overlay` 或写 `false` 会为这个脚本创建独立、可拖拽调整高度的副图。支持 `force_overlay=true` 的绘图调用可以从副图脚本画到价格图。脚本读取的是实际价格（例如 `5250.25`，不是内部定点整数），`time` 为 Unix 毫秒。画线、矩形和标签跟随图表平移和缩放。

下面的示例在主图上画布林带的中轨、上轨和下轨。

```pine
//@version=6
indicator("布林带", overlay=true)
length = 20
basis = ta.sma(close, length)
deviation = 2 * ta.stdev(close, length)
plot(basis, "中轨", color=color.orange)
plot(basis + deviation, "上轨", color=color.blue)
plot(basis - deviation, "下轨", color=color.blue)
```

如果要画在独立副图，下面是 RSI 和水平参考区间的写法：

```pine
//@version=6
indicator("Pine RSI")
plot(ta.rsi(close, 14), "RSI", color=color.aqua, linewidth=2)
upper = hline(70, "Upper", linestyle=hline.style_dashed)
lower = hline(30, "Lower", linestyle=hline.style_dashed)
fill(upper, lower, color.new(color.blue, 90))
```

## 时间和价格锚点

在指标设置中可输入具体价格和时间，也可以点「在图表选取」后点击主图。时间支持 Unix 毫秒时间戳和带时区的日期时间。相同 `group` 与 `inline` 下的一对 `input.time()`、`input.price()` 使用同一次点击。首次添加带 `confirm=true` 的指标时，图表按输入顺序提示选点。保存后，新参数会持久化并触发指标重算。

## 导入 Pine 库

添加、导入、编辑或恢复指标时，应用会读取指标及各个库的 `import`，从本地和随应用提供的库包解析精确版本，再校验脚本和输入。添加时，编译成功的指标源码和新增库会一起保存到本机目录。编辑、恢复和撤销在校验成功后提交图表配置。缺少的版本会和引用位置一起显示。

当前随应用提供 23 个版本入口。下表列出支持的范围。部分库提供常用函数的兼容实现，具体参数和返回值可通过[库函数数值对照](pine-library-comparison.md)检查。

| 导入路径前缀 | 可用版本 | 主要功能 |
| --- | --- | --- |
| `TradingView/ta` | 7、8、9、10、11、12 | 均线、振荡器、波动率及趋势工具。8 起提供低周期成交量函数，12 增加 MACD、PPO 等 |
| `TradingView/RelativeValue` | 2、3、4 | 分段累计和同期均值 |
| `TradingView/RiskMetrics` | 2、3 | 收益序列和风险指标 |
| `TradingView/ValueAtTime` | 1、2 | 按时间戳或相对时间读取历史值 |
| `TradingView/Color` | 2 | 颜色转换与对比度 |
| `TradingView/TechnicalRating`、`TradingView/ZigZag` | 分别为 3 和 7、9 | 技术评级和转折点 |
| `PineCoders/ConditionalAverages` | 1、2 | 条件均值和时间窗口统计 |
| `PineCoders/Time`、`PineCoders/VisibleChart` | 分别为 4 和 5 | 计时、UTC 格式化和可见区间 OHLCV |
| `jdehorty/KernelFunctions`、`jdehorty/MLExtensions` | 均为 2 | 核函数、特征归一化和过滤器。调用 `filter_volatility` 时请同时提供两个周期或同时使用默认值 |

库路径末尾的数字指定库的发布版本。源码首行的 `//@version` 指定 Pine 语言版本。导入 v5 库和 v6 库时，布尔值、常量整数除法、数组负索引和计数循环按各自的源码版本处理。v5 库如果在函数内使用请求，需要显式声明 `library(..., dynamic_requests = true)`。指标本身的请求限制仍适用。

同名库的多个版本可用不同别名并存。缺失依赖会显示导入链和行号。若本地源码与内置库的同一版本冲突，请把本地副本另存到新路径并更新引用。引擎不会自动覆盖本地文件。不同图表可以复用编译结果，各自保留输入、数组和历史状态。改动无关库不会清空当前指标的编译缓存。

在 **指标 → Pine 库** 补齐缺失版本。填写 `作者/库名/版本`，粘贴源码或导入 `.pine`、`.txt` 文件，再点 **编译并保存**。版本号使用正整数，`library()` 声明的库名应与路径一致。

例如，把这份源码保存为 `Local/RangeTools/1`。

```pine
//@version=6
library("RangeTools")
export width(series float top, series float bottom) => top - bottom
```

再在 **Pine 指标** 中添加引用该库的指标。

```pine
//@version=6
indicator("Bar Range")
import Local/RangeTools/1 as ranges
plot(ranges.width(high, low))
```

库的函数、方法、类型、枚举和基本类型 `const` 常量可用 `export` 公开。每个版本有独立命名空间，函数调用位置各自保存历史。库的顶层演示绘图不会出现在调用它的指标里。源码保存在本机，重启后可继续使用。修改过的库使用新版本号，既有指标仍引用原来的版本。编译或运行出错时会显示库路径和源码行号。库内仍适用下文列出的 Pine 兼容范围。

## 跨周期与期货时间

- `indicator(timeframe="60", timeframe_gaps=true)` 在小时线执行整个指标，在对应的图表柱发布收线结果。设为 `false` 可沿用已确认值，并在实时更新或回放的安全部分数据上显示正在形成的值。使用独立绘图对象的脚本可以在图表周期绘图，再用 `request.security()` 读取指定周期。
- `request.security()` 和 `request.security_lower_tf()` 的 `calc_bars_count` 限制参与表达式计算的最近 K 线数，实际根数受可用行情限制。`ignore_invalid_symbol=true` 为无法匹配的品种返回 `na`。
- 可用 `year`、`month`、`weekofyear`、`dayofmonth`、`dayofweek`、`hour`、`minute`、`second` 读取 K 线开盘日历值，也可传入时间戳及 IANA 或 UTC 偏移时区。`timestamp()` 支持数字日期参数和 ISO 日期字符串。支持 `timeframe.in_seconds()`、`timeframe.from_seconds()`。
- `request.security_lower_tf()` 返回当前 K 线内对应的小周期数组。元组表达式返回平行数组，按时间从早到晚排列。缺失的分钟不会补值，回放只提供时钟之前已经收线的小周期数据。单次请求默认使用最近至多 5,000 根可用源 K 线，`calc_bars_count` 可设至 20,000 根。等周期调用可直接读取当前品种的图表数据。
- `input.symbol()` 可在指标设置中编辑。跨品种请求可用券商目录中的品种代码，也支持 ES、MES、NQ、MNQ、GC、MGC、CL、MCL 对应的 TradingView 连续合约别名。回放需先选入所请求的品种，跨品种只支持可从回放原始数据聚合的日内周期。形成中的目标 K 线只使用截至回放时钟已公开的源 K 线重建。
- `request.security()` 可返回由基本值、坐标、自定义数据对象及其数组组成的结果。`request.security_lower_tf()` 可逐根返回自定义对象，包括含数组字段的对象。跨周期对象按请求的数据快照复制，绘图对象、映射和矩阵暂不可传输。
- `time_tradingday` 返回交易日期当天 UTC 零点的 Unix 毫秒值。`time("D")` 与 `time_close("D")` 返回交易时段的日线开盘和收盘时间。CME 电子盘中，晚间开盘归入下一交易日。回放中的 `timenow` 使用当前回放时钟。

## 公司资料与外部数据

脚本可读取 UniTrading 提供给本次计算的只读数据快照。当前 TDV 和 Rithmic 连接没有接入下面列出的外部数据集。Pine 代码不会发起新的外部网络连接、下载仓库或额外订阅券商行情。测试用的模拟数据只存在于测试程序中。

- `request.earnings`、`request.dividends` 和 `request.splits` 对已识别的期货合约返回 `na`，并在日志提示没有公司事件。VWAP 以财报、分红或拆股为锚点时，在首个有效事件之前保持缺值。
- `request.financial` 按品种、字段和报告周期取值。`request.economic` 按国家或地区代码和字段取值。`request.quandl` 按数据集和列序号取值。`barmerge.gaps_on` 只在收到新值的柱上给出数据，休市时发布的值在下一根可用柱出现。回放时只使用回放时钟之前或当时已发布的记录。
- `request.currency_rate` 读取开盘时已经发布的日汇率。支持同币种和反向换算。无有效汇率时，默认报错，设置 `ignore_invalid_currency=true` 可返回 `na`。普通 `request.security` 的跨币种换算仍受原有数据源限制。
- `request.seed` 在指定数据集自己的日线历史上计算表达式或元组，按已收线时间对齐，没有新数据时保持缺值。仅在该数据集内应用 `calc_bars_count`。
- 对无效品种或缺失的数据集，支持 `ignore_invalid_symbol` 的上述函数默认报错，设为 `true` 后返回缺值并记录提示。错误的参数类型、字段类别和序号仍会报错。
- `syminfo` 新增公司行业、股本、评级、目标价等字段，并可读取 `earnings.future_*` 和 `dividends.future_*`。这些字段使用当前可见的品种资料快照。回放时，未知发布时间和尚未发布的快照均不可见。资料缺失时数值、行业和板块为 `na`，ISIN 为空字符串。时间 K 线上 `aggressor_side` 为 `na`。

示例脚本保留收盘价曲线，并只在分红数据可用时显示税后每股分红。

```pine
//@version=6
indicator("分红事件", overlay=true)
amount = request.dividends(syminfo.tickerid, dividends.net, gaps=barmerge.gaps_on, ignore_invalid_symbol=true)
plot(close)
plot(amount, "税后分红", display=display.data_window)
```

## 会话基线与成交足迹

- 使用 `matrix.row()` 的脚本可以用更长的历史预热，例如 Session Pulse v2 的 20 个会话基线。计算上限为 1 分钟 60,000 根、5 分钟 12,000 根，实际样本量取决于已加载的历史和券商可补齐的数据。
- `request.footprint()` 支持总量、买量、卖量、Delta、POC、VAH、VAL、逐行数据和不平衡标记。实时活动图表用时间和总量覆盖有效的逐笔成交。有未知方向的逐笔成交时，这部分只计入总量。较低周期 K 线可用于历史和回放，按涨跌分类并按每根小周期 K 线的收盘价计量。已收线柱的柱内量需与图表成交量相符。
- 缺少柱内数据的区间返回 `na`。随包回放历史只有分钟线和日线，因此 5 分钟柱可以用分钟成交量计算足迹，1 分钟柱需额外读取秒线。数值受券商数据源与分价方法影响。

## 兼容范围

- `chart.point` 可从柱号、时间或当前 K 线创建。`polyline.new()` 从坐标数组复制各顶点并绘制直线段或曲线，支持闭合填充。`polyline.all` 和 `polyline.delete()` 可用于管理已有多点线，每个脚本可配置至 100 条。
- `line.new()`、`line.set_style()` 和 `polyline.new()` 支持三种端点箭头线型。 `linefill.all` 按创建顺序提供只读列表。矩形、标签、表格文字支持等宽字体及粗体、斜体。
- `math.round_to_mintick()` 使用当前品种的最小跳动。 `math.random()` 支持可选种子。库导出的常量支持可在编译期求值的纯数学函数。
- `matrix.col()`、`add_col()`、`remove_col()`、`fill()`、`transpose()`、`reshape()`、`elements_count()`、`trace()` 和数值矩阵 `sum()`、`diff()`、`mult()` 支持函数和方法调用。 `mult()` 支持矩阵、数值和数组操作数。
- `plot(..., linestyle=plot.linestyle_dashed)` 和 `plot.linestyle_dotted` 为折线绘制虚线与点线。悬停在带有 `tooltip` 的标签上可读到说明。 `box.all`、`label.all` 和 `line.all` 提供从最早创建到最近的只读对象列表。
- `input.timeframe(..., options=["5", "15", "60"])` 在设置中显示周期下拉选项。`input.text_area()` 保存换行。多行文字与参数提示均支持最多 4,096 个字符。可用 `str.trim()` 去除首尾空白。
- `max_bars_back(series, n)` 可声明最多 5,000 根的向后引用。 `matrix.row()` 返回一份行数组，其中的对象元素保留原来的引用。 `array.slice()` 覆盖起点至终点之前的元素，对切片中的修改会写回父数组。
- 自定义 `method` 的第一个参数需要声明接收类型。可按接收类型和实参选择方法重载，连续调用返回对象的自定义方法及内置方法，例如 `handles.copy().get(0).set_color(color.red)`。`box.new` 和矩形方法支持文字水平与垂直对齐。独立的跨周期表达式仍使用受限的函数子集。
- `table.new`、`table.cell`、`table.clear`、`table.merge_cells`、`table.delete` 和 `table.set_position` 可在主图或副图绘制固定位置面板。表格位置跟随窗格，与 K 线缩放独立。支持单元格文字、颜色、对齐、尺寸及边框。
- `plot(..., display=display.data_window)` 的数值会出现在指标读数中，曲线和价格缩放排除该序列。支持用加减组合显示标记。UniTrading 将数据窗口数值显示在现有指标读数区。

- 支持 Pine **v6 子集**。新脚本应声明 v6。旧版指标可先使用导入检查。支持变量与重赋值、算术和条件表达式、`if`、`switch`、有界的 `for`、`for … in`、`while`、`break` 和 `continue`。`and`、`or` 短路求值。条件需为布尔值，布尔历史缺值为 `false`。支持部分 `const/input/simple/series` 限定符和基本枚举。
- 顶层自定义函数与方法支持重载、命名参数、默认值和元组返回。同名重载按必填参数的数量和带限定符的类型区分。每个书写位置有独立的局部变量和历史。同一位置跳过部分柱时，历史偏移读取截至目标柱最近提交的局部值。
- 自定义对象按引用传递，`copy()` 浅拷贝字段。对象字段可声明 `varip`，支持基本类型、枚举和基本类型数组。实时更新会保留同一对象的 `varip` 字段并回滚普通字段。变量级 `varip` 支持相同的值类型和数组类型。
- `dynamic_requests=false` 支持全局静态行情请求及从全局调用的函数或方法封装。行情品种、周期等上下文参数须为 `simple` 或更弱的限定符。循环和条件体中的请求需要动态模式。静态请求引用另一个请求的结果时，内层请求仍使用原图表上下文。
- 可读当前品种的 OHLCV、时间与部分品种和周期信息。直接赋给变量、且默认值可静态识别的 `input.int/float/bool/color/enum` 可在指标设置中修改并保存。修改源码会重置输入值。
- 支持 `plot`（普通线、断点线、阶梯线、柱、直方图、圆点、十字）、`hline`、`fill`、`plotshape`、`plotchar`、`bgcolor`、`barcolor`，以及数值坐标版本的 `line.new`、`label.new`、`box.new` 和常用 `set_*`、`get_*`、`copy`、`delete`。支持 `xloc.bar_index` 和 `xloc.bar_time`；`box` 的延伸只延长两条横边，不延长填充。无值的填充会断开。
- 支持常用的 `ta.sma/ema/rma/rsi/wma/stdev/highest/lowest/highestbars/lowestbars/atr/tr/change/crossover/crossunder`、`ta.bb/bbw/macd/vwma/supertrend/pivothigh/pivotlow/valuewhen` 等、基础 `math.*`、`color.from_gradient`、文本格式化和部分 `str.*` 查找、替换、截取、大小写函数。数组支持 `array.from`、`array.new<类型>`、`array.new_float` 等构造方式，及 `push`、`unshift`、`insert`、`size`、`get`、`set`、`indexof`、`lastindexof`、`includes`、`remove`、`shift`、`pop`、`clear`、`copy`、`concat`、`first`、`last`、`reverse`、`sum`、`avg`、`min`、`max`、`sort`、`sort_indices`、`fill`、`join`、`variance`、`stdev`、`median`、`range` 的函数和方法写法；支持矩形对象的 `get_top/get_bottom` 方法、文字大小及水平对齐。数组和运算量有安全上限。支持 `//` 注释、三引号文本与部分跨行写法；不支持块注释。可在图表运行指标，以及指标导入的库函数。
- 已经运行的 Pine 指标被隐藏时继续处理行情，保留盘中变量和跨周期订阅。连续平移、滚轮缩放及双指缩放时，读取可见时间的脚本合并中间视窗，抬起鼠标或手指后立即提交最终视窗。行情与收线独立传递，警报会话不使用该视窗调度。
- 实时绘图按 128 根一页保存数值和颜色。自绘 K 线、渐变填充、背景色、柱色和警报条件也按页保存。历史页共享，写入时复制对应页。图表按索引读取样本，导出完整序列时才展开数据。`show_last` 移动显示起点时保留旧快照。绘制按可见范围筛选，点击判断沿用图表的坐标和层级。
- 对固定品种、固定日内周期、只依赖当前柱数值的 `request.security_lower_tf()` 请求，可复用未变化的历史页，包括 OHLCV 元组。只修改最后一根子柱时，仅重算受影响的尾部。单纯时钟更新仅在主图和请求都能安全复用时跳过。涉及历史依赖、回放边界变化或历史修正时会检查数据并按需重算。
- 再次打开图表时，可从本机复用已确认的同品种跨周期数值结果。引擎逐项核验源码和库的摘要、参数、品种、周期、行情及每根柱的交易时段。缓存最多约 24 MiB，按槽位覆盖。缓存文件只含摘要及数值、布尔值或缺值，不保存脚本、账户标识、绘图或实时状态。回放、警报计算和授权指标不使用这项缓存。
- 切回最近看过的品种或周期时，同一图表会尝试恢复普通指标的空闲会话。行情源、日历、历史版本、指标和行情不匹配时重新计算。仅切换下单账户且行情源未变时，实时指标继续计算。含跨周期请求、盘中持久变量、绘图对象等状态的指标仍采用原有加载方式。
- 当脚本为跨周期请求指定 `calc_bars_count` 时，开出新柱可能使目标历史窗口移动。引擎在确认目标行情、时段和收线边界未变时，可从主图末段续算，并重新计算原末柱及上一根已确认历史柱。目标历史发生变化、同周期请求跟随主图滑动、返回可变集合或依赖盘中目标状态时，保留完整重算。实时收线仍执行脚本的收线分支。
- 对可验证的同品种固定日内周期请求，最近的历史修正和补柱可从尾段检查点重算。回放向前时，上一根末柱会按历史状态重新计算。回拨、前视请求或依赖数据不一致时会重新校验并按需重建。
- 更新本地库时，只有依赖受到影响的图表指标需要重启。无关版本或未调用函数中的视口读取不会单独触发重算。
- 同一行情源下的图表可共享只读行情快照，匹配的预热历史请求合并加载。各指标单独维护变量、绘图和实时回滚状态。
- 指标源码及其库版本一致时，添加、编辑、图表和回放可共用内存中的编译结果。一个指标可以复用相同行情和收线状态上的跨周期结果。回放先按播放时刻截取数据，再检查缓存。使用当前时钟或日历聚合的跨周期计算会重新执行。
- 常规脚本初次计算使用最近至多 **5,000 根已加载 K 线**。需要会话基线的矩阵脚本可预热更早历史。`bar_index` 从计算样本的第一根算起。实时 K 线更新从前一根收线状态重新执行，保留 `varip`，并回滚尚未确认的普通变量、数组、基础映射、矩阵、自定义对象和绘图；不同脚本在受限的后台线程中独立计算。`barstate.isnew/isrealtime/ishistory/isconfirmed/islastconfirmedhistory` 区分接收到的历史和实时更新。当前券商接口提供的是图表 K 线快照，可能合并或丢失中间更新；`varip` 只统计软件实际处理的更新，不能保证逐笔一致。最新 K 线是否收线仍结合行情时间或新 K 线推断；数据断流时确认可能延迟。隐藏已运行的指标时保留其增量计算状态。行情按原顺序追加时会复用已提交状态并计算新柱。同周期回放可复用历史前缀，推进时同时重算原先的最后一根。早期历史修正、预热窗口移动或无法确认跨周期数据是否一致时，按当前行情重建。为保持状态，顺序追加可暂保留最多 256 根超出历史窗口的旧柱。数据源没有成交量时 `volume` 为 `na`。
- 运行时在已收线的 K 线之间分批回收不再引用的数组、坐标、自定义对象和集合。历史引用、切片的源数组及保存在其他对象中的数据会保留。一个数组最多 20,256 个元素，每次脚本执行的数组共享 100,000 个元素的预算。单根 K 线内的大量分配、累积保留的历史或过长的循环仍可能触发限制。数组容量不会增加默认加载的行情根数或技术函数周期上限。
- Pine 按当前柱实际读取的低周期 K 线增加计算额度。普通历史柱基础额度为 25,000，超长脚本为 125,000。每根低周期 K 线增加 320 个计算单位，单柱最多 500,000，最后一柱保留 500,000。按品种、周期和交易时段去重，同一请求的多列数组或同一来源的重复读取只计一次。低周期估算的足迹图也按实际采用的 K 线计数。缺失、回放尚未揭示、等周期及更高周期的数据不增加额度。设置更大的历史根数不会预先增加额度。
- 一次脚本计算（包括跨周期的表达式和实时更新中的分支）共用 250,000,000 个计算单位和 60 秒超时。每次图表更新重新计量，运行期间会定期检查取消和超时。循环、重复请求和绘图参数求值仍消耗计算量。重复设置相同属性时保留原绘图对象，实际更改仍可由脚本立即读回。
- 每份源码最多 262,144 个字符和 65,536 个词法记号，不单独限制行数。每个指标最多 64 个绘图调用，每类线、矩形和标签可配置至 500 个对象。常用 `ta.*` 周期为 1–5,000，基础状态调用实例最多 256 个。普通指标可在「输入 → 计算根数」中指定最多 20,000 根已加载历史，`0` 使用默认历史。历史预热按单根 K 线检查计算量，单柱超限会报告出错行。各图表周期各自预热，实时更新可复用上一根已收线状态。绘图非常密集时会省略部分几何或文字，极端价格也不会拉伸主图交易价格轴。可用 `show_last` 或减少对象数量。保存时会显示语法或不支持调用的行号，依赖行情才出现的运行错误显示在图表上，其他指标照常工作。

`map` 和 `matrix` 目前仅支持构造及部分读取、写入、复制方法。部分复杂类型与限定符组合仍待支持。

## Pine v6 内置 API 清单

回归清单按 2026-12-07 的 [Pine v6 参考手册](https://www.tradingview.com/pine-script-reference/v6/) 记录 248 个名称。同一名称的函数重载和变量写法计一次。CI 检查编译器登记和构造器别名，并运行数组、矩阵、表格和图表环境样例。

| 命名空间 | 数量 | 本版验证 |
| --- | ---: | --- |
| `ta.*` | 67 | 函数、序列变量及 `ta.median()` 的整数重载 |
| `math.*` | 28 | 全函数和常量的 TradingView 日志回归 |
| `array.*` | 55 | 搜索、排序字段、百分位、标准化、协方差、逻辑聚合、表格引用 |
| `matrix.*` | 49 | 拼接、重排、统计、结构判断、LU 分解、伪逆、秩和特征分解 |
| `table.*` | 23 | `table.all`、表格属性及单元格属性更新 |
| `chart.*` | 17 | 图表类型、颜色、可见区间和 `chart.point` |
| `session.*` | 9 | 已加载行情的 CME 电子时段与 RTH 子会话 |

### Pine v6 平均 K 线与运行模式

在时间图表上，脚本可用 `ticker.heikinashi(syminfo.tickerid)` 生成平均 K 线代码，再用 `request.security` 或 `request.security_lower_tf` 请求。例子同时读取当前品种 5 分钟的平均 K 线与原始收盘价。

```pine
//@version=6
indicator("5m prices", overlay = true)
ha = ticker.heikinashi(syminfo.tickerid)
[haOpen, haClose] = request.security(ha, "5", [open, close])
rawClose = request.security(ticker.standard(ha), "5", close)
plot(haOpen, "HA open", color.gray)
plot(haClose, "HA close", color.blue)
plot(rawClose, "Close", color.orange)
```

按目标周期和交易时段取得原始行情，按回放时钟截断后，才计算平均 K 线。首根开盘价取可用历史首根原始开收均值，其后取上一根合成开收均值。递推时保留小数，成交量沿用原始值。若平台历史起点或会话不同，初始值可能不同。只有明确请求的价格序列使用合成值，委托、报价与警报触发价仍使用实际行情。

`ticker.renko`、`ticker.kagi`、`ticker.linebreak` 和 `ticker.pointfigure` 可构造独立的图表代码，并与 `ticker.standard`、`ticker.modify` 和 `ticker.inherit` 配合使用。Renko 的 `source` 传入字符串 `"Close"` 或 `"OHLC"`，点数图使用 `"hl"` 或 `"close"`。读取这些图形的价格时，运行环境需提供相同品种、周期、时段和构图参数的柱数据。缺少对应数据源时脚本明确报错。已有数据源但尚未收线时返回缺值。同一时间段内形成的多个砖块按数据源顺序保留。

用 `runtime.calculation.mode == runtime.calculation.mode.alert` 判断当前是否为独立警报计算。普通图表及回放使用 `runtime.calculation.mode.chart`。同品种警报可在请求的品种位置直接写 `ticker.heikinashi(syminfo.tickerid)`。警报仍限制跨品种和无法静态确定品种的请求。

`display.pine_screener` 可与其他显示标志加减组合。只设置该标志时保留计算，图表、读数区和状态行均不显示该曲线。UniTrading 不会把指标数据发送到外部筛选器。

滚动和缩放图表会重新执行读取可见区间的脚本。图表类型读取普通和平均 K 线的显示样式，指标的价格输入使用行情源的原始 OHLC。Pine 在应用内运行于时间周期图表。CME 会话按本地时区的交易时段模板计算，节假日和临时提前收盘需要行情源提供对应日历。

矩阵特征向量的符号和复共轭对的相位按分解结果定义。测试通过矩阵乘积复核特征向量，并用重建误差核对矩形矩阵的伪逆。

```bash
./gradlew :composeApp:desktopTest --tests '*PineBuiltinCoverageTest'
```

## Math 数值回归

Math 回归覆盖 Pine v6 的 24 个函数和 4 个常量。基准来自 TradingView Pine 日志，使用确定性的输入、缺值、动态求和窗口、固定种子及 `BINANCE:DOGEUSDT` 的 `0.00001` 最小跳动。测试同时检查返回类型、命名参数、4,096 个位置参数、`precision` 的 0–100 范围、库常量表达式和实时回滚。`math.sum()` 按最近的有效样本求和，周期上限为 5,000。动态窗口复用已累加的样本分组，长历史测试覆盖缓冲区回卷。

在 PR33 的 Windows 预览 CI 中运行同一套回归。可在本地单独运行。

```bash
./gradlew :composeApp:desktopTest --tests '*PineMathConformanceTest'
```

## 原生 TA 数值对照

测试清单覆盖 59 个函数和 10 个序列变量，合计 113 个输出序列。测试分别核对首次预热、`na`、命名参数和常用重载、`request.security()` 内的运行、同柱重复更新和收线后的状态。

```bash
./gradlew :composeApp:desktopTest --tests '*PineTaConformanceTest'
UNITRADING_TA_EXPORT_DIR="$PWD/ta69-probes" \
  ./gradlew :composeApp:desktopTest --tests '*PineTaTradingViewTest' --rerun
```

把生成的 `.pine` 添加到 TradingView 日线图。建议用普通 K 线和整数成交量品种。周线版在日线图内请求 `1W`。从 Pine 日志的设置菜单选择「下载日志」，保留从第 0 根起连续的全部记录。分钟图盘中测试可开启脚本的 **Include open-bar updates**。

```bash
UNITRADING_TA_TRADINGVIEW_LOG="/path/to/tradingview-logs.csv" \
  UNITRADING_TA_CHART_MINUTES=1440 \
  ./gradlew :composeApp:desktopTest --tests '*PineTaTradingViewTest' --rerun
```

日线和周线优先用 `-clean.pine` 核对完整行情。缺值版会报告两种分位数和 `ta.rci()` 在部分缺值窗口的差异。日志比较携带本次输入 OHLCV，记录平台输出和对应柱号，也单独核对同一批盘中快照的增量计算与重新计算。

每条输出序列必须有至少一个有限的 TradingView 参考值。缺少参考 CSV 时，JVM 测试会明确标记跳过。完整 API 清单、状态和复现命令见 [Pine v6 API Coverage Phase 2](pine-v6-coverage/README.md)。

## 品种与会话信息

- `syminfo.pointvalue` 和 `syminfo.mincontract` 读取券商期货规格。已保存的美元期货旧规格可由每跳价值、价格刻度及最小张数恢复。缺少可靠规格时返回 `na`。品种类型和交易所共同决定是否使用 CME 会话模板。
- `syminfo.minmove / syminfo.pricescale` 等于 `syminfo.mintick`。分子和分母使用券商价格编码。相同最小跳动的两套行情可能使用不同的整数对。
- `syminfo.ticker` 和 `syminfo.tickerid` 沿用券商品种标识。用 `syminfo.root` 和 `syminfo.prefix` 分别读取根代码和前缀。跨品种请求也能解析已识别的首月连续合约别名，例如 `@ES`、`ES1!` 和 `CME_MINI:ES1!`。`syminfo.main_tickerid` 和 `timeframe.main_period` 在跨周期和嵌套请求中保持脚本主上下文。
- 对使用 CME 模板的期货，`syminfo.session` 在电子盘返回 `regular`，在图表日内常规时段返回 `us_regular`。会话首尾柱和截短柱使用图表时段边界。回放停在时段中间时，当前最右柱仍按会话边界判断。会话布尔值在历史缺值处返回 `false`。
- 会话边界目前采用芝加哥时区的标准周历和图表 RTH 模板。已识别的 CME 期货可通过 `ticker.new()`、`ticker.modify()` 或 `ticker.inherit()` 请求电子盘和美盘常规时段。逐品种节假日、提前收市和股票盘前盘后仍依赖可用的券商行情。`timeframe.isticks` 在现有时间柱上返回 `false`。
