package com.unitrading.chart.pine

/** Translate display text only. Settings and script comparisons continue to use the original strings. */
internal fun pineChineseText(text: String): String = pineLabels[text.trim().lowercase()] ?: text
internal fun pineChineseHelp(text: String): String = pineHelp[text] ?: pineSettingHelp[text] ?: pineChineseText(text)
internal val PineInputSpec.chineseTitle: String get() = pineChineseSetting(title)

internal fun PineInputSpec.optionLabel(raw: String, label: String = raw): String {
    if (raw.isEmpty()) return "当前周期"
    val frame = if (kind == PineInputKind.TIMEFRAME || title.contains("timeframe", ignoreCase = true)) pineParseResolution(raw) else null
    if (frame != null) return when (frame.unit) {
        PineResolutionUnit.SECOND -> "${frame.count} 秒"
        PineResolutionUnit.MINUTE -> if (frame.count % 60 == 0) "${frame.count / 60} 小时" else "${frame.count} 分钟"
        PineResolutionUnit.DAY -> "${frame.count} 日"
        PineResolutionUnit.WEEK -> "${frame.count} 周"
        PineResolutionUnit.MONTH -> "${frame.count} 月"
    }
    return pineChineseSetting(label)
}

/** Script-generated chart labels can include values assembled at runtime. */
internal fun pineChineseDrawingText(text: String): String {
    if (text.none { it in 'A'..'Z' || it in 'a'..'z' }) return text
    val direct = pineChineseText(text)
    if (direct != text || text.isEmpty()) return direct
    val parts = text.split(' ', limit = 3)
    if (parts.size < 2) return text
    return when (parts[0]) {
        "RAID", "raid", "hit" -> {
            val level = pineChineseText(parts[1])
            if (parts.size != 2 || level == parts[1]) text else when (parts[0]) {
                "RAID" -> "扫单 $level"
                "raid" -> "未激活扫单 $level"
                else -> "触及 $level"
            }
        }
        "iFVG", "RTN" -> {
            val side = pineChineseText(parts[1])
            val suffix = when (parts.getOrNull(2)) {
                null -> ""
                "(outside window)" -> "（时段外）"
                else -> return text
            }
            if (side == parts[1]) text else (if (parts[0] == "iFVG") "缺口反转" else "收回价位") + " $side$suffix"
        }
        else -> if (parts.size == 2 && parts[1] == "FVG") {
            val period = when {
                parts[0].endsWith('m') -> parts[0].dropLast(1).toIntOrNull()?.let { "$it 分钟" }
                parts[0].endsWith('h') -> parts[0].dropLast(1).toIntOrNull()?.let { "$it 小时" }
                parts[0].endsWith('D') -> parts[0].dropLast(1).toIntOrNull()?.let { "$it 日" }
                else -> null
            }
            period?.let { "$it 缺口" } ?: text
        } else text
    }
}

