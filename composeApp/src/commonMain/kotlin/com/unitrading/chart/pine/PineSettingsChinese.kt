package com.unitrading.chart.pine

/** Localize the settings UI while leaving script names, option values, and source code intact. */
internal fun pineChineseSetting(text: String): String {
    val key = text.trim().lowercase()
    pineSettingLabels[key]?.let { return it }
    val common = pineChineseText(text)
    if (common != text) return common
    numberedPineSetting.matchEntire(key)?.let { match ->
        val name = match.groupValues[1]
        val label = pineSettingLabels[name] ?: pineChineseText(name)
        if (label != name) return "$label ${match.groupValues[2]}"
    }
    levelPineSetting.matchEntire(key)?.let { match ->
        val label = pineLevelSettingLabels.getValue(match.groupValues[1])
        val sign = if (match.groupValues[2].isEmpty()) "" else "−"
        val ratio = match.groupValues[3].replace('_', '.')
        return "$sign$ratio $label"
    }
    maPineSetting.matchEntire(key)?.let { match ->
        val parameter = pineChineseText(match.groupValues[2])
        return "均线 ${match.groupValues[1]} $parameter"
    }
    pivotPineSetting.matchEntire(key)?.let { match ->
        val level = if (match.groupValues[1] == "s") "支撑" else "阻力"
        val number = match.groupValues[2]
        return if (match.groupValues[3] == "show") "显示$level $number" else "$level $number 颜色"
    }
    pivotPairPineSetting.matchEntire(key)?.let { return "支撑 ${it.groupValues[1]}／阻力 ${it.groupValues[2]}" }
    mtfPineSetting.matchEntire(key)?.let { return "多周期 ${it.groupValues[1]}" }
    return text
}

private val numberedPineSetting = Regex("""(.+?)\s*#(\d+)""")
private val levelPineSetting = Regex("""(color|show|style|value|width)_(neg_)?([0-9]+(?:_[0-9]+)?)""")
private val maPineSetting = Regex("""ma(\d+)_(length|source|type)""")
private val pivotPineSetting = Regex("""([rs])(\d+)(show|color)input""")
private val pivotPairPineSetting = Regex("""s(\d+)\s*/\s*r(\d+)""")
private val mtfPineSetting = Regex("""mtf\s*(\d+)""")
private val pineLevelSettingLabels = mapOf(
    "color" to "颜色", "show" to "显示", "style" to "线型", "value" to "数值", "width" to "线宽",
)