private val pineLabels = mapOf(
    "01. sessions (america/new_york)" to "01. 交易时段（纽约时间）",
    "ny levels" to "纽约时段高低点",
    "london levels" to "伦敦时段高低点",
    "asia levels" to "亚洲时段高低点",
    "nysess" to "纽约时段",
    "losess" to "伦敦时段",
    "assess" to "亚洲时段",
    "ny raids arm" to "纽约扫单激活反转",
    "london raids arm" to "伦敦扫单激活反转",
    "asia raids arm" to "亚洲扫单激活反转",
    "show session boxes" to "显示时段区间",
    "session box transparency" to "时段区间透明度",
    "keep drawings for n sessions per type" to "每类保留的历史时段数",
    "02. levels (liquidity lines)" to "02. 流动性价位",
    "show level lines" to "显示价位线",
    "show raid / hit labels" to "显示扫单与触及标签",
    "untouched levels kept live per session type" to "每类保留的未触及价位数",
    "03. raid + trigger" to "03. 扫单与触发",
    "trigger after a raid" to "扫单后的触发条件",
    "ifvg inversion" to "缺口反转",
    "return through level" to "收盘穿回价位",
    "min raid beyond level (points)" to "最小扫单越界距离（点）",
    "trigger window after raid (minutes)" to "扫单后触发窗口（分钟）",
    "active entry window (ny tz)" to "进场时段（纽约时间）",
    "02b. equal highs / lows (eqh-eql)" to "02b. 等高点与等低点",
    "track equal highs / lows" to "跟踪等高点与等低点",
    "tolerance (points)" to "匹配容差（点）",
    "minimum bars before an equal match" to "匹配前最少间隔根数",
    "raids of eqh/eql also arm" to "等高或等低扫单也激活反转",
    "eqh/eql color" to "等高与等低颜色",
    "04. fair value gaps" to "04. 公允价值缺口",
    "minimum fvg size (points)" to "最小缺口宽度（点）",
    "fvg fill rule (gap death)" to "缺口回补规则",
    "body close through" to "实体收盘穿过",
    "wick through" to "影线穿过",
    "fvgs eligible from n bars before raid" to "扫单前可纳入的缺口回看根数",
    "extend live gap boxes n bars" to "未回补缺口延伸根数",
    "keep inverted gap visible n bars" to "反转缺口保留根数",
    "show fvg boxes" to "显示缺口方框",
    "04b. higher-timeframe fvg confluence" to "04b. 高周期缺口共振",
    "require price inside a higher-tf fvg" to "要求价格进入高周期缺口",
    "gap timeframe" to "缺口周期",
    "show higher-tf gap boxes" to "显示高周期缺口方框",
    "higher-tf gap color" to "高周期缺口颜色",
    "transparency" to "透明度",
    "05. macro dealing range (premium/discount)" to "05. 区间溢价与折价",
    "show premium/discount zones" to "显示溢价区与折价区",
    "dealing range lookback (bars)" to "价格区间回看根数",
    "premium" to "溢价区",
    "discount" to "折价区",
    "06. swing points (fractals)" to "06. 摆动点与分形",
    "mark swing points" to "标记摆动点",
    "periods (bars each side)" to "左右两侧确认根数",
    "07. colors" to "07. 颜色",
    "ny" to "纽约",
    "new york" to "纽约",
    "london" to "伦敦",
    "asia" to "亚洲",
    "nyh" to "纽约高点",
    "nyl" to "纽约低点",
    "loh" to "伦敦高点",
    "lol" to "伦敦低点",
    "ash" to "亚洲高点",
    "asl" to "亚洲低点",
    "eqh" to "等高",
    "eql" to "等低",
    "reh" to "近高",
    "rel" to "近低",
    "bull fvg" to "多头缺口",
    "bear fvg" to "空头缺口",
    "premium top" to "溢价区上沿",
    "equilibrium" to "平衡位",
    "discount bottom" to "折价区下沿",
    "fair value gap" to "公允价值缺口",
    "supertrend" to "超级趋势",
    "up trend" to "上升趋势",
    "down trend" to "下降趋势",
    "atr length" to "平均真实波幅周期",
    "factor" to "倍数",
    "body middle" to "实体中点",
    "bollinger bands" to "布林带",
    "daily open and previous day high/low" to "日开盘价与前日高低点",
    "day starts at" to "交易日开始方式",
    "exchange session" to "交易所时段",
    "custom hour" to "自定义整点",
    "custom hour (0-23)" to "自定义整点（0–23）",
    "time zone of the custom hour" to "自定义整点时区",
    "shade a weekday" to "标记工作日",
    "monday" to "周一",
    "friday" to "周五",
    "america/new_york" to "纽约时间",
    "europe/london" to "伦敦时间",
    "asia/tokyo" to "东京时间",
    "europe/oslo" to "奥斯陆时间",
    "utc" to "协调世界时",
    "functions and methods" to "函数与方法示例",
    "band length" to "通道周期",
    "band width (x stdev)" to "通道宽度（标准差倍数）",
    "swing strength" to "摆动点强度",
    "macd = moving average convergence divergence" to "指数平滑异同平均",
    "rsi = relative strength index" to "相对强弱指标",
    "market dashboard" to "行情面板",
    "rsi length" to "相对强弱周期",
    "trend sma length" to "趋势均线周期",
    "session pulse v2" to "交易时段脉动",
    "pulse2" to "交易时段脉动",
    "sessions in the baseline" to "基准统计时段数",
    "sessions before readings show" to "开始显示读数的最少时段数",
    "rolling window (minutes)" to "滚动窗口（分钟）",
    "hot at (x usual)" to "活跃阈值（常态倍数）",
    "dead at (x usual)" to "冷清阈值（常态倍数）",
    "absorb: volume / range at least" to "吸收阈值（成交量与振幅之比）",
    "thin: range / volume at least" to "薄量阈值（振幅与成交量之比）",
    "momentum window (bars)" to "动量窗口根数",
    "chop below efficiency" to "震荡效率上限",
    "live needs efficiency at least" to "活跃所需最低效率",
    "state must hold (bars) before it shows" to "状态确认所需根数",
    "coil: range window (bars)" to "收敛区间窗口根数",
    "coil: narrowest of the last n bars" to "判断最窄区间的回看根数",
    "time zone of the blocks" to "各时段的时区",
    "room below (% of a usual block)" to "仍有空间阈值（占常态比例）",
    "spent at (% of a usual block)" to "空间耗尽阈值（占常态比例）",
    "read footprint delta" to "读取足迹成交量差",
    "ticks per footprint row" to "每个足迹分价档的最小跳动数",
    "one-sided at |delta| / volume of" to "单边阈值（成交量差绝对值占比）",
    "hot / live" to "活跃与有效趋势",
    "room" to "仍有空间",
    "spent / chop" to "空间耗尽与震荡",
    "absorb" to "吸收",
    "coil" to "收敛",
    "pane readout" to "显示副图读数",
    "mark 08:30 and 09:30 new york" to "标记纽约时间 08:30 和 09:30",
    "show single-bar volume pace dots" to "标记单根成交速度",
    "tint the pane by state" to "按状态给副图着色",
    "trend hub" to "趋势面板",
    "timeframe 1" to "周期一",
    "timeframe 2" to "周期二",
    "timeframe 3" to "周期三",
    "swing point actualisation bars" to "摆动点确认根数",
    "suspect trend weight" to "疑似趋势权重",
    "dealing-range modulation" to "区间调节系数",
    "wait for higher-tf bar close" to "等待高周期收线",
    "volume delta histogram" to "成交量差值柱状图",
    "positive delta color (buy)" to "正成交量差颜色（买入）",
    "negative delta color (sell)" to "负成交量差颜色（卖出）",
    "red columns grow downward" to "红色柱向下绘制",
    "show delta numbers" to "显示成交量差数值",
    "number color — positive delta" to "正差值文字颜色",
    "number color — negative delta" to "负差值文字颜色",
    "number size" to "数值字号",
    "number position" to "数值位置",
    "above column" to "柱体上方",
    "at the bottom" to "底部",
    "number gap above column (% of panel)" to "数值距柱体的间隔（占副图高度）",
    "height normalization" to "柱高归一化",
    "max column height (% of panel)" to "最大柱高（占副图高度）",
    "volume profile (free)" to "成交量分布",
    "vp" to "成交量分布",
    "lookback bars" to "历史回看根数",
    "profile rows" to "分价档数",
    "value area %" to "价值区比例",
    "profile width (bars)" to "分布宽度（根数）",
    "split buy/sell volume" to "区分买入与卖出成交量",
    "extend poc/vah/val left across lookback" to "向左延伸控制点与价值区边界",
    "accurate mode (intrabar data)" to "精细模式（柱内数据）",
    "profile" to "成交量分布",
    "value area" to "价值区",
    "buy volume" to "买入成交量",
    "sell volume" to "卖出成交量",
    "poc line" to "成交量控制点线",
    "vah/val lines" to "价值区上沿与下沿",
    "settings" to "设置",
    "general" to "常规",
    "inputs" to "输入",
    "style" to "样式",
    "visibility" to "可见范围",
    "colors" to "颜色",
    "visuals" to "显示",
    "display" to "显示",
    "options" to "选项",
    "parameters" to "参数",
    "signals" to "信号",
    "signal" to "信号",
    "length" to "周期",
    "period" to "周期",
    "periods" to "周期",
    "lookback" to "回看根数",
    "smoothing" to "平滑",
    "source" to "价格来源",
    "type" to "类型",
    "timeframe" to "周期",
    "session" to "交易时段",
    "position" to "位置",
    "corner" to "位置",
    "text size" to "字号",
    "line width" to "线宽",
    "overbought" to "超买",
    "oversold" to "超卖",
    "bb stddev" to "布林带标准差倍数",
    "calculate divergences" to "计算背离",
    "zone gradient" to "区间渐变",
    "histogram" to "柱状图",
    "signals (markers on price)" to "在主图标记信号",
    "buy close / buy open markers" to "买入平仓与买入开仓标记",
    "status table" to "状态表",
    "marker shape" to "标记形状",
    "marker size" to "标记大小",
    "triangle" to "三角形",
    "arrow" to "箭头",
    "label arrow" to "标签箭头",
    "circle" to "圆形",
    "diamond" to "菱形",
    "tiny" to "极小",
    "small" to "小",
    "normal" to "中",
    "large" to "大",
    "none" to "无",
    "sma" to "简单移动平均",
    "sma + bollinger bands" to "简单移动平均与布林带",
    "ema" to "指数移动平均",
    "rma" to "平滑移动平均",
    "smma (rma)" to "平滑移动平均",
    "wma" to "加权移动平均",
    "vwma" to "成交量加权移动平均",
    "rsi" to "相对强弱指标",
    "atr" to "平均真实波幅",
    "macd" to "指数平滑异同平均",
    "top right" to "右上",
    "top left" to "左上",
    "bottom right" to "右下",
    "bottom left" to "左下",
    "middle right" to "右中",
    "middle left" to "左中",
    "open" to "开盘价",
    "high" to "最高价",
    "low" to "最低价",
    "close" to "收盘价",
    "hl2" to "最高价与最低价均值",
    "hlc3" to "最高、最低与收盘价均值",
    "ohlc4" to "开、高、低、收均值",
    "hlcc4" to "高低价与两倍收盘价均值",
    "volume" to "成交量",
    "delta" to "成交量差",
    "long" to "做多",
    "short" to "做空",
    "bullish" to "看涨",
    "bearish" to "看跌",
    "neutral" to "中性",
    "trend" to "趋势",
    "accent" to "强调色",
    "up color" to "上涨颜色",
    "down color" to "下跌颜色",
    "fast length" to "快线周期",
    "slow length" to "慢线周期",
    "signal length" to "信号线周期",
    "fast" to "快线",
    "slow" to "慢线",
    "width" to "宽度",
    "threshold" to "阈值",
    "show signals" to "显示信号",
    "enable" to "启用",
    "left" to "左侧",
    "right" to "右侧",
    "center" to "居中",
    "solid" to "实线",
    "dashed" to "虚线",
    "arrow_left" to "左端箭头",
    "arrow_right" to "右端箭头",
    "arrow_both" to "双端箭头",
    "dotted" to "点线",
    "fast ema (shorter)" to "快线（较短周期）",
    "slow ema (longer)" to "慢线（较长周期）",
    "signal line" to "信号线",
    "appearance" to "外观",
    "calculation" to "计算",
    "levels" to "参考线",
    "divergences" to "背离",
    "timeframes" to "周期设置",
    "trend engine (l.a. little qualified-trend)" to "趋势判定（资格趋势模型）",
    "overbought / oversold" to "超买与超卖",
    "panel" to "面板",
    "column colors" to "柱体配色",
    "column normalization" to "柱高归一化",
    "1 · participation (relative volume)" to "1 · 市场参与度（相对成交量）",
    "2 · market state" to "2 · 市场状态",
    "3 · session blocks" to "3 · 交易时段",
    "4 · aggressor delta (footprint)" to "4 · 主动成交量差（足迹）",
    "5 · look" to "5 · 外观",
    "dif" to "差离线",
    "dea" to "信号线",
    "kdj" to "随机指标",
    "expma" to "指数移动平均",
    "boll" to "布林带",
    "vwap" to "成交量加权均价",
)