private val pineSettingLabels = mapOf(
    "all drawing lines" to "全部绘图线条",
    "all box borders" to "全部矩形边框",
    "horizontal line" to "水平线",
    "plot" to "绘图",
    "candle" to "K 线",
    "bar" to "美国线",
    "zero" to "零轴",
    "bollinger bars wicks" to "布林 K 线影线",
    "bollinger bars body" to "布林 K 线实体",
    "exponential moving average" to "指数移动平均 (EMA)",
    "simple moving average" to "简单移动平均 (SMA)",
    "moving average convergence divergence" to "指数平滑异同平均 (MACD)",
    "%d length" to "%D 周期",
    "%d smoothing" to "%D 平滑周期",
    "%k length" to "%K 周期",
    "%k smoothing" to "%K 平滑周期",
    "absolute" to "绝对值",
    "adjust unconfirmed" to "估算未收线成交量",
    "adx smoothing" to "平均趋向指标平滑周期",
    "all" to "全部",
    "amex" to "美国证券交易所（AMEX）",
    "anchor period" to "锚定周期",
    "anchor timeframe" to "锚定周期",
    "arcx" to "纽约证券交易所 Arca（ARCX）",
    "atr coefficient (x)" to "真实波幅系数（x）",
    "atr length (p)" to "平均真实波幅周期（p）",
    "atr multiplier" to "平均真实波幅倍数",
    "auto" to "自动",
    "average true range" to "平均真实波幅",
    "background transparency" to "背景透明度",
    "bandmult_1" to "带宽倍数 1",
    "bandmult_2" to "带宽倍数 2",
    "bandmult_3" to "带宽倍数 3",
    "bars to calculate" to "计算历史根数",
    "strict dynamic requests" to "严格检查动态请求",
    "bands calculation mode" to "通道计算方式",
    "bands multiplier" to "通道带宽倍数",
    "bands settings" to "通道设置",
    "bands style" to "通道样式",
    "base line length" to "基准线周期",
    "basis ma type" to "基准线均线类型",
    "bearish color" to "看跌颜色",
    "biyearly" to "每两年",
    "border and fill colors" to "边框和填充颜色",
    "both" to "两侧",
    "bottom" to "底部",
    "bullish color" to "看涨颜色",
    "buy" to "买入",
    "calculate divergence" to "计算背离",
    "calculate projected pivots" to "计算预测枢轴",
    "calculation mode" to "计算方式",
    "camarilla" to "卡玛利拉枢轴",
    "cci 14 length" to "CCI 14 周期",
    "cci turbo length" to "快速 CCI 周期",
    "centered" to "居中",
    "century" to "世纪",
    "channel settings" to "通道设置",
    "classic" to "经典",
    "close gaps partially" to "允许部分回补缺口",
    "colstrongbuy" to "强烈买入颜色",
    "colstrongsell" to "强烈卖出颜色",
    "colordownbackgroundinput" to "下跌背景颜色",
    "colorlower" to "下沿颜色",
    "colorupbackgroundinput" to "上涨背景颜色",
    "conversion line length" to "转换线周期",
    "cumulative" to "累计",
    "d" to "%D 参数",
    "daily" to "每日",
    "decade" to "十年",
    "decennially" to "每十年",
    "depth" to "枢轴深度",
    "deviation" to "偏差",
    "di length" to "趋向指标周期",
    "display cumulative volume" to "显示累计成交量",
    "display reversal price" to "显示反转价",
    "display reversal price change" to "显示反转价变动",
    "display settings" to "显示设置",
    "displayed name" to "显示名称",
    "dividends" to "分红",
    "divisor" to "除数",
    "dj" to "道琼斯（DJ）",
    "dm" to "DM 市场",
    "down gaps" to "向下跳空",
    "draw session open and close lines" to "绘制时段开盘和收盘线",
    "earnings" to "财报",
    "ema length" to "指数移动平均周期",
    "er length" to "效率比率周期",
    "exchange" to "交易所",
    "exponential" to "指数",
    "extend" to "延伸",
    "extend left" to "向左延伸",
    "extend lines left" to "向左延伸线段",
    "extend lines right" to "向右延伸线段",
    "fibonacci" to "斐波那契",
    "first session" to "第一时段",
    "headers" to "表头",
    "hide vwap on 1d or above" to "日线及更高周期隐藏加权均价",
    "highest expansion length" to "最大扩张回看根数",
    "huge" to "特大",
    "increment" to "增量",
    "indicator timeframe" to "指标周期",
    "inside" to "内部分叉",
    "jaw length" to "鳄鱼下颚周期",
    "jaw offset" to "鳄鱼下颚偏移",
    "k" to "%K 参数",
    "labelcolorh" to "高点标签颜色",
    "labelcolorl" to "低点标签颜色",
    "labels" to "标签",
    "labels position" to "标签位置",
    "lagging span" to "迟行线",
    "leading span b length" to "先行线 B 周期",
    "length 1" to "周期 1",
    "length 2" to "周期 2",
    "length left / right" to "左右回看根数",
    "levelsformat" to "价位显示格式",
    "limit max gap trail length (bars)" to "限制缺口最长延伸根数",
    "limitboxlengthintinput" to "缺口最长延伸根数",
    "line color" to "线条颜色",
    "lips length" to "鳄鱼唇线周期",
    "lips offset" to "鳄鱼唇线偏移",
    "long bb length" to "长周期布林带根数",
    "long length" to "长周期",
    "long ma length" to "长均线周期",
    "long rci length" to "长周期 RCI 根数",
    "long roc length" to "长周期变化率根数",
    "lower deviation" to "下沿偏差",
    "lowermultinput" to "下沿倍数",
    "lowest contraction length" to "最大收缩回看根数",
    "ma" to "均线",
    "mas" to "移动平均线",
    "max number of gaps" to "最多显示的缺口数",
    "max of lookback range" to "最大回看根数",
    "max value" to "最大值",
    "median length" to "中位数周期",
    "median line" to "中轴线",
    "median source" to "中位数数据来源",
    "medianstyle" to "中轴线线型",
    "medianwidth" to "中轴线线宽",
    "middle" to "中部",
    "middle length" to "中周期",
    "middle rci length" to "中周期 RCI 根数",
    "min of lookback range" to "最小回看根数",
    "modified schiff" to "修正希夫",
    "month" to "月",
    "monthly" to "每月",
    "multiplier" to "倍数",
    "nasdaq" to "纳斯达克（NASDAQ）",
    "number of pivots back" to "回看枢轴数",
    "nyse" to "纽约证券交易所（NYSE）",
    "offset" to "偏移",
    "original" to "原始分叉",
    "oscillator ma type" to "振荡值均线类型",
    "oscillators" to "振荡指标",
    "p" to "枢轴参数",
    "percent" to "百分比",
    "percentage" to "百分比",
    "pivot high" to "高枢轴",
    "pivot legs" to "枢轴确认总根数",
    "pivot lookback left" to "枢轴左侧回看根数",
    "pivot lookback right" to "枢轴右侧回看根数",
    "pivot low" to "低枢轴",
    "pivots timeframe" to "枢轴计算周期",
    "plot bearish" to "绘制看跌背离",
    "plot bullish" to "绘制看涨背离",
    "plot confirmed ratings only" to "仅绘制已确认的评级",
    "plot hidden bearish" to "绘制隐藏看跌背离",
    "plot hidden bullish" to "绘制隐藏看涨背离",
    "pricediffinput" to "价差显示方式",
    "price deviation for reversals (%)" to "反转价格偏差（%）",
    "pshowinput" to "显示中心枢轴",
    "quarter" to "季度",
    "quarterly" to "每季度",
    "quinquennially" to "每五年",
    "range" to "振幅",
    "rating is based on" to "评级依据",
    "rci length" to "秩相关指标周期",
    "regular" to "常规",
    "reverse" to "反向",
    "rightlenh" to "高点右侧根数",
    "rightlenl" to "低点右侧根数",
    "roc length" to "变化率周期",
    "rsi period" to "相对强弱指标周期",
    "rsi settings" to "相对强弱指标设置",
    "rsi source" to "相对强弱指标数据来源",
    "schiff" to "希夫",
    "second session" to "第二时段",
    "sell" to "卖出",
    "session color" to "时段颜色",
    "session time" to "时段时间",
    "session timezone" to "时段时区",
    "short bb length" to "短周期布林带根数",
    "short length" to "短周期",
    "short ma length" to "短均线周期",
    "short rci length" to "短周期 RCI 根数",
    "short roc length" to "短周期变化率根数",
    "show labels" to "显示标签",
    "show levels" to "显示价位",
    "show mtf" to "显示多周期",
    "show next 4 hr pivot" to "显示下个 4 小时枢轴",
    "show next day (8 hr) pivot" to "显示下一交易日（8 小时）枢轴",
    "show next month pivot" to "显示下月枢轴",
    "show next week pivot" to "显示下周枢轴",
    "show pearson's r" to "显示皮尔逊相关系数",
    "show prices" to "显示价格",
    "show session" to "显示交易时段",
    "show session names" to "显示时段名称",
    "show average price per session" to "显示各时段均价",
    "show tick range for each session" to "显示各时段振幅（最小跳动数）",
    "sigma" to "高斯权重参数",
    "signal length 1" to "信号周期 1",
    "signal length 2" to "信号周期 2",
    "signal line length" to "信号线周期",
    "signal ma type" to "信号线均线类型",
    "size" to "大小",
    "sma length" to "简单移动平均周期",
    "splits" to "拆股",
    "standard deviation" to "标准差",
    "start" to "起始值",
    "stddev" to "标准差",
    "stochastic length" to "随机指标周期",
    "stop length (q)" to "止损回看周期（q）",
    "symbol" to "品种",
    "table settings" to "表格设置",
    "tablexposinput" to "表格水平位置",
    "teeth length" to "鳄鱼牙齿周期",
    "teeth offset" to "鳄鱼牙齿偏移",
    "text" to "文字",
    "text color / label color" to "文字与标签颜色",
    "third session" to "第三时段",
    "top" to "顶部",
    "traditional" to "传统",
    "triyearly" to "每三年",
    "true range" to "真实波幅",
    "up gaps" to "向上跳空",
    "updown length" to "涨跌确认根数",
    "upper deviation" to "上沿偏差",
    "uppermultinput" to "上沿倍数",
    "us total" to "美国市场合计",
    "use custom timeframe" to "自定义计算周期",
    "use daily-based values" to "使用日线数据计算",
    "use exponential ma" to "使用指数移动平均",
    "values" to "数值",
    "vwap settings" to "成交量加权均价设置",
    "waning moon" to "亏月",
    "waxing moon" to "盈月",
    "week" to "周",
    "weekly" to "每周",
    "wma length" to "加权移动平均周期",
    "woodie" to "伍迪枢轴",
    "year" to "年",
    "yearly" to "每年",
)

internal val pineSettingHelp = mapOf(
    "When the DPO is centered, the DPO line stays offset towards the left. When it is not centered, it shifts back to the right to match current price." to
        "开启居中后，去趋势价格振荡线向左移动。关闭后，振荡线移回右侧，与当前价格对齐。",
    "Only allow requests already evaluated on historical bars during realtime updates." to
        "实时更新时仅允许使用已在历史 K 线上执行过的请求上下文和表达式。",
    "The time period to be used in calculating the ADX which has a smoothing component." to
        "设置平均趋向指标的平滑周期。",
    "The time period to be used in calculating the DI (Directional Indicator)." to
        "设置趋向指标的计算周期。",
    "When not selected, the indicator uses intraday data instead of EOD data on intraday charts. If the chart includes data from extended hours, the pivot level calculation takes that data into account. If intraday OHLC values differ from EOD values (normal for stocks), the calculated pivot levels will also differ." to
        "关闭后，日内图使用日内数据计算枢轴。图表包含盘前盘后行情时，这些数据也会参与计算。若日内开高低收与正式日线不同，枢轴也会不同。",
    "When Chart Timeframe >= `Anchor Timeframe`, the indicator will use last `Length` bars in its calculations." to
        "图表周期达到或超过锚定周期时，使用最近指定根数的 K 线计算。",
    "If checked, the volume on bars that have not yet closed will be adjusted based on the previous volume data for the current session, extrapolating the volume at the end of the period." to
        "开启后，依据本时段此前的成交量，估算未收线 K 线在收线时的成交量。",
    "If enabled and the indicator's timeframe is higher than the chart's, the plotted rating and alert conditions update only after a bar on that timeframe is confirmed. Otherwise, they also update during open bars on the timeframe. Does not affect the table display." to
        "开启后，指标周期高于图表周期时，图上的评级和提醒条件等该周期 K 线收盘后才更新。关闭后，未收线时也会更新。表格显示不受影响。",
    "The session's time zone, specified in either GMT notation (e.g., 'GMT-5') or as an IANA time zone database name (e.g., 'America/New_York'). We recommend the latter since it includes other time-related changes, such as daylight savings." to
        "交易时段的时区，支持 GMT 格式（如 GMT-5）和 IANA 时区名称（如 America/New_York）。IANA 时区会随夏令时等规则调整。",
    "The indicator scans lower timeframe data to approximate Up/Down volume.  By default, the timeframe is chosen automatically. These inputs override this with a custom timeframe. \n\nHigher timeframes provide more historical data, but the data will be less precise." to
        "用低周期行情估算上涨和下跌成交量。系统默认自动选择周期，也可手动指定。\n\n采用较高的周期可覆盖更长的历史，估算精度会降低。",
    "Determines the units used to calculate the distance of the bands. When 'Percentage' is selected, a multiplier of 1 means 1%." to
        "选择通道带宽的计算单位。按百分比计算时，倍数 1 表示 1%。",
    "0.00001 - 100" to
        "允许范围为 0.00001–100。",
    "Specifies the total number of bars required to confirm a pivot point. The required number of left and right bars is half this value, rounded down as necessary." to
        "确认一个枢轴所需的总根数。左侧与右侧各使用该值的一半，向下取整。",
    "If selected, the indicator searches for projected pivots that are not yet confirmed on realtime bars. When a valid projection is identified, the Zig Zag updates its structure immediately, then draws a temporary dashed line to show the projected point.\n\nIf not selected, the Zig Zag updates its structure only when a new pivot point is confirmed, and it does not search for or display projected pivots." to
        "开启后，在实时 K 线中查找尚未确认的枢轴。找到有效预测点后，立即更新结构，并用临时虚线标出预测点。\n\n关闭后，只在确认新枢轴时更新结构。",
    "Controls tradeoff between smoothness (closer to 1) and responsiveness (closer to 0)." to
        "调节平滑程度和响应速度。越接近 1 越平滑，越接近 0 响应越快。",
    "This element is a standard deviation that is applied to the combo line in order for it to appear more sharp." to
        "控制高斯权重分布，从而改变均线响应的敏锐程度。",
    "The minimum number of bars that will be taken into account when calculating the indicator." to
        "指标计算时纳入的最少 K 线根数。",
    "Deviation is a multiplier that affects how much the price should deviate from the previous pivot in order for the bar to become a new pivot." to
        "偏差倍数决定价格必须偏离上一个枢轴多少，当前 K 线才会成为新的枢轴。",
    "The time period to be used in calculating the MA which creates the base for the Upper and Lower Bands." to
        "计算布林带中轨均线的周期。",
    "Determines the type of Moving Average that is applied to the basis plot line." to
        "选择用作布林带中轨的均线类型。",
    "Determines what data from each bar will be used in calculations." to
        "选择每根 K 线中参与计算的价格数据。",
    "The number of Standard Deviations away from the MA that the Upper and Lower Bands should be." to
        "布林带上下轨距中轨的标准差倍数。",
    "Changing this number will move the Bollinger Bands either Forwards or Backwards relative to the current market." to
        "将布林带整体向前或向后移动指定根数。",
    "The time period to be used in calculating the SMA which creates the base for the Upper and Lower Bands" to
        "计算布林带中轨简单移动平均的周期。",
    "The number of Standard Deviations away from the SMA that the Upper and Lower Bands should be." to
        "布林带上下轨距简单移动平均线的标准差倍数。",
    "The Highest Expansion plot displays the highest value that BBW had in the last N bars, where N is the length specified by this input." to
        "最大扩张线显示指定回看范围内布林带带宽的最高值。",
    "The Lowest Contraction plot displays the lowest value that BBW had in the last N bars, where N is the length specified by this input." to
        "最大收缩线显示指定回看范围内布林带带宽的最低值。",
    "Only applies when 'SMA + Bollinger Bands' is selected. Determines the distance between the SMA and the bands." to
        "选用「简单移动平均与布林带」时，设置上下轨距均线的距离。",
    "The indicator scans lower timeframe data to approximate Net volume. By default, the timeframe is chosen automatically. These inputs override this with a custom timeframe. \n\nHigher timeframes provide more historical data, but the data will be less precise." to
        "用低周期行情估算净成交量。系统默认自动选择周期，也可手动指定。\n\n采用较高的周期可覆盖更长的历史，估算精度会降低。",
    "Calculating divergences is needed in order for divergence alerts to fire." to
        "开启后计算背离，背离提醒条件才能生效。",
)