// The LiqSweep+iFVG input tooltips are matched by their exact original text. See the MIT license beside the test fixture.
private val pineHelp = mapOf(
    "Track the New York session's high and low as liquidity levels. The session window is set in the field to the right." to
        "用纽约交易时段的最高价和最低价追踪流动性价位。可在右侧调整起止时间。",
    "Track the London session's high and low as liquidity levels." to
        "用伦敦交易时段的最高价和最低价追踪流动性价位。",
    "Track the Asia session's high and low as liquidity levels. 20:00-01:00 crosses midnight; that is handled." to
        "用亚洲交易时段的最高价和最低价追踪流动性价位。20:00–01:00 为跨午夜时段。",
    "Which sessions' levels can ARM a reversal. This is SEPARATE from tracking above: a session stays tracked (its high/low still counts as a draw-on-liquidity pool) even when its raids do not arm.\n\nAll sessions arm by default; narrow this to focus the signal on the session levels you care about." to
        "选择哪些时段的扫单可以激活反转。各时段的高低点仍按上方的追踪开关记录。默认启用全部时段，可关闭部分时段以集中观察。",
    "Shade each session as a box whose top/bottom grow with the session's high/low while it is running, then freeze. Colors follow the per-session color inputs below." to
        "交易时段进行时，用方框跟随该时段高低点变化。收线后固定区间。颜色使用样式页中的各时段配色。",
    "Fill transparency of the session boxes: 0 = solid, 100 = invisible. The session tag text is drawn a step more opaque than the fill." to
        "设置时段方框填充的透明度，0 为实色，100 为全透明。标签文字比填充更醒目。",
    "History depth. Older session boxes and level lines beyond this count are deleted per session type, keeping the chart readable and under TradingView's drawing limits." to
        "控制每一种交易时段保留的历史深度。更早的时段方框和价位线会被清除。",
    "Each completed session leaves two horizontal lines: its high and its low. A line extends forward until its FIRST touch in ANY later session, then freezes with a label. Touched once = gone forever; it can never be a target again. A new session's level also replaces still-live older levels of the same type beyond the configured live depth below." to
        "每个已结束时段留下最高和最低两条价位线。价位线延伸至后续时段首次触及并添加标签。触及后的价位退出追踪。新时段也会按设定上限替换较早的未触及价位。",
    "'RAID <tag>' marks a take-out that armed the reversal (price traded beyond the level by at least the raid buffer). 'hit <tag>' marks a touch too shallow to arm; the level still dies." to
        "标签区分触及和扫单。越过最小扫单距离会激活反转，浅触及仅结束该价位的追踪。",
    "1 = strict replacement: each new session's level REPLACES the previous still-live level of the same type, so only the newest untouched high/low per session type can be raided.\n\nRaise to N to keep the last N sessions' untouched levels live simultaneously, so an older pool that was never touched can still be raided days later.\n\nValues above 1 generate additional signals beyond the default model. Levels older than 'Keep drawings for N sessions' are deleted regardless, so keep that input at or above this one." to
        "为 1 时，每类时段只保留最新一组未触及高低点。更大的数值允许追踪较早的流动性价位，并可能增加信号。实际保留数量受历史时段数限制。",
    "What converts an armed raid into an entry signal.\n\niFVG inversion: a Fair Value Gap from the raid leg gets BODY-closed through its far edge in the reversal direction (a wick through is rejection, not inversion).\n\nReturn through level: simpler variant - the bar closes back through the raided level itself." to
        "选择扫单后的入场触发方式。缺口反转要求实体收盘沿反转方向穿过缺口远端。收盘穿回价位则以实体收回被扫价位为触发。",
    "How far past the level price must trade for the take-out to count as a raid (arm), in POINTS (1.0 = 4 MNQ ticks)." to
        "成交价至少越过流动性价位多少点才激活反转。微型纳指期货 1 点等于 4 个最小跳动。",
    "How long an armed raid stays valid. If the trigger (inversion or return) has not happened within this window, the raid is abandoned - no trade." to
        "扫单后可触发反转或收回的最长时间。超过窗口就取消本次等待。",
    "Signals only fire inside this window (New York time). Levels and FVGs are tracked around the clock; only the ENTRY is gated." to
        "入场信号只在该纽约时段触发。价位和缺口全天追踪。",
    "Adapted from the public 'EQ & RE' concept (CantoLab). A swing high is a bar whose high is the highest of the last three (1-left/1-right pivot); when a later bar comes back into a tolerance band around it, the pair is an Equal High (EQH). Same, mirrored, for lows (EQL). Equal highs/lows are resting liquidity: a cluster of stops sits just beyond them." to
        "基于公开的等高与近高思路。摆动高点是左右各一根在内的三根最高点。后续触及容差内会记为等高，低点反向处理。等高与等低附近常聚集止损单。",
    "How close a later touch must come to count as EQUAL, in POINTS. 1.0 pt = 4 MNQ ticks = the source script's default. A touch further than this beyond the swing BREAKS the point instead." to
        "两个高点或低点仍可判为相等的价格容差。后续触及超出容差会打破原摆动点。微型纳指期货 1 点等于 4 个最小跳动。",
    "Bars that must pass after the swing forms before a touch inside the band counts as equal. Sooner than that and the point is treated as broken (swept), never marked equal. Source default: 3." to
        "从摆动点形成到允许确认等高或等低的最少间隔根数。更早的触及按扫单处理。默认 3 根。",
    "A take-out of an equal high/low beyond the tolerance arms a reversal exactly like a session-level raid does, so the same iFVG trigger can fire on it.\n\nOFF by default: equal highs/lows fire far more often than session levels, so expect a much noisier signal. Provided for research." to
        "越过等高或等低容差也能激活反转，使用相同的缺口触发规则。默认关闭。打开会提高信号频率。",
    "Gaps smaller than this are ignored entirely - not drawn, not usable for inversion. 1.0 point on MNQ = 4 ticks. Set 0 to keep every true 3-bar gap.\n\nTradeoff: with a size filter, a smaller gap can be the FIRST inversion, so the signal waits for the next gap that passes the filter and fires a few bars later. 0 removes that lateness at the cost of chart noise." to
        "小于该宽度的缺口不参与绘制或反转。设为零可保留所有有效的三根 K 线缺口。筛除小缺口可以减少图上标记，也可能推迟信号。",
    "When a gap counts as FILLED and is deleted from chart and logic.\n\nBody close through: a candle body closes beyond the far edge (matches the model; a filled gap can no longer invert later).\n\nWick through: any wick beyond the far edge kills it (matches the common FVG indicators, stricter).\n\nNote: the INVERSION signal itself always requires a body close, regardless of this setting." to
        "选择缺口被回补并清除的条件。可用实体收盘穿过，或仅在影线穿过时就清除。缺口反转始终要求实体收盘穿过。",
    "Only gaps formed at most this many bars before the raid (or any time after it, while armed) can invert into a signal. Keeps the inversion tied to the raid leg instead of stale gaps from hours ago." to
        "反转允许使用扫单前指定根数内新形成的缺口，以及等待触发期间新出现的缺口。",
    "Visual only: how far unfilled gap boxes stretch to the right of their formation bar while alive." to
        "设定尚未回补的缺口方框从形成位置向右延伸的根数。",
    "After an inversion fires, the flipped gap is recolored and kept on the chart this many bars so the retest into it is visible." to
        "反转触发后缺口变色，并继续显示指定根数，便于观察回踩。",
    "Draw every live gap that passes the size filter. Green = bullish gap (support until inverted), red = bearish. Filled gaps disappear." to
        "绘制通过宽度筛选的缺口。绿色为多头缺口，红色为空头缺口。回补后移除方框。",
    "Location confluence: a signal only fires if price has traded inside a live higher-timeframe FVG at any point from the raid through the trigger.\n\nHigher gap timeframes filter harder: fewer signals, each backed by stronger higher-timeframe context. Off by default so the unfiltered baseline is what you see first." to
        "要求从扫单到触发之间，价格至少一次进入尚未回补的高周期缺口。使用更高周期通常会提高筛选强度。默认关闭。",
    "Which timeframe's gaps count. Higher = stronger filter and fewer signals." to
        "选择用来判断缺口的高周期。周期越高，通常筛出的信号越少。",
    "Draw each live higher-timeframe gap. Boxes disappear the bar a chart candle body closes beyond the far edge, which is the same gap-death rule the 1m gaps use." to
        "绘制未回补的高周期缺口。图表 K 线实体收盘穿过远端后移除方框。",
    "Fill transparency of the higher-TF gap boxes: 0 = solid, 100 = invisible. Border and label follow, drawn more opaque than the fill." to
        "设置高周期缺口方框填充的透明度，0 为实色，100 为全透明。边框和标签比填充更醒目。",
    "Shade the active dealing range: premium (upper half) and discount (lower half) around the equilibrium midpoint. The range is the highest high / lowest low over the lookback below. Judge entries against where price sits inside the range." to
        "在近期最高与最低价形成的区间内标出上半部溢价区和下半部折价区。以区间中点为平衡位。",
    "How many bars back the dealing range looks for its high and low." to
        "计算价格区间最高价和最低价的历史根数。",
    "Zone fill colors. The opacity set in the color picker is applied to the shading as-is." to
        "设置溢价区与折价区的填充颜色。透明度使用所选颜色的透明度。",
    "Williams-fractal swing marks: a high/low that is the extreme of N bars on each side. A mark is CONFIRMED N bars after the swing bar and is plotted back on it - it cannot appear in real time, by definition." to
        "按威廉姆斯分形标记左右两侧的最高或最低摆动点。右侧确认 K 线齐备后，图表在摆动点原位置补画标记。",
    "Session box + level line colors per session type." to
        "为各交易时段设置方框与价位线颜色。",
    "Fill colors for live gap boxes and the inverted-gap highlight." to
        "设置多头与空头缺口方框以及反转后的高亮颜色。",
)
