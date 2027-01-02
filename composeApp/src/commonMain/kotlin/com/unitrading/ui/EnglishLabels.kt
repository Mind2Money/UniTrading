package com.unitrading.ui

// Exact captions take precedence. Composite rows keep prices, shortcuts and symbols as supplied.
private val sections = Regex("""(\s*·\s*|[，。；：！？「」“”\n])""")
private val words = Regex("[一-鿿]+")
private val removeItems = Regex("""移除 (\d+) 个(指标|绘图)""")
private val orderPanel = Regex("""以 (.+) 打开下单面板""")
private val horizontalLine = Regex("""在 (.+) 画水平线""")
private val interval = Regex("""(\d+)(秒|分钟|分|小时|天|周)""")
private val oneContract = Regex("""(?<![\d.])1 张""")
private val chartCacheLimit = Regex("""每个品种、周期和时段最多 (\d+) 根""")
private val stepLabel = Regex("""(\d+[smhd])/步""")

internal fun englishLabel(text: String): String {
    english[text]?.let { return it }
    if (text.endsWith('。')) english[text.dropLast(1)]?.let { return it + "." }
    if (text.endsWith('…')) english[text.dropLast(1)]?.let { return it + "…" }
    removeItems.matchEntire(text)?.let {
        val count = it.groupValues[1]
        val name = if (it.groupValues[2] == "指标") "indicator" else "drawing"
        return "Remove $count $name" + if (count == "1") "" else "s"
    }
    orderPanel.matchEntire(text)?.let { return "Open order panel at ${it.groupValues[1]}" }
    horizontalLine.matchEntire(text)?.let { return "Draw horizontal line at ${it.groupValues[1]}" }
    interval.matchEntire(text)?.let {
        return it.groupValues[1] + when (it.groupValues[2]) {
            "秒" -> "s"
            "小时" -> "h"
            "天" -> "d"
            "周" -> "W"
            else -> "m"
        }
    }
    stepLabel.matchEntire(text)?.let { return it.groupValues[1] + "/step" }
    return buildString {
        var from = 0
        for (match in sections.findAll(text)) {
            append(translatePart(text.substring(from, match.range.first)))
            append(when (match.value) {
                "，" -> ", "
                "。" -> ". "
                "；" -> ". "
                "：" -> ": "
                "！" -> "! "
                "？" -> "? "
                "「", "」", "“", "”" -> "\""
                else -> match.value
            })
            from = match.range.last + 1
        }
        append(translatePart(text.substring(from)))
    }.trimEnd()
}

private fun translatePart(part: String): String {
    chartCacheLimit.matchEntire(part)?.let { return "Up to ${it.groupValues[1]} bars per symbol, interval and session" }
    val label = part.trimStart(' ', '✓', '+').trimEnd(' ', '…')
    english[label]?.let { return part.replaceFirst(label, it) }
    if (interval.matches(label)) return part.replaceFirst(label, englishLabel(label))
    val normalized = part.replace('（', '(').replace('）', ')').replace("、", ", ")
    val content = if ("1 张" in normalized) oneContract.replace(normalized, "1 contract") else normalized
    return words.replace(content) { match ->
        val translated = english[match.value] ?: return@replace match.value
        val before = content.getOrNull(match.range.first - 1)
        val after = content.getOrNull(match.range.last + 1)
        (if (before?.isLetterOrDigit() == true) " " else "") + translated +
            (if (after?.isLetterOrDigit() == true) " " else "")
    }
}

// Split the bilingual catalog into small blocks for the JVM constant-pool string size limit.
private val english by lazy {
    buildMap<String, String> {
        fun addLabels(rows: String) {
            for (row in rows.trim().lineSequence()) {
                put(row.substringBefore('|'), row.substringAfter('|'))
            }
        }
        populate(::addLabels)
        addEnglishMessages(::addLabels)
    }
}

private fun populate(addLabels: (String) -> Unit) {
    addLabels("""
单笔风险|Risk per trade
亏损后冷静期|Post-loss cooldown
剩余|Remaining
冷静期未能保存|Could not save the cooldown
已暂停开仓和加仓|New entries and additions paused
请输入有效的余额降幅|Enter a valid balance drop amount
请输入有效的冷静时长|Enter a valid cooldown duration
硬冻结期间无法修改或停用冷静期|You cannot edit or disable an active hard freeze
硬冻结前请先设置最大持仓|Set a position cap before freezing
最大持仓已硬冻结，到期前无法修改或停用|The position cap cannot be changed or disabled until the hard freeze expires
该登录无法核实交易日，暂不能冻结最大持仓|This login cannot verify the trading day to freeze the position cap
预估盈亏|Est. P&L
添加止损|Add stop
添加止盈|Add target
未计费用及滑点|Excl. fees & slippage
收起合约信息|Hide details
检查买入|Review buy
检查卖出|Review sell
请填写符合步长的单笔上限|Enter a valid size limit per order
请填写有效风险金额|Enter a valid risk amount
布局设置|Layout settings
云端布局|Cloud layouts
启用快捷键|Enable hotkeys
自定义快捷键|Custom hotkeys
键盘快捷键|Keyboard shortcuts
恢复默认快捷键|Restore default shortcuts
下单、持仓、数量预设与图表定位|Orders, positions, quantity presets and chart navigation
仅图表获得焦点时响应|Hotkeys work only when the chart has focus
开仓单不带止损止盈|Entry orders do not include SL/TP
已跳过常规交易确认|Regular trade confirmations are off
下单前需要确认|Orders require confirmation
仅图表获得焦点时响应。按风险计算手数时，开仓快捷键只打开下单栏，需先填写止损价。|Hotkeys work only when the chart has focus. With risk-based sizing, entry hotkeys open the order panel so you can enter a stop price first.
点击图表启用自定义快捷键|Focus the chart to use your hotkeys
按风险计算数量|Risk-based sizing
搜索动作或快捷键|Search actions or keys
设置快捷键|Set hotkey
清除快捷键|Clear hotkey
请按键…|Press keys…
会下单|Places an order
没有匹配的动作|No matching actions
快捷键已占用|Already assigned
不支持此按键|Unsupported key
保存后，已更改或清除的组合键将无法重新绑定。|After saving, you cannot reassign combinations that you changed or cleared.
新快捷键不能包含 Shift、Alt、Win 或 Ctrl，请按单键。|Use a single key without Shift, Alt, Win or Ctrl for new shortcuts.
图表快捷键|Chart shortcut
绘图快捷键|Drawing shortcut
系统或编辑快捷键|System or editing shortcut
按下单个按键，Esc 取消，Backspace 清除。|Press one key. Esc cancels and Backspace clears it.
预设数量必须大于零，最多两位小数。|Enter a positive quantity with up to two decimal places.
键盘下单已关闭。回放快进可单独开启。|Trading hotkeys are off. Replay fast-forward can be enabled separately.
回放 · 按住快进|Replay · Hold to fast-forward
短按前进一步，长按连续快进，松开停止。|Tap to step once. Hold to fast-forward and release to stop.
仅图表获得焦点时响应。点击按键可重新绑定。|Hotkeys work on a focused chart. Click a key to change it.
按下单面板的数量市价买入当前合约。|Buy the current contract at market using the order panel quantity.
按下单面板的数量市价卖出当前合约。|Sell the current contract at market using the order panel quantity.
买一挂买|Join bid
卖一挂卖|Join ask
按当前最优买价提交限价买单。|Place a buy limit at the current best bid.
按当前最优卖价提交限价卖单。|Place a sell limit at the current best ask.
反手|Reverse position
用反向市价单将当前净持仓反转为同等数量，需确认。|Reverse the net position at market for the same size. Requires confirmation.
平掉当前持仓|Close position
确认平仓后，核对并撤销仍在挂单中的关联止损和止盈。|After the close is confirmed, check and cancel any remaining linked stops and targets.
尚未确认平仓|The close is unconfirmed
保护单撤销未确认|Cancellation of protection is unconfirmed
当前券商限制保护订单提交|The broker is restricting protective orders
原保护订单未撤销|The original protective order was not canceled
请稍后重试|Please try again later
排队期间券商触发限流|The broker applied a limit while this command was queued
旧指令未发送|The queued command was not sent
指令排队中|Command queued
月份已匹配|Contract month matched
月份尚未匹配|Contract month not matched yet
接口冷却中|Endpoint cooling down
恢复后自动重新匹配|Will match again after recovery
请稍后手动更新|Refresh manually later
保留当前月份|Keeping the current month
请手动确认月份|Confirm the month manually
收盘价和成交量无法唯一匹配|Close and volume do not identify a unique month
缺少完整交易日历或日线数据|Incomplete trading calendar or daily bars
已使用 CME 日历|CME calendar applied
TDV 日线核对未完成|TDV daily bar verification incomplete
CME 交易日收盘价与成交量匹配（非券商确认）|CME trading date close and volume match (unconfirmed by broker)
请手动更新|Refresh manually
行情权限不足|Market data permission required
实时行情权限不足|Real-time quotes not authorized
请核对订阅权限|Check your subscription
报价订阅失败|Quote subscription failed
网络暂时失败|Temporary network failure
稍后重试一次|One retry pending
网络失败|Network failure
正在比较上一交易日收盘价与成交量|Comparing the previous session close and volume
尚未发送|Not sent yet
指令已发送|Command sent
等待服务端订单/仓位更新|Waiting for broker order or position updates
请重新核对最新账户状态|Review the latest account state
券商暂时限制此操作|The broker temporarily restricted this action
指令未发送|Command not sent
原止损已撤销|The original stop has been canceled
原止盈已撤销|The original target has been canceled
新保护未建立|New protection was not established
新 OCO 未发送|New OCO was not sent
新 OCO 状态未知|New OCO status is unknown
请立即通过券商官方平台核对保护|Check protection on the broker's platform immediately
OCO 被拒|OCO rejected
仓位当前没有止损|The position has no stop
仓位当前没有止盈|The position has no target
请立即处理|Take action immediately
限价单状态未确认|The limit order status is unconfirmed
请核对持仓及止损止盈单|Check your position, stops and targets
勿重复下单|Do not resubmit the order
存在无法确认归属的挂单|Some working orders could not be matched
请核对止损止盈单|Check your stops and targets
已确认平仓|Position closed
关联止损止盈单已清除|No linked stops or targets remain
撤销全部挂单|Cancel all orders
撤销当前子账户的所有挂单，包含保护单，需确认。|Cancel all working orders in this subaccount, including protection. Requires confirmation.
全部平仓并撤单|Flatten all
平掉当前子账户的所有持仓并撤单，需确认。|Close all positions and cancel all orders in this subaccount. Requires confirmation.
止损移至保本|Break even
按开仓均价推保本。均价不在整跳时，多仓向上、空仓向下取整。保留止盈，不含费用和滑点。|Move the stop to the average entry, rounding up for longs and down for shorts to a valid tick. Keeps the target. Excludes fees and slippage.
无法计算保本价，请检查合约价格和最小跳动。|Cannot calculate break-even. Check the contract price and tick size.
止损已在保本价。|The stop is already at break-even.
数量 +1|Contract size +1
数量 −1|Contract size −1
将下单数量增加一个最小步长。|Increase the order quantity by one step.
将下单数量减少一个最小步长。|Decrease the order quantity by one step.
预设数量 1|Quantity preset 1
预设数量 2|Quantity preset 2
预设数量 3|Quantity preset 3
预设数量 4|Quantity preset 4
填入预设下单数量。|Apply this quantity to the order panel.
回到最新 K 线|Center on last price
滚动到最新一根 K 线，保留当前缩放比例。|Return to the latest bar and keep the current zoom.
挂单或账户已更新，已停止撤单，请核对剩余挂单。|The order list or account changed. Cancellation stopped. Check the remaining orders.
已提交撤单请求，请核对挂单状态。|Cancellation submitted. Check the order status.
持仓或挂单已变化，请重新确认反手。|Positions or orders changed. Review the reversal again.
当前按风险自动计算数量。|Quantity is determined by risk sizing.
数量超出可用范围或不符合合约步长。|Quantity is out of range or off the contract increment.
当前账户未就绪或为只读。|Account is unavailable or read-only.
当前账户不支持此订单类型。|This account does not support this order type.
暂无有效买卖报价。|No valid bid and ask available.
当前子账户没有挂单。|No working orders in this subaccount.
当前子账户没有持仓或挂单。|No positions or working orders in this subaccount.
当前合约没有唯一持仓，请先选择仓位。|Select an open position in the current contract first.
当前持仓不支持修改止损。|The stop on this position cannot be edited.
反手需要净持仓、手动数量且当前合约没有挂单或保护单，请检查下单限额。|Reversal requires a net position, manual sizing and no working or protective orders for this contract. Check the order limit.
确认反手 · 按双倍持仓量下单|Confirm reversal · Order size is twice the position
挂单数量|Working orders
包含所有品种的保护单，撤销后持仓可能失去止损或止盈。|This includes protective orders on all contracts. Open positions may lose their stops and profit targets.
""")
    addLabels("""
0分钟|0 minutes
10r 表示 10 个最小价格跳动|10r means 10 ticks
ABCD形态|ABCD pattern
Ask 买入|Ask / Buy
Bid 卖 × Ask 买|Bid × Ask
Bid 卖出|Bid / Sell
D 平滑|D smoothing
DOM 栏宽度|DOM width
DOM 盘口|DOM
EOD 爆仓线|EOD liquidation level
EOD 的线在收盘后更新|EOD updates after close
Enter 确认|Enter to confirm
Esc 取消|Esc to cancel
GitHub 暂时限流|GitHub rate limit
HLC区域|HLC area
Hyperprop 用于交易|Hyperprop handles trading
K 平滑|K smoothing
K 线|Bars
K 线倒计时|Countdown to bar close
K 线内没有可用的最小价格变动|No usable tick within bar
K 线图|Candlestick chart
K 线时间不连续或无效|Invalid or non-contiguous bars
K线|Bars
K线图|Candles
K线形态|Bars pattern
Live 实盘|Live
MACD 快线周期须小于慢线|Fast length must be less than slow length
MES 禁止 MES 连续合约及各月份合约|MES blocks continuous and all contract months
MESZ6 只禁该合约|MESZ6 blocks only that month
OCO 若被拒|If OCO is rejected
Pine 参数数量或长度超出限制|Too many or long inputs
Pine 库|Pine libraries
Pine 库保存失败|Could not save Pine library
Pine 库已编译并保存|Pine library compiled and saved
Pine 库源码|Pine library source
Pine 指标|Pine indicators
Pine 性能|Pine performance
当前图表的计算耗时，不含行情等待和绘制。|Calculation time for this chart excludes data waits and drawing.
首次计算|First run
最近计算|Latest run
历史根数|History bars
计算 P95|P95 time
调度与准备|Queue & prep
主图 / 请求|Chart / target
目标缓存命中率|Target hit rate
累计淘汰|Evictions
本次分配|Allocated
P95 取最近 64 次计算，主图和请求显示本次执行根数。|P95 uses up to 64 runs. Chart / target shows bars evaluated in the latest run.
跨周期请求|Timeframe requests
运行出错|Error
后台运行|Hidden · running
未启动|Not started
运行中|Running
正在计算历史数据|Calculating history
搜索参数或分组|Search fields or groups
检查并转换 v5|Check and convert v5
恢复 v5 原稿|Restore v5 draft
已转换为 Pine v6 并通过编译。请检查后添加到图表。|Converted to Pine v6 and compiled. Review the draft before adding it to your chart.
已按 Pine v5 兼容模式编译。请复核以下差异后添加到图表。|Compiled in Pine v5 compatibility mode. Review the differences before adding it to your chart.
Pine v5 转换失败，已保留原稿。|Could not convert Pine v5. Your draft has been kept.
计算历史根数|Bars to calculate
仅看已修改|Modified only
本页没有已修改项|No changes on this tab
本页没有匹配项|No matches on this tab
常规参数|General inputs
绘图样式|Plot styles
正在校验源码|Checking source
社区指标运行失败|Community indicator failed
社区指标授权已失效|Community indicator access expired
请登录社区并确认指标授权|Sign in and check indicator access
Pine 日志|Pine logs
Pine 源码|Pine source
Pine 源码保存失败|Could not save source
Pine 源码和参数合计超过|Source and inputs exceed
Pine 源码最多|Max Pine source length
Pine 源码须为 1–|Pine length 1–
Pine 编译失败|Pine compilation failed
RSI 水平参考值不能重复|No duplicate RSI levels
RSI 水平参考值须在 0–100|RSI levels must be 0–100
RSI 没有水平参考值|No RSI levels
RSV 周期|RSV length
Range K 交易时段|Range bar session
Range K 暂不支持 RTH|RTH is unavailable for range bars
Range 按价格范围成柱|Range bars use price movement
Range 行情诊断|Range diagnostics
Range 行情连接中断|Range feed interrupted
Range 设置无效|Invalid range settings
Rithmic Test 是开发系统|Rithmic Test is for development
SL 止损|SL Stop loss
TL 实际结算时间以账户规则为准|TL settlement follows account rules
TL 订单记录|TL order history
TL 账户与订单|TL account & orders
TP 止盈|TP Take profit
Traders Launch 账户|Traders Launch account
图表 K 线缓存|Chart candle cache
Tradovate 图表 K 线缓存|Tradovate chart cache
Tradovate 的平仓请求本身也会撤掉该合约的挂单|Tradovate also cancels orders for that contract when flattening
UTC / 雷克雅未克|UTC / Reykjavik
XABCD形态|XABCD pattern
d/步|d/step
h/步|h/step
m/步|m/step
macOS 钥匙串操作超时|macOS keychain timeout
s/步|s/step
‹  返回|‹  Back
→ 下单|→ Order
− 追踪回撤|− trailing drawdown
一|Mon
一旦券商当日总盈亏达到任一额度|When broker daily P&L reaches either limit
一致性|Consistency
一致性比例无效|Invalid consistency percentage
一致性自动平仓|Consistency exit
一键推保本|Move stop to break-even
七列|Seven columns
七图|Seven charts
三|Wed
三列|Three columns
三列两行|3 × 2
三图|Three charts
净屏|Clean
工具|Tools
左右双图|Side by side
上下双图|Stacked
移到左侧|Move left
移到右侧|Move right
菜单|Menu
主副图|1 + 2
三行|Three rows
三角形|Triangle
三角形态|Triangle pattern
三驱形态|Three drives
上一交易日收盘价和成交量没有唯一候选|No unique previous-session close and volume match
上一交易日日线不可用|Daily bar unavailable
上一交易日日线查询超时|Daily bar timed out
上一步|Previous
上三下二|Three above, two below
上三下大|Three above, large below
上下|Stacked
上下滑动右侧价格轴缩放价格|Swipe the price axis to zoom
上下翻转|Flip vertically
上个月|Previous month
上二下三|Two above, three below
上二下四|Two above, four below
上二下大|Two above, large below
上偏差|Upper deviation
上四下三|Four above, three below
上四下二|Four above, two below
上四下大|Four above, large below
上大下三|Large above, three below
上大下二|Large above, two below
上大下四|Large above, four below
上次|Previous
上次图表品种无效|Invalid last symbol
上次收盘余额|Previous closing balance
上海|Shanghai
上涨K线主体|Up candle body
上涨K线影线|Up wick
上涨K线边框|Up candle border
上涨颜色|Up color
上滑面板|Bottom sheet
上移|Move up
上移一层|Bring forward
上轨|Upper
上限余额|Balance cap
下一交易日前禁止开仓|No entries until next session
下一交易日恢复开仓|Entries resume next session
下一批 1 分钟回放数据读取失败|Could not load next 1-minute batch
下一步|Next
下个月|Next month
下偏差|Lower deviation
下单|Order entry
下单 / 报价|Order / quote
下单、平仓、撤单直接提交|Submit orders, closes and cancellations immediately
下单数量滑动条|Order size slider
下单数量超过当前可下单上限|Order exceeds available quantity
下单时填写止损价 SL|Enter SL when placing an order
下单时按金额设置止损止盈|Cash-based brackets
下单栏宽度|Order entry width
下单界面|Order entry layout
下单面板|Order panel
下方显示当日明细|to show details below
下次启动时恢复仍有效的登录|Valid sessions restore on startup
下次启动自动恢复登录|Restore login on startup
下次启动需要重新输入授权码|Reenter on next launch
下次回放将重新向券商请求|The next replay will request broker data
下移|Move down
下移一层|Send backward
下跌K线主体|Down candle body
下跌K线影线|Down wick
下跌K线边框|Down candle border
下跌颜色|Down color
下轨|Lower
下载|Download
下载和安装需手动操作|Download and install manually
下载失败|Download failed
下载的文件大小或 SHA-256 与发布信息不符|Size or SHA-256 mismatch
不乘手数|Quantity does not affect the count
不会直接下单|No immediate order
不使用 K 线还原逐笔|No reconstruction from bars
不保存并重新开始|Restart without saving
不保存本次回放|Discard replay
不再询问|Do not ask again
不包含浮动盈亏|Excludes open P&L
不包含订单、账户或绘图|Excludes orders, accounts and drawings
不发送账户数据|No account data is sent
不可用|Unavailable
不可重复|No duplicates
不含浮动盈亏|Excludes open P&L
不在当前交易商已加载的合约里|Contract not loaded for this broker
不填充|No fill
不带止损止盈|Without SL/TP
不想听可以关闭|Turn off for silent fills
不按风险计算|No risk sizing
不按风险计算手数|No risk sizing
不支持|Unsupported
不是突破触发价|Distinct from a stop trigger
不直接下单|No immediate order
不相交通道|Disjoint channel
不能从仓位绘图创建挂单|Cannot create orders from position drawings
不能从多头或空头仓位绘图创建挂单|Cannot create an order from this drawing
不能新开仓|New entries blocked
不连接真实账户|No live account connection
不透明度|Opacity
不遮挡 K 线|Keeps candles visible
不附加子账户止损止盈|No subaccount SL/TP
不附加止损|No stop attached
不限|Unlimited
东京|Tokyo
两列三行|2 × 3
两列两行|2 × 2
两列四行|2 × 4
两处显示当前选择|Both show the current selection
个|items
个 Pine 脚本错误）|Pine script errors)
个人 API 密钥|Personal API key
输入 Hyperprop API 密钥|Enter your Hyperprop API key
在 Hyperprop 创建个人 API 密钥。需要下单时请选择“读写”权限。|Create a personal API key in Hyperprop. Select Read/Write to enable trading.
行情需另选 Tradovate 或 Rithmic|Select Tradovate or Rithmic separately for quotes
个人接口未提供|Unavailable via personal API
个品种|symbols
个图表窗口|chart windows
个子账户|subaccounts
个子账户不处理|subaccounts skipped
个子账户的全部持仓和未成交挂单|subaccounts including all positions and working orders
个字|characters
个字符|characters
个对象|objects
个已锁定的绘图|locked drawings
个已隐藏的绘图|hidden drawings
个指标|indicators
个点|points
个登录|logins
个绘图|drawings
个绘图和|drawings and
个面板在独立窗口中|detached panels
中级浪|Intermediate
中线|Center line
中轨|Middle
中间价|Midpoint
临时回放记录将随回放界面关闭而删除|Temporary records are deleted when replay closes
临时记录将在关闭回放后清除|Temporary records are cleared on close
主力合约已换月|Contract month changed
主力合约待确认|Front month pending
主力待确认|Front month pending
主动买|Aggressive buy
主动卖|Aggressive sell
主动卖 / 主动买 / 未知|Sell / Buy / Unknown
主界面导览|Workspace tour
主窗口|Main window
主要文字|Primary text
主账户由主窗口切换|Change primary login in main window
主题保存失败|Could not save theme
主题强调色|Accent
主题设置无法读取|Cannot read theme
之前无法修改或停用|Changes and disabling blocked until then
之前无法修改或关闭|Cannot change or disable before then
之后再添加止损时|Adding a stop later
之后再添加止盈时|Adding a target later
之后新画的|New drawings
之后需要重新设置|Reconfiguration required
之间的数量|within range
也不会因此重新配对|No rematching
也不会超过子账户最大持仓和服务器的可下单上限|and subaccount and broker limits
也可在这里重看主界面、设置和回放导览|Replay the workspace, settings and replay tours
也可点击“立即返回|or select Return now
也可自定义|or customize
也可设置实时分屏同步|Sync split charts in real time
买|Buy
买价线|Bid line
买入|Buy
买入/卖出|Buy/Sell
买入价|Bid
买入市价|Buy market
买入止损价须低于入场价|Long stop must be below entry
买入突破|Buy stop
买入限价|Buy limit
买卖价|Bid/ask
买卖成交时间相同|Buy and sell times coincide
买卖配对|Matched trade
买方挂单|Bids
买量|Bid size
二|Tue
亏损|Loss
亏损上限|Loss limit
亏损上限（|Loss limit (
亏损数字|Loss figures
亏损日后额度可能偏大|Allowance may be high after a loss day
五|Fri
五列|Five columns
五图|Five charts
五行|Five rows
亚当斯敦|Adamstown
亚微浪|Subminuette
交易|Trading
交易与风控|Trading & risk
浮动窗口|Floating
右侧展开|Right panel
社区账户|Community account
登录与设备管理 · 云布局 · Pine 指标|Sign in & devices · Cloud layouts · Pine
别名管理|Manage aliases
交易分析|Trade analytics
交易区高度|Trading panel height
交易口径|Trading
交易品种|Instrument
交易商与账户|Broker & account
交易商将拒绝撤单|the broker will reject cancellation
交易子账户|Trading subaccount
交易子账户别名|Subaccount alias
交易日|Trading day
交易日分割线|Session dividers
交易日分割线颜色|Session divider color
交易日分割线颜色无效|Invalid session divider color
交易日历|Trading calendar
交易日已锁定|Trading locked for today
交易时段不可用|Trading sessions unavailable
交易时间|Trading hours
交易明细|Trade details
交易未就绪|Trading unavailable
交易终端|Trading terminal
交易统计|Trade statistics
交易规则|Rules
交易记录|Trade history
交易设置保存失败|Could not save preferences
交易设置无法读取|Cannot read trading preferences
交易账户|Trading account
交易锁定|Trading lock
交易限制保存失败|Cannot save limits
交易面板|Trading panel
交易频率|Trading frequency
仅 RSI 支持自定义水平参考线|Only RSI supports custom levels
仅 RSI 支持自定义水平参考线颜色|Only RSI supports level colors
仅买一 / 卖一|Best bid / ask only
仅供查看|View only
仅含本机运行并选中该子账户时同步到的记录）|only when this subaccount was selected)
仅在应用运行且连接有效时监控|Monitored only while running and connected
仅带源码的 Pine 指标支持脚本参数|Source required for Pine inputs
仅当前时间周期|This interval only
仅影响新绘图|Applies to new drawings only
仅显示已加载品种|Loaded instruments only
仅显示已完成 K 线|Completed bars only
仅显示最新交易时段|Latest session only
仅此图表|This chart only
仅统计本地模拟平仓记录|Local demo closed trades only
仅缩放价格图表|Scale price chart only
今日已实现盈亏|Realized today
今日已实现盈亏 USD（券商）|Realized today USD (broker)
今日已实现盈亏（券商）|Realized today (broker)
今日盈亏|Today's P&L
今日盈亏 USD（券商）|Today's P&L USD (broker)
今日盈亏（券商）|Today's P&L (broker)
仍可平仓、撤单、收紧止损或挂减仓单|Closing, canceling, tighter stops and reductions remain available
仍可平仓、撤单或收紧止损|You can close, cancel and tighten stops
仍可手动撤单和平仓|Manual cancellation and closing available
从|From
从 TP、SL 按钮拖动到目标价设置止盈止损|Drag TP or SL to a price to add protection
从保留窗口起点累计|Cumulative since window start
从右侧打开「行情|Open Watchlist on the right
从底部上滑|Swipe up from bottom
从打开订单流后开始采集|Recording since panel opened
仓位|Position
仓位会缺这条|position loses this protection
仓位已关闭或已更新|Position closed or updated
仓位已关闭或止损/止盈已更新|Position closed or protection updated
仓位或止损/止盈已更新|Position or protection changed
仓位预测|Forecast
以|At
以一组 OCO 同时下止损和止盈|submit SL/TP as OCO
以下|Following
以下盈亏、胜率和曲线仅包含|Statistics include only
价值区|Value area
价值区域 70|Value area 70
价格|Price
价格标签|Price label
价格笔记|Price note
价格线|Price line
价格范围|Price range
价格轴|Price scale
价格轴在右侧|Price scale on right
价格轴在左侧|Price scale on left
价格轴移到右侧|Move scale to right
价格轴移到左侧|Move scale to left
价格轴设置|Price scale settings
价格须大于零|Price must be positive
价格须大于零并符合最小变动单位|Price must be positive and tick-aligned
价档成交量|Volume at price
休市一小时不计入|Excludes the one-hour break
优先读取回放缓存|Prefer replay cache
会与它组成 OCO|creates an OCO pair
伦敦|London
但未能保存|Could not save
但未能保存到本机|Could not save on this device
但部分图表未能刷新|Some charts did not refresh
低|L
低周期历史读取失败|Lower interval read failed
余额|Balance
余额 USD|Balance USD
作者/库名/版本|Author/library/version
使用|Use
使用个人 API 密钥连接 Traders Launch 等账户|Connect Traders Launch and other accounts with a personal API key
使用保存的默认设置|Use saved defaults
使用初始设置|Use original settings
使用券商当日总盈亏|Uses broker daily total P&L
使用此数据源|Use this source
使用颜色|Use color
例如 MyName/Signals/1|e.g. MyName/Signals/1
供浏览器保存密码|to allow browser password saving
保存|Save
保存为默认|Save as default
保存后应用到所有页面|Apply everywhere on save
保存备注失败|Note not saved
保存失败|Save failed
保存布局|Save layout
保存并重新开始|Save and restart
保存或覆盖同名模板|Save or replace template
保存指标和价格轴设置|Save indicator and price scale settings
保存本次回放|Save replay
保存的登录信息已损坏|Saved login damaged
保存记录并重新开始|Save and restart
保护单加上其他已挂的减仓单会超过持仓|Protection and other exits exceed position
保护单尚未唯一关联到当前仓位|Protection not uniquely linked
保护单数量不能超过持仓|Protection quantity exceeds position
保留券商已有挂单和持仓|Keep existing orders and positions
保留当前月份|Keeping current month
保留本机登录|Keep the saved login
保证金比例|Margin level
信号|Signal
信息线|Info line
修改|Edit
修改后的预估亏损超出子账户风险设置|New loss exceeds risk setting
修改后的预估利润低于子账户设置|New profit below target
修改挂单入场价|Edit entry price
修改挂单止损 / 止盈|Edit pending SL / TP
修改止损 / 止盈|Edit SL / TP
倍速控制自动推进的快慢|Speed sets playback rate
候选月份上一交易日日线不完整|Incomplete previous daily bar for candidate
候选月份不完整|Incomplete candidate list
候选月份的完整交易日不一致|Candidate trading dates differ
倾斜扇形|Pitchfan
做多|Go long
做空|Go short
停在图表下方或右侧|Below or beside chart
停用规则|Disable rule
停靠下单栏|Docked panel
停靠回放控制栏|Dock controls
允许|Allowed
自定义时段|Custom session
时段开始 HH:mm|Start HH:mm
时段结束 HH:mm|End HH:mm
RTH 使用自定义时段，时段外自动快进并继续撮合和风控|RTH uses your custom hours. Outside them, replay fast-forwards with fills and risk checks active.
结束时间早于开始时间时跨午夜。回放中修改显示时区不会改变时段。|An earlier end time crosses midnight. Changing the display time zone does not move the session.
请用 HH:mm 输入两个不同的时段时间|Enter two different times in HH:mm format
跳转日期|Jump to date
跳转日期（只能向后）|Jump to date (forward only)
正在快进|Fast-forwarding
停止快进|Stop fast-forward
已处理至|Processed through
持续执行撮合和风控|Orders and risk rules remain active
当前不在自定义时段内|Outside the custom session
请先推进一根 K 线再下单|Advance one bar before placing an order
已到回放末尾，没有后续可用的时段数据|End of replay. No further session data is available.
允许持仓过夜|Allow overnight positions
先撤会开仓、加仓或反手的挂单|Cancel entry, add and reversal orders first
克隆|Clone
入场|Entry
入场、止盈、止损成交时各播放一段搞笑音效|Play a sound on entry, take profit and stop loss
入场价|Entry price
入场价不符合最小变动单位|Entry must align to ticks
入场价和止损价须符合最小变动单位|Entry and stop must align to ticks
入场和出场顺序未知|Entry and exit sequence unknown
入场挂单|Entry order
入场预览|Entry preview
全局同步仅在本机生效|Global sync is local to this device
全部|All
全部合约|All contracts
全部品种|All symbols
全部已加载|All loaded
全部撤单|Cancel all
全部移除|Remove all
八列|Eight columns
八图|Eight charts
八行|Eight rows
六|Sat
六列|Six columns
六图|Six charts
六行|Six rows
共|Total
共用回放时间|All share replay time
关于与更新|About & updates
关联待确认|Link pending
关闭|Close
关闭 DOM|Close DOM
关闭下单确认|Close confirmation
关闭下单面板|Close order panel
关闭下单预览|Close preview
关闭分析|Close analytics
关闭占用的程序后重试|Close other programs and retry
关闭回放|Close replay
关闭回放并退出 UniTrading？|Close replay and quit UniTrading?
退出 UniTrading|Quit UniTrading
关闭回放后清除|Cleared on close
关闭图表布局|Close chart layout
关闭并放弃本次下单|Close and discard draft
关闭悬浮下单窗|Close floating order panel
关闭指标|Close indicators
关闭数量编辑|Close size editor
关闭订单流|Close order flow
关闭设置|Close settings
其他|More
其他客户端仍可下单|Other clients can still trade
其他规则|Other rules
内容|Content
内置指标|Built-in indicators
内部分叉线|Inside pitchfork
再加这笔可能反手|This order could reverse it
再回到原选定的开始日期|then returns to your start date
再在图表上另选品种|Then select a different chart symbol
再拖出当前布局|then detach this one
再提交模拟订单|Then submit a simulated order
再次双击还原|Double-click again to restore
再请求平仓并核对结果|Then flatten and verify
冻结|Freeze
冻结交易锁定规则|Freeze lock rules
冻结到下一交易日|Freeze until next session
冻结到下周一|Freeze until Monday
冻结前必须设置亏损上限|Set a loss limit first
冻结设置前请先输入有效的亏损额度|Enter a valid loss limit before freezing
净值|Equity
净值 USD|Equity USD
净值 USD（估算）|Equity USD (est.)
净值曲线|Equity curve
净值未知|Unknown equity
净盈亏|Net P&L
净盈亏待确认|Net P&L pending
准备好后点「开始回放|Select Start replay when ready
减仓单|Reduce only
减仓单不附加子账户止损止盈|Reductions do not attach subaccount SL/TP
减仓单不附加止损止盈|Reductions do not attach brackets
减仓单按输入的数量下单|Reductions use the entered size
减仓单按输入的数量提交|Reductions use the entered size
减仓数量不能超过持仓的|Cannot reduce beyond position size
减少数量|Decrease size
几何形状|Geometric shapes
凭据只发送到 Rithmic|Credentials sent only to Rithmic
凭据文件格式无效|Invalid credential format
出场|Exit
分|min
分叉线|Pitchfork
分屏图表共用这个时间|Split charts share the clock
分布|Profile
分批平仓按券商返回的平仓记录计数|Partial exits count by broker record
分时段表现|Intraday performance
分析|Analytics
分析栏宽度|Analytics width
分钟|minutes
分钟图|Minute chart
分钟线|Minute bars
分钟至日线由 1 分钟数据合成|Minute through daily bars use 1-minute data
切换交易账户|Switch accounts
切换到此窗口后显示对应合约的下单面板|Activate window to see order entry
切换同步范围失败|Sync scope change failed
切换品种|Switch symbol
切换品种会结束当前回放|Switching ends this replay
切换回放品种|Switch replay symbol
切换行情数据源|Change data source
列表为空时|If the list is empty
创建回放|New replay
创建挂单|Create order
初始资金与盈利目标合计超出范围|Starting funds plus target out of range
删除|Delete
删除列|Delete column
删除后无法恢复|This cannot be undone
删除后本次回放将不再自动保存|Auto-save will stop after deletion
删除回放记录|Delete replay
删除失败|Deletion failed
删除指标失败|Cannot delete indicator
删除本机登录状态并断开连接|Delete local login and disconnect
删除绘图|Delete drawing
删除行|Delete row
利润金额对应的价格低于最小止盈距离|Target below minimum distance
利润金额（|Profit amount (
利马|Lima
别名|Alias
别名最多|Maximum alias length
别名未保存|Alias not saved
别名未变更|Alias unchanged
到图表调整|Adjust on chart
到期日|Expiry
刷新|Refresh
刷新按钮会重新核对自选中连续合约的报价月份|Refresh to match continuous symbols to contract months
刷新服务器账户状态|Refresh server accounts
刷新行情|Refresh quotes
券商|Broker
券商交易日|Broker trade date
券商交易日到|Broker trade date until
券商历史请求超时|Broker history timed out
券商同步的成交记录会显示在这里|Broker fills will appear here
券商实时|Live broker
""")
    addLabels("""
券商已同步记录 + 本机缓存（自|Synced records + local cache (from
券商已确认无持仓、无挂单|Broker confirmed flat with no orders
券商当前值|Broker value
券商快照|Broker snapshot
券商最低余额|Broker minimum
券商未上报爆号线|No liquidation threshold reported
券商未返回更早的历史 K 线|Broker returned no earlier bars
券商未返回该低周期历史数据|Broker returned no lower interval data
券商没有上报当前爆号线|Current threshold unavailable
券商没有给出回撤额度|Drawdown unavailable
券商爆仓线|Broker liquidation level
券商的|Broker
券商补齐的数据按登录、品种和周期写入 KXZ 回放缓存|Store broker history by login, symbol and interval in the KXZ replay cache
券商规则|Broker rules
券商返回|From broker
券商连续历史的拼接或复权规则未确认|Broker roll or adjustment rules unconfirmed
前往下载|Download
前进一步|Step forward
剪贴板中没有文本|No text on clipboard
加密保存在本机|Stored locally with encryption
加拉加斯|Caracas
加载中|Loading
努美阿|Noumea
包含各周期、时段和 Range|Includes all intervals, sessions and range bars
包括确认后在执行前进入券商快照的订单|Includes orders received before execution
北京时间|Beijing time
北京时间冬令时 07:00 至次日 05:59|Beijing winter 07:00–05:59 next day
匹配月份的行情订阅尚未确认，请刷新行情|Monthly contract quote subscription pending. Refresh market data.
匹配月份的实时行情权限未确认，请刷新行情|Live data for the matched contract is unconfirmed. Refresh market data.
正在等待匹配月份的双边报价|Waiting for both bid and ask on the matched contract
报价时间领先本机超过 5 秒，请同步系统时间|Quote over 5 seconds ahead of this device. Sync the system clock.
买价或卖价超过 15 秒未更新，请检查行情连接和系统时间|Bid or ask over 15 seconds old. Check the data feed and system clock.
区间|Range
十字线|Crosshair
单击|Click
单击打开|Click to open
单图|Single chart
单次最多|Max per request
单步|Step
单独修改订单|Edit order separately
单独改价预览|Edit preview
单独改单|Edit separately
单笔最多|Max per order
单笔最大数量|Order size cap
单笔最大数量（|Max quantity (
单笔风险金额（|Risk per order (
卖|Sell
卖价线|Ask line
卖出|Sell
卖出价|Ask
卖出市价|Sell market
卖出止损价须高于入场价|Short stop must be above entry
卖出突破|Sell stop
卖出限价|Sell limit
卖方挂单|Asks
卖量|Ask size
南乔治亚岛|South Georgia
卡拉奇|Karachi
危地马拉城|Guatemala City
危险度|Risk level
危险度（|Risk level (
历史|History
历史回放|Bar replay
历史数据日期范围无效|Invalid history range
历史数据读取失败|History load failed
历史未覆盖当前回放时刻|history does not cover this time
历史深度取决于券商提供的数据|History depends on broker availability
历史订单|Order history
原入场价|Old entry
原名|Original name
原数量|Old quantity
原文件尚未覆盖|Original file preserved
原文件已另存|Original file backed up
原文件未覆盖|Original file preserved
原有数据未覆盖|Existing data preserved
原设置未覆盖|Original settings preserved
参考值|Level
参考线|Reference line
参考线已关闭|Levels disabled
双击主图或副图放大|Double-click a pane to maximize
双击恢复默认|Double-click to reset
双图|Two charts
双指张合缩放|Pinch to zoom
双指移动平移|Pan with two fingers
双曲线|Double curve
双边手续费|Round-trip fees
反向|Reverse
反向减仓|Reduce on reversal
反手请先平仓|Close before reversing
反转|Reverse
反转价格轴|Invert scale
发布页|Releases
发现新版本|Update available
发现新版本时弹窗提醒|Show a prompt for new versions
发起的新订单将使用所选合约|new orders use the selected contract
取消|Cancel
取消加载|Cancel loading
取消收藏|Unfavorite
取消止损|Cancel stop loss
取消止盈|Cancel take profit
取消订单|Cancel order
取消连接|Cancel connection
受|Subject to
只保存在本机|Saved locally
只改这一张单|Edit this order only
只读|Read only
只锁定|Lock only
可下单上限|Available size
可下单上限 / 步长|Max / step
本地估算|Local estimate
本地估算可开|Estimated room
历史空仓上限|Previous flat-account limit
仅供参考|reference only
本次会话有效|This session only
本地估算 / 步长|Local estimate / step
可下单数量暂时无法确认|Order capacity unknown
可下单数量未知|Capacity unknown
可下数量不足最小手数|Capacity below minimum lot
可以停用|Can be disabled
可以收紧止损或减少数量|Tighten stop or reduce size
可以跨交易日持仓|Hold across sessions
可回撤额度|Remaining drawdown
可回撤额度和危险度未知|Remaining drawdown and risk unknown
可回撤额度（|Remaining drawdown (
可在图上的收藏栏快速使用|to access it on the chart
可在此停用|Disable here
可在考核结束时选择保存|You can save at the end
可在设置页清除|Clear in settings
可在这里关闭|Disable here
可拖动收起|Drag down to close
可查看分析或重新开始|View analytics or restart
可用|Available
可用保证金|Available margin
可管理 Tradovate 图表 K 线缓存|Manage Tradovate chart cache
可能包含浮动盈亏|May include open P&L
可能立即成交|May fill immediately
可能立即触发|May trigger immediately
可见性|Visibility
可见范围|Visibility
可设置|Allowed range
可选预设值|Choose a preset
可重试恢复|Retry restore
右肩|Right shoulder
右键或长按打开同样的操作|Right-click or hold for actions
各图可选择不同品种和周期|Set symbol and interval per chart
各星期|Weekdays
各星期的已平仓交易笔数|Closed trades by weekday
各柱为对应时间段 Delta|Bars show interval delta
合约|Contract
合约上限等待券商数据|Awaiting broker size limit
合约与子账户币种不同|Contract and account currencies differ
合约尚未解析|Contract unresolved
合约搜索失败|Contract search failed
合约最大手数|Contract size cap
合约每跳价值或手数步长无效|Invalid tick value or size step
合约规格尚未加载|Contract specifications not loaded
合约规格暂不可用|Contract specifications unavailable
同一仓位的其他止损、止盈和入场单不变|Other stops, targets and entries stay unchanged
同时间买卖配对|Simultaneous fills
同步到当前布局|Sync in layout
同步到当前布局图表|Sync in layout
同步失败|Sync failed
同步账户|Sync account
后台继续采集|Recording continues
后续确认的订单会发送到真实账户|Confirmed orders will go to a live account
后重试|then retry
向上箭头|Up arrow
向下箭头|Down arrow
向右延伸|Extend right
向右移动|Move right
向左展开|Expand left
向左延伸|Extend left
向左拖动请求更多历史时|Drag left for more history
向左移动|Move left
启动时自动检查更新|Check for updates on startup
启用自动平仓|Enable automatic flattening
吸附到指标|Snap to indicators
周均盈亏|Weekly average
周期|Interval
周期与 Range K|Intervals and range bars
周期菜单可管理收藏|Manage favorites in the interval menu
周期超出范围|Interval out of range
周期重复|Duplicate interval
周期限制|Interval restriction
周汇总仅包含当前月份|Weekly totals cover this month only
周线|Weekly
品种|Symbol
品种或账户已切换|Account or symbol changed
品种未加载|Symbol unavailable
商品代码|Symbol
商品代码与周期水印|Symbol and interval watermark
四|Thu
四列|Four columns
四列两行|4 × 2
四图|Four charts
四行|Four rows
回到最新|Go to latest
回归趋势|Regression trend
回撤与风险|Drawdown & risk
回撤仅按平仓净盈亏曲线计算|Drawdown uses realized net P&L only
回撤类型|Drawdown
回撤线|Drawdown floor
回撤额度|Drawdown allowance
回放|Replay
回放 K 线缓存|Replay cache
回放 K 线缓存有独立的保留和清理设置|Replay data has separate storage and cleanup settings
回放与图表全屏也在这一栏|Replay and full screen are here too
回放分析|Replay analytics
回放备注|Replay notes
回放导览|Replay tour
回放布局|Replay layout
回放当前日线缺少开盘前数据|Missing pre-open data
回放控制栏也可收起或浮动|Collapse or float the controls
回放撮合失败|Replay matching failed
回放数据周期不能生成所请求的跨周期 K 线|Source interval cannot build requested bars
回放无法读取跨周期日线历史|No cross-interval daily history
回放日期|Replay dates
回放日线读取失败|Daily replay read failed
回放时区|Replay time zone
回放时区保存失败|Could not save replay time zone
回放时间|Replay clock
回放模拟账户|Replay account
回放缓存|Replay cache
回放缓存上限未能完整应用|Replay cache limit partially applied
回放考核失败|Replay evaluation failed
回放记录保存失败|Could not save replay
回放记录删除失败|Could not delete replay
回放设置|Replay settings
固定|Fixed
固定江恩正方|Fixed Gann square
固定范围成交量分布图|Fixed range volume profile
国际日期变更线西|International Date Line West
图层|Layers
图标|Icons
图片|Image
图片尚未保存|Image not saved
图片未能保存|Could not save image
图片绘图保存失败|Cannot save image drawing
图表|Chart
图表 / 指标|Chart / indicators
图表交易时段|Chart session
图表全屏|Full screen
图表内容、指标和绘图会保留|Chart content, drawings and indicators stay
图表同步设置无效|Invalid synchronization settings
图表周期必须是回放数据周期的整数倍|Chart interval must be a multiple of replay interval
图表周期无法保存|Chart interval not saved
图表和交易|Chart and trading
图表工具|Chart tools
图表已锁定|Chart locked
图表布局|Chart layout
图表布局比例无效|Invalid layout ratio
图表布局设置无效|Invalid chart layout
图表形态|Chart patterns
图表拖动改单松手生效|Release a chart drag to modify an order
图表时区|Chart time zone
图表时段设置无效|Invalid session settings
图表标签页|Chart tabs
仓位与风险|Position and risk
风险 %|Risk %
快速选择时间周期|Timeframe presets
标签与线条|Labels and lines
标签与线条样式|Label and line styles
参考价标签|Reference price label
保存失败，请重试|Could not save. Try again.
手动汇率|Manual FX rate
进场价格|Entry price
杠杆|Leverage
数量精度|Quantity precision
止盈水平|Take profit
止损水平|Stop loss
预计数量|Est. quantity
留空按风险计算手数。手动手数和杠杆只限制最大数量。|Leave lots blank for risk-based sizing. Manual lots and leverage only cap the size.
进场价格须大于零并符合最小跳动|Enter a positive price aligned to the tick size
检查账户、手数、风险和价格。止盈止损须符合方向和最小跳动。|Check account, size, risk and prices. Use valid ticks and place the target and stop on the correct sides.
超出合约手数范围|Outside contract size limits
目标颜色|Target color
止损颜色|Stop color
文本|Text
信息|Info
统计数据|Statistics
精简统计模式|Compact statistics
始终显示统计信息|Always show statistics
TP 价格偏移|TP price offset
TP 百分比偏移|TP percent offset
TP tick 偏移|TP tick offset
TP 金额|Balance at TP
TP 盈亏|TP P/L
开仓 / 平仓损益|Open / closed P/L
风险 / 回报比|Risk/reward ratio
SL 价格偏移|SL price offset
SL 百分比偏移|SL percent offset
SL tick 偏移|SL tick offset
SL 金额|Balance at SL
SL 盈亏|SL P/L
我的模板|My templates
无指标|No indicators
覆盖|Replace
确认覆盖|Confirm
同名模板将被替换，再次确认后保存。|Confirm to replace the existing template.
输入名称，保存当前图表配置|Enter a name to save this chart setup
确认删除此模板？|Delete this template?
无|None
保存指标和价格轴设置，不包含订单、账户或绘图。|Saves indicators and price scale settings. Excludes orders, accounts and drawings.
图表模板|Chart templates
图表模板保存失败|Cannot save template
图表模板无法读取|Cannot read chart templates
图表窗口设置无效|Invalid chart window
图表窗口顺序无效|Invalid panel order
图表类型|Chart type
图表类型设置无效|Invalid chart type
图表绘图无法读取|Cannot read drawings
图表网格|Grid
图表背景|Chart background
图表获得焦点后按|Focus the chart and press
图表设置|Chart settings
图表设置保存失败|Could not save chart preferences
图表设置无法读取|Cannot read chart preferences
图表选择无效|Invalid chart selection
圆|Circle
圆点|Dot
在|At
在 GitHub 查看各版本的更新内容|See changes on GitHub
在 Hyperprop 创建个人 API 密钥|Create a personal API key in Hyperprop
在「布局」选择分屏|Choose a split view in Layout
在右侧价格轴上滚动缩放价格|Scroll the price axis to zoom vertically
在图表左侧打开绘图工具|Open drawing tools on the left
在图表背景显示当前品种和周期|Show the symbol and interval on the chart background
在图表选取|Pick on chart
在官方网页登录后自动返回|Return automatically after sign-in
在对话框中下单|Trade in a dialog
在所选时段内没有已收线的 1 分钟数据|No closed 1-minute bars in range
在本机加密保存密码|Store encrypted password locally
在独立窗口中显示|Open in separate window
在空白处点右键或长按可选择订单并打开下单栏|Right-click or hold on the chart for order entry
在系统通知栏 / 灵动岛显示当前账户的浮动盈亏|Show account open P&L in notifications / Dynamic Island
在订单面板检查当前环境和账户后提交|Check environment and account before submitting
在输入框里打字不会下单|Typing in fields does not submit orders
在输入框里打字不会触发|Typing in fields does not trigger hotkeys
在这些周期上显示|Show on these intervals
地区时区|Regional time zones
按当地规则自动调整夏令时|Follows local daylight saving rules
全年保持相同偏移|Same offset year-round
均价|Average
坐标|Coordinates
垂直线|Vertical line
基准线|Baseline
基本浪|Primary
基里蒂马蒂|Kiritimati
塔拉瓦|Tarawa
填充|Fill
填充颜色|Fill color
填写起止日期|Enter start and end dates
增加数量|Increase size
处理中|Processing
处理回放记录失败|Could not process replay record
复位|Reset
复制|Copy
复制结果|Copy results
夏令时 06:00 至次日 04:59|Summer 06:00–04:59 next day
夏令时切换产生的不存在或重复时间不可输入|Avoid missing or repeated daylight saving times
外汇|FX
外观与主题|Appearance & theme
外观与图表|Appearance & charts
多|Long
多个月份数据相同|Identical data across contract months
多头仓位|Long position
多头持仓|Long position
多日周期暂不支持常规时段|RTH unavailable for multi-day bars
多档数据需要相应 Level 2 权限|Level 2 permissions required
多空不抵扣|No netting
多选时|When selecting multiple symbols
大循环|Supercycle
天|days
周|week
失败|Failed
头肩形态|Head and shoulders
头部|Head
如 MES|e.g. MES
始终删除锁定的绘图|Always delete locked drawings
委托价格|Order price
子窗口账户设置|Window account settings
子窗口账户设置保存失败|Window accounts not saved
子窗口账户设置无效|Invalid window accounts
子账户|Subaccount
子账户」选择该登录下的交易子账户|Subaccount selects the trading account
子账户不可用|Subaccount unavailable
子账户已触发交易锁定|Subaccount trading locked
子账户最大持仓|Subaccount size cap
子账户自动保护|Auto protection
子账户风控|Subaccount risk
字符|characters
安装|Install
安装包的签名与当前应用不同|Package signature differs
完成|Done
完成编辑|Done
完成配对后可在这里展开入场和出场明细|Expand a matched trade for entry and exit details
完整圆|Full circle
官方登录尚未完成或会话无效|Login incomplete or session invalid
官方网页登录未完成|Web login incomplete
官方网页登录未完成或会话无效|Login incomplete or session invalid
定位图表|Show on chart
实时|Real time
实时更新|Live updates
实时盈亏通知|Live P&L notifications
实时盘口|Live DOM
实线|Solid
实际成交价可能与预估不同|Actual fills may differ
宽度|Width
密码|Password
密钥保存失败|Could not save key
密钥本次不会保存|Key will not be saved
对数|Logarithmic
对象层级保存失败|Could not save object order
对象层级恢复失败|Could not restore object order
对象层级读取失败|Could not read object order
对象树|Object tree
导入 .pine / .txt|Import .pine / .txt
导入 Pine 源码|Import Pine source
射线|Ray
将先撤销现有|First cancel existing
将删除|Delete
将图表移到更早的时间可继续加载历史|Pan left for earlier history
将处理以上|Process
将恢复面板的位置和尺寸|Panel positions and sizes will reset
将清理所有品种|Clear all instruments
将覆盖两个交易商的全部本地模拟余额、仓位、挂单和历史|Overwrite local demo funds, positions, orders and history for both brokers
小时|hours
尚无多档深度|No depth yet
尚未收藏指标|No favorites
尚未检查|Not checked
尝试次数过多|Too many attempts
层级|Layer order
层级颜色|Level colors
展开|Expand
展开下单面板|Expand order panel
展开与收起面板|Expand and collapse panels
展开交易面板|Expand trading panel
展开分类可选择工具|Expand a category to pick a tool
展开列表|Expand the list
展开回放控制栏|Expand controls
展开图例|Expand legend
展开成交明细|Expand fills
展开指标列表|Expand indicators
展开绘图工具|Expand drawing tools
展开账户栏|Expand account bar
展开资产|Expand assets
峰值余额|Peak balance
左三右大|Three left, large right
左二右大|Two left, large right
左右|Side by side
左右拖动可排序|Drag to reorder
左右滑动底部时间轴缩放时间|Swipe the time axis to zoom
左四右大|Four left, large right
左大右三|Large left, three right
左大右二|Large left, two right
左大右六|Large left, six right
左大右四|Large left, four right
左肩|Left shoulder
已下载并校验|Downloaded and verified
已丢弃|Discarded
已使用默认主题|Default theme restored
已使用默认值|Using defaults
已使用默认周期和图例|Default intervals and legend restored
已使用默认尺寸|Default dimensions used
已保存|Saved
已保存为默认|Saved as default
已保存登录|Saved login
已保存的 Pine 指标|Saved Pine indicators
已保存的平仓记录可用于分析|Saved trades remain available for analysis
已保存的登录|Saved logins
已保存的规则不生效|Saved rules inactive
已保存的记录仍可用于分析|Saved records remain available
已保存的账户|Saved accounts
已保存过登录信息时会更快返回|Saved logins return faster
已保留登录|Login kept
已休市|Market closed
已关联的连续合约与当前月份也会一并清理|Linked continuous and front-month data will also be cleared
已关闭|Off
已冻结|Frozen
已删除保存的|Deleted saved
已到期|Expired
已加载历史净盈亏|Loaded historical net P&L
已加载平仓记录|Loaded closed trades
已取消登录|Login canceled
已取消该模拟挂单|Simulated order canceled
已启用|Enabled
已在独立窗口中|Already detached
已完成|Complete
已实现最大回撤|Realized max drawdown
已实现盈亏|Realized P&L
已展开|Expanded
已展开账户列表|Accounts expanded
已平仓|Closed
已开启|Enabled
已开启“跳过交易确认|Skip confirmation is on
已开启键盘下单|Trading hotkeys enabled
已恢复交易确认、关闭键盘下单和成交音效|Restored confirmations and disabled trading hotkeys and fill sounds
已恢复初始默认|Defaults restored
已成交|Filled
已打开的图表将重新加载|Open charts will reload
已拒绝|Rejected
已挂的止损、止盈等减仓单已覆盖持仓|Existing exits cover this position
已按截止前最后一根可用 K 线收盘价平仓|Exited at last close before cutoff
已撤销|Canceled
已收到登录信息|Credentials received
已收起|Collapsed
已收起账户列表|Accounts collapsed
已断开|Disconnected
已断开连接|Disconnected
已是最新版本|Up to date
已显示|Visible
已显示券商的原名|Showing broker names
已显示常用系统|Showing common systems
已暂停开仓和改单|Entries and edits paused
已更新到|Updated to
已最小化|Minimized
已有批量平仓正在处理|Flattening in progress
已有登录窗口|Login window already open
已添加|Added
已添加到图表并保存源码|Added to chart and saved
已清空图表指标|Indicators cleared
已用保证金|Used margin
已登录|Signed in
已知|Known
已知平仓累计盈亏曲线|Cumulative realized P&L
已知每日净盈亏柱状图|Daily net P&L
已知部分盈亏表现|Known P&L
已确认空仓且无挂单|Confirmed flat with no orders
已结束|Ended
已自动平仓并撤销挂单|Positions closed and orders canceled
已解除一致性开仓限制|Consistency restriction lifted
已解除每日软止损限制|Daily soft limit reset
已触及模拟回撤限额|Drawdown limit hit
已触及每日软止损|Daily soft limit reached
已达到今日一致性盈利上限|Daily consistency cap reached
已达到盈利目标|Profit target reached
已达成|Reached
已连接|Connected
已选|Selected
已选择|Selected
已重做|Redone
已重置全部本地模拟数据|All local demo data reset
已锁定|Locked
已锁定在上限|Locked at cap
已锁定在上限（最高净值|Locked at cap (peak equity
已随应用提供|Bundled
市价|Market
市价买入|Market buy
市价买入、按|Market buy, press
市价单|Market order
市价单应立即成交|Market orders fill immediately
市价卖出|Market sell
市场|Market
市场状态|Market status
布宜诺斯艾利斯|Buenos Aires
布局|Layout
布局」设置同一标签页显示几张图|Layout chooses charts per tab
布林带|Bollinger Bands
布里斯班|Brisbane
希夫干草叉|Schiff pitchfork
帕果帕果|Pago Pago
帖子|Post
带宽倍数|Multiplier
带标记线|Line with markers
常规|Regular
常规交易时间|Regular trading hours
常规时段历史尚未完整加载|RTH history is still loading
常规时段对所有品种统一采用芝加哥时间每天 08:30–15:15|RTH uses 08:30–15:15 Chicago time for all instruments
常规时段需要对应的 1 秒或 1 分钟历史数据|RTH requires 1-second or 1-minute history
干草叉|Pitchforks
平仓|Close position
平仓、撤单和减仓单不受限制|Closing, cancellations and reductions allowed
平仓与撤单|Close and cancel
平仓全部子账户|Flatten all subaccounts
平仓全部账户|Flatten all accounts
平仓失败后请到券商核对止损|Verify stops at the broker if closing fails
平仓并锁定|Flatten and lock
平仓时间在该日不存在或不唯一|Ambiguous cutoff time
平仓此子账户|Flatten this subaccount
平仓结果|Flatten results
平仓结果待核对|Flatten status unverified
平仓记录|Closed trades
平台|Platform
平均 K 线为合成价格|Heikin Ashi prices are synthetic
平均K线图|Heikin Ashi
平均振幅（跳）|Average range (ticks)
平均盈亏比|Payoff ratio
平均盈亏比 = 平均盈利 / 平均亏损绝对值|Payoff ratio = average win / absolute average loss
平均真实波幅|Average true range
平多|Close long
平掉|Close
平空|Close short
平行通道|Parallel channel
平顶/平底|Flat top/bottom
年|year
并且已收到券商的交易日数据|Broker trade date required
并删除保存的登录状态、API 密钥和本机缓存的交易分析平仓记录|Delete saved sessions, API keys and cached closed trades
并撤销挂单|and canceled orders
并符合该品种的最小变动单位|and aligned to tick size
并自动适配夏令时|with daylight saving adjustments
并重新生成演示交易|and regenerate demo trades
库|Library
应用|Apply
应用不会用本地数据填充|no local data will be substituted
应用会在本机加密保存登录状态|Login is encrypted on this device
应用会尽量把读不出的原记录另存一份备查|Unreadable records will be backed up if possible
应用会锁定开仓、撤销挂单并提交平仓|Block entries, cancel orders and flatten
应用修改|Apply changes
应用改价|Apply price
""")
    addLabels("""
应用更新|App update
应用未通过 Rithmic conformance 时登录可能被拒绝|Login may require Rithmic conformance
底部箭头展开或收起交易区|Bottom arrow toggles trading panel
延长线|Extended line
开|O
开仓|Open position
开仓单按当前子账户的金额设置自动附加止损止盈|Entry orders attach the subaccount's cash-based SL/TP
开仓自动附加|Attach on entry
开启键盘下单时按键即成交|Hotkeys place orders immediately
开启键盘下单时按键只打开下单栏|Hotkeys open order entry
开始回放|Start replay
开始引导|Start tour
开始日期|Start date
开始日期或时间无效|Invalid start date or time
开始时间|Start time
开盘|Open
开盘价|Open price
张|contracts
张合约|contracts
弧形|Arc
弧线|Arcs
弱磁铁|Weak magnet
弹出与收回标签|Detach and dock tabs
强磁铁|Strong magnet
当前|Current
当前 K 线价格无效|Invalid current price
当前交易商不提供当日盈亏和交易日|Daily P&L and trade date unavailable for this broker
当前交易商不支持在此新增保护|Cannot add protection here
当前交易商不支持在此移除保护|Cannot remove protection here
当前交易商不支持此类型的挂单|Order type unsupported by broker
当前交易商在这里只能改价格|Price changes only
当前交易商每次只允许修改一条保护线|Edit one protection at a time
当前交易子账户|Current trading subaccount
当前保护单不可编辑|Protection editing unavailable
当前列表仍有效|Current list remains active
当前及以上时间周期|This interval and higher
当前及以下时间周期|This interval and lower
当前可见性|Visibility
当前合约暂未返回 Range K 线|No range bars available
当前同步范围|Sync scope
当前品种|Current symbol
当前品种没有绘图|No drawings for this symbol
当前回放数据不支持所选图表周期的步长|Step unavailable for this replay interval
当前回放无法向券商读取更低周期历史|Cannot request lower interval data
当前回放时刻没有已完成的|No completed bar yet
当前图表品种已变更或尚未加载|Chart symbol changed or unavailable
当前图表已添加|On chart
当前图表最多可添加|Max indicators per chart
当前处于禁止过夜限制时段|Overnight restriction active
当前子账户已启用订单风控|Order risk rules enabled
当前子账户已启用订单风控或风控无法读取|Risk controls active or unavailable
当前子账户按风险计算手数|Risk-based sizing is enabled
当前尺寸仍有效|Current sizes still active
当前平台尚未配置官方网页登录组件|Official web login unsupported on this platform
当前报价不可用|No quote available
当前挂单的止损/止盈不可编辑|Cannot edit protection for this order
当前日期早于所选品种的 KXZ 历史|Date precedes available KXZ history
当前时段|Current session
当前显示上次缓存|Showing cached value
当前显示上次缓存的上限|Showing cached limit
当前显示预估结果|Estimates shown
当前更新周期|Current step
当前最多|Max now
当前桌面网页登录组件仅支持 Windows 和 macOS|Desktop login requires Windows or macOS
当前没有可清理的图表缓存|No chart data to clear
当前没有可绑定的未到期合约|No eligible months
当前没有回放缓存|No replay data
当前版本|Current version
当前版本没有改动|Current version unchanged
当前登录|Current login
当前绑定|Current binding
当前连接仍可使用|Connection remains usable
当前速度|Current speed
当前预估亏损超出子账户风险设置|Estimated loss exceeds risk setting
当前预估入场|Estimated entry
当前预估利润低于子账户设置|Estimated profit below target
当前预估风险超过子账户设置|Estimated risk exceeds subaccount limit
当周|This week
当日|Today
当日净值变化|Daily equity change
当日成交量加权均价|Session VWAP
当日涨跌幅|Daily change
形态|Patterns
形状|Shapes
待|Pending
待实时核对|Awaiting live verification
待确认|Pending
循环|Cycle
循环线|Cyclic lines
微浪|Minuette
必填|Required
必要时减少手数|Quantity may be reduced
快捷键|Hotkeys
快照|Snapshot
快线|Fast
快速下单|Quick trade
快速查看图表、自选、绘图和工作区常用入口|Explore charts, favorites, drawings and workspace tools
总盈亏|Total P&L
总览|Overview
总量|Total volume
恢复全部周期|Reset all intervals
恢复初始默认|Restore defaults
恢复原名|Restore name
恢复已保存登录|Restore saved logins
恢复此主题默认颜色|Restore default colors
恢复逐笔显示|Resume tape
恢复默认参数|Reset inputs
恢复默认尺寸|Reset size
恢复默认高度|Reset height
恭喜达成盈利目标|Profit target reached
慢线|Slow
成交|Fills
成交一条|When one fills
成交价可能变化|Fill price may change
成交记录|Fills
成交量|Volume
成交量蜡烛|Volume candles
成交音效|Fill sounds
成功|Success
我的买|My bids
我的卖|My asks
或|or
或按需重置本地模拟账户|or reset the local demo account
或按风险金额计算手数|or size by risk
或点「随机开始」生成日期|or choose Random start
或状态无法确认|or unknown status
或留空使用券商可用范围|or leave blank for broker availability
或直接平仓|or close the position directly
或磁盘空间不足|or insufficient disk space
或等待新的逐笔|or wait for trades
截止时间自动平仓并撤单|Flatten and cancel at cutoff
所有时间周期|All intervals
所有模拟挂单将撤销|All working orders will be canceled
所有账户|All accounts
所请求品种在当前回放时间没有可用 K 线|No bar available at replay time
所选开始时间之后没有已收线的 1 分钟数据|No closed 1-minute bars after start
所选时间内没有订单|No orders in this range
所选时间范围未加载|Range not loaded
扇形|Fan
手|lots
手动|Manual
手动平仓|Manual close
手动绑定|Manual binding
手动绑定到期合约|Bind to a contract month
修改绑定合约|Change the bound contract
在「行情」自选列表中，右键点击或长按 Tradovate 连续合约（如 @ES）。核对合约代码和到期日，选择未到期的合约，点击「确认绑定」。报价和新订单将使用所选合约，已有持仓和挂单不变。|In the Watchlist, right-click or long-press a Tradovate continuous contract such as @ES. Check the symbol and expiry, select an unexpired contract and choose “Confirm binding”. Quotes and new orders use that contract. Existing positions and working orders stay unchanged.
手数|Size
手数与品种限制|Size and symbol limits
手数必须大于零|Size must be positive
手数或品种代码不合法|Invalid size or symbol
手数按合约步长向下取整|Quantity rounds down to the contract step
手续费|Fees
打开|Open
打开下单栏填写|Open order entry to set
打开下单栏填写 SL|Open order entry to set SL
打开下单栏填写止损价|Open order entry to set a stop
打开下单栏并选好买入或卖出|to open order entry with the side selected
打开下单面板|Open order panel
打开官方登录页|Open official sign-in page
打开导航栏的「行情|Open Watchlist in navigation
打开链接|Open link
把布局移到独立窗口|to move the layout to a new window
折线|Polyline
报价|Quotes
拉各斯|Lagos
拖出图表布局|Detach chart layout
拖动回放控制栏|Drag replay controls
拖动图表平移|Drag to pan
拖动工具条|Drag toolbar
取消选择|Deselect
拖动指标窗口上沿调整高度|Drag the top of an indicator pane to resize
拖动排序|Drag to reorder
拖动收藏栏|Drag favorites
拖动收藏栏的手柄可换位置|Drag the handle to move it
拖动设置|Drag to set
拖动设置止损|Drag to set stop loss
拖动设置止盈|Drag to set take profit
拖动调整|Drag to resize
拖动调整图表大小|Drag to resize charts
持仓|Positions
持仓、未成交开仓挂单和新单合计|Total positions, working entries and new orders
持仓与订单|Positions & orders
持仓中|Open
持仓和订单|Positions and orders
持仓浮盈亏|Open position P&L
盈亏显示|P&L display
数据待核对|Data unconfirmed
面板位置和尺寸将恢复默认|Panel positions and sizes will reset
已核对|Verified
当前无持仓和挂单|No open positions or working orders
当前已空仓|Position is flat
仍有挂单|Working orders remain
请核对止损止盈单|Check your stops and targets
交易状态仍待核对|Trading status is still pending
请勿重复下单|Do not resubmit the order
切换为 Ticks|Show P&L in ticks
切换为金额|Show P&L in money
持仓过夜|Overnight
持平|Flat
挂|Working
挂单|Working orders
挂单不预占保证金|Working orders do not reserve margin
挂单中|Working
挂单价格方向不正确|Invalid order direction
挂单价格无效|Invalid order price
挂单已成交、已撤销或已更新|Order filled, canceled or updated
挂单已成交、已撤销或止损/止盈已更新|Order filled, canceled or protection changed
挂单已成交、已撤销或版本已更新|Order filled, canceled or changed
挂单已更新|Working order changed
挂单提交后或市价单成交后可调整止损止盈|You can edit protection after submission or fill
挂单触发时保护价无效|Invalid protection at trigger
指数化为 100|Indexed to 100
指数平滑异同平均|MACD
指数移动平均|Exponential moving average
指标|Indicators
指标 ID 重复|Duplicate indicator ID
指标保存失败|Could not save indicators
指标可见范围无效|Invalid visibility range
指标和交易使用原始行情|Indicators and orders use actual prices
指标恢复失败|Could not restore indicators
指标窗口比例超出范围|Indicator height out of range
指标缺少 ID|Missing indicator ID
指标设置|Indicator settings
指标设置无法保存|Indicator settings not saved
指标设置无法读取|Cannot read indicator settings
指标顺序|Indicator order
指示牌|Signpost
按|Press
按 Enter 确认|Enter to confirm
按 Esc 取消|Esc to cancel
按价格汇总的挂单量|Working volume by price
按券商交易日计算|Uses broker trade date
按券商可用范围保留|Keep broker history as available
按已加载的日内 K 线及成交量近似计算|Estimated from loaded intraday bars and volume
按平仓日汇总|Grouped by exit date
按平仓时间汇总|Grouped by exit time
按当前可成交报价执行|At current executable price
按当前回放价格平仓|Close at replay price
按当前报价估算|Based on current quote
按所选时区的平仓自然日归类|By exit date in selected time zone
按持仓均价计算跳数|Ticks measure movement from the average entry price
持仓和 SL/TP 按入场价计跳，不乘手数。|Position and SL/TP ticks measure the move from entry, regardless of size.
持仓和 SL/TP 均显示盈亏金额。|Show P&L in money for positions, SL and TP.
按持仓均价计算跳数，不乘手数。账户汇总仍显示金额。|Ticks measure price movement from average entry, regardless of size. Account totals stay in money.
按整笔订单的金额和手数计算止损止盈|SL/TP uses total order value and size
按最新成交与券商结算价计算|Based on last trade and broker settlement
按每个品种的持仓加未成交开仓挂单可能形成的最大持仓合计|Sum of worst-case positions across symbols
按涨跌颜色绘制|Use up/down colors
按订单更新时间筛选|Filter by order update time
按输入数量下单|Use entered quantity
按键即下单|Submit on key press
按键即成交|Hotkeys trade immediately
按键后先弹确认框|Hotkeys request confirmation
按键后确认|Confirm after hotkey
按需增加到设置的上限|Cache grows up to the selected limit
按风险计算手数还需要单笔最大数量|Risk sizing requires a maximum per order
按默认宽度显示|Using default width
换日方式可切换|Day boundary can be changed
授权已失效|Authorization expired
授权已通过|Activated
授权未保存|License not saved
授权码|Activation code
授权码已更换|Code changed
授权码无效|Invalid code
接口未明确标识|API did not specify
推进|Step
提交|Submit
提交买入订单|Submit buy order
提交卖出订单|Submit sell order
提交时会按最新报价和账户状态重新校验|Quotes and account are checked at submission
提交时会重新校验报价、账户状态和订单风控|Quotes, account and risk are checked on submission
提交时按最新报价复核风险|Risk is checked at the latest price
提交时按最新报价重算自动止损止盈|Cash-based SL/TP is recalculated on submission
搜索|Search
搜索城市或 UTC 偏移|Search cities or UTC offsets
没有匹配的时区|No matching time zones
恢复默认|Reset
交易与盈亏|Trading and P&L
搜索绘图或指标|Search drawings or indicators
没有匹配的对象|No matching objects
当前没有绘图或指标|No drawings or indicators yet
搜索公司或系统|Search firm or system
搜索失败|Search failed
搜索指标|Search indicators
搜索服务器合约|Search server contracts
搜索超时|Search timed out
搜索连续合约|Search continuous contracts
搞笑功能|Fun sounds
撤单|Cancel order
撤单后将移除这项保护|Canceling removes this protection
撤销|Cancel
撤销到重新下单之间约 1–2 秒没有这条|Unprotected for 1–2 seconds during replacement
撤销止损|Cancel stop loss
撤销止盈|Cancel take profit
撤销此模拟挂单|Cancel this simulated order
播放|Play
播放和单步|Play and step
操作|Actions
操作可见|Actions visible
操作失败|Action failed
操作已收起|Actions collapsed
操作已生效|Applied
操作提示|Notice
支持 Range 的行情源可按价格范围成柱|Supported feeds can build range bars
收|C
收回|Dock
收回标签|Dock tab
收益 / 风险|Reward / risk
收盘|Close
收盘价|Close price
收盘价匹配|Close match
收藏|Favorite
收藏保存失败|Could not save favorites
收藏周期最多|Maximum favorites
收藏工具栏|Favorites toolbar
收藏指标|Favorites
收起|Collapse
收起下单面板|Collapse order panel
收起交易面板|Collapse trading panel
收起回放控制栏|Collapse controls
收起图例|Collapse legend
收起成交明细|Collapse fills
收起指标列表|Collapse indicators
收起更多设置|Less
收起绘图工具|Collapse drawing tools
收起行情面板|Collapse watchlist
收起设置|Collapse settings
收起账户栏|Collapse account bar
收起资产|Collapse assets
改单价格无效|Invalid edit price
改良希夫干草叉|Modified Schiff pitchfork
放大|Zoom in
放大图表|Zoom in
数值超过支持范围|Value out of range
数据源无法确认更早历史|Source cannot verify earlier history
数据范围受券商返回的历史记录限制|Limited to broker history
数据表|Data table
数量|Quantity
数量:|Quantity:
数量不符合合约手数限制|Quantity violates lot rules
数量为张|Quantities in contracts
数量保持|Quantity stays
数量取下单面板|Quantity comes from order entry
数量无效|Invalid quantity
数量等于持仓|Size equals position
数量（|Quantity (
固定 UTC 偏移|Fixed UTC offsets
文件中没有 Pine 源码|No Pine source found
文件中的 UTF-16 文本不完整|Incomplete UTF-16 text
文件头或月度索引无效|Invalid header or month index
文字|Text
文本框|Text box
锚定文字|Anchored text
文字颜色|Text color
文本和注释|Text and notes
斐波那契|Fibonacci
斐波那契回撤|Fib retracement
斐波那契圈|Fib circles
斐波那契时区|Fib time zone
斐波那契楔形|Fib wedge
斐波那契螺旋|Fib spiral
斐波那契趋势扩展|Trend-based Fib extension
斐波那契趋势时间|Trend-based Fib time
斐波那契通道|Fib channel
斐波那契速度阻力弧|Fib speed resistance arcs
斐波那契速度阻力扇|Fib speed resistance fan
斜体|Italic
断开|Disconnect
断开当前连接|End this connection
断开连接|Disconnect
新|New
新交易日开始|New trading day
新交易日的解锁记录保存失败|Cannot save new session unlock
新价格|New price
新入场价|New entry
新布局的绘图设置无法保存|New layout drawings not saved
新建标签|New tab
新建窗口|New window
新建窗口失败|Cannot create window
新建第二个标签后|Create a second tab
新建订单|New order
新成交在上方|Newest first
新手引导|Getting started
新手引导进度保存失败|Cannot save guide progress
新数量（|New quantity (
新止损 SL（保留原价或修改）|New SL (keep or edit)
新止损 SL（留空移除）|New SL (blank to remove)
新止盈 TP（保留原价或修改）|New TP (keep or edit)
新止盈 TP（留空移除）|New TP (blank to remove)
新版本校验未通过|Update verification failed
新画的|New
新的止损/止盈在入场成交后生效|New SL/TP activates on entry fill
新绘图同步范围|Sync new drawings
新绘图在布局中同步|Sync new drawings in layout
新绘图在本机全局同步|Sync new drawings on this device
方向|Side
方案名称含 NYC|Plan name includes NYC
旋转矩形|Rotated rectangle
旗标|Flag
无历史回补|No backfill
无成交量数据|No volume data
无成交量数据时留空|Blank when volume unavailable
无持仓或挂单|No positions or orders
无止损|No limit
无法从绘图创建挂单|Cannot create order from drawing
无法从绘图创建模拟挂单|Could not create order from drawing
无法使用盈亏锁定|P&L lock unavailable
无法保存图表交易时段|Could not save chart session
无法保存图表周期|Could not save interval
无法写入 macOS 钥匙串|Cannot write macOS keychain
无法删除 macOS 钥匙串项（|Cannot delete macOS keychain item (
无法启动安全登录窗口|Cannot start secure sign-in
无法唯一确定|No unique match
无法复核子账户止损止盈|Cannot verify brackets
无法复核金额止损止盈的入场价|Cannot verify bracket entry
无法完整删除该品种的回放缓存|Cannot remove entire replay cache
无法恢复|Cannot restore
无法恢复退出前的窗口设置|Cannot restore window settings
无法打开官方登录窗口|Cannot open login window
无法打开系统安装界面|Cannot open installer
无法按绘图风险计算手数|Cannot calculate size from drawing risk
无法换算金额止损止盈|Cannot calculate cash brackets
无法模拟下单|Simulated order failed
无法用前一交易日区分候选月份|Previous session did not resolve the tie
无法确认没有持仓和挂单|Cannot verify flat status
无法计算一致性额度|Cannot calculate consistency cap
无法计算危险度|Cannot calculate risk
无法计算回放跨周期数据|Cross-interval calculation failed
无法计算订单预览|Order preview unavailable
无法计算金额止损止盈|Cannot calculate cash brackets
无法读取|Cannot read
无法读取 macOS 钥匙串（|Cannot read macOS keychain (
无法读取保存的登录信息|Cannot read saved login
无法读取回放缓存列表|Cannot list replay cache
无法读取子窗口账户设置|Cannot read window accounts
无法读取未到期合约|Cannot load unexpired contracts
无法读取本机授权记录|Cannot read activation
无法读取缓存列表|Cannot list cache
无法读取订单风控设置|Cannot read order risk settings
无法读取该文件|Cannot read file
无法读取随应用提供的 Pine 库包|Cannot read bundled Pine libraries
无法读取随附 Pine 指标|Cannot read bundled indicators
无法读取风控设置|Cannot read risk controls
无法退出|Cannot exit
无真实资金|No real funds
日|Sun
日、周、月均值按有平仓交易的自然日、周和月计算|Averages use periods with closed trades
日亏损规则|Daily loss
日内|Intraday
日历|Calendar
日历月份|Calendar month
日均盈亏|Daily average
日期和价格范围|Date and price range
日期范围|Date range
日线|Daily
日线历史|Daily history
日线及以上|Daily and above
日线及以上不显示|Hidden on daily or higher
日线及以上需券商结算数据|Daily and higher require broker settlements
日线回放数据读取失败|Could not load replay daily bars
日线核对未完成|Daily match failed
日终|End of day
日终追踪|EOD
旧版本没有及时退出|Previous version did not exit
时区保存失败，请重试。|Could not save the time zone. Try again.
时钟显示回放推进到的历史时间|The clock shows historical replay time
时间|Time
时间 UTC|Time UTC
时间周期可见性|Interval visibility
时间层级|Time levels
时间循环|Time cycles
时间未提供|Time unavailable
星期一|Monday
星期三|Wednesday
星期二|Tuesday
星期五|Friday
星期六|Saturday
星期四|Thursday
星期日|Sunday
星期表现|Weekday performance
昨日收盘价与成交量匹配（非券商确认）|Previous close and volume match (unconfirmed by broker)
是否保存本次回放|Save this replay?
显示|Show
显示中点|Show midpoint
显示买卖价|Show bid and ask
显示 Bid / Ask|Show Bid / Ask
显示交易日分割线|Show session dividers
显示价格|Show prices
显示价格标签|Show price labels
显示北京时间|Beijing time
显示历史交易|Show past trades
历史成交标记|Trade execution markers
在图表上显示历史成交的买卖位置和连线|Show past executions and trade lines on charts
全部周期|All intervals
收藏周期|Favorite intervals
点击星标，将周期加入滚轮|Star an interval to add it to the wheel
显示密码|Show password
显示层级比例|Level ratios
显示已暂停|Display paused
显示当前快照|Current snapshot
显示授权码|Show code
显示最后快照|Last snapshot
显示统计信息|Show statistics
显示角度线|Show angle lines
普拉亚|Praia
暂不可下单|Trading unavailable
暂不能从分钟线安全合成|Cannot safely build from minutes
暂不能修改|Cannot edit now
暂不能冻结设置|Cannot freeze settings yet
暂不能创建挂单|Cannot create working order
暂不能开仓|Entries blocked
暂停|Pause
暂停或继续模拟行情|Pause or resume simulated quotes
暂停模拟行情|Pause simulated quotes
暂停行情|Pause quotes
暂停逐笔显示|Pause tape
暂无|None
暂无 Bid/Ask 报价|No bid/ask
暂无内置指标|No built-in indicators
暂无可用深度|No depth available
暂无备注|No notes
暂无已保存的回放记录|No saved replays
暂无已加载平仓记录|No closed trades loaded
暂无已平仓交易|No closed trades
暂无已知盈亏数据|No known P&L
暂无已配对交易|No matched trades
暂无平仓交易|No closed trades
暂无成交|No fills
暂无持仓|No positions
暂无挂单|No working orders
暂无数据|No data
暂无活动|No activity
暂无自选品种|Empty watchlist
暂无行情|No market data
暂时不能更新|Update unavailable
暂时无法检查|Cannot check now
暂时无法读取系统列表|System list unavailable
暂时无法连接|Connection unavailable
暂时无法验证授权码|Cannot verify code now
曲线|Curve
曲线为 CVD|Line shows CVD
曲线为回放采样净值|Curve uses sampled replay equity
更多|More
更多设置|More settings
更换密钥（留空使用已保存密钥）|Replace key (blank to keep saved key)
更改主题、图表时区、水印和交易日分割线|Change theme, time zone, watermark and session dividers
更改后重新连接行情生效|Reconnect the feed to apply
更新|Update
更新信息无法核实|Cannot verify update
更新到|Update to
更新日志|Changelog
更新时间|Updated
更新程序没有启动|Updater failed to start
更新说明或手动下载|release notes or download manually
更新连续合约|Refresh contracts
更新连续合约失败|Contract refresh failed
更早历史加载失败|Earlier history failed to load
更早的回放 K 线读取失败|Could not load earlier replay bars
曼谷|Bangkok
最低价|Low
最低余额|Minimum balance
最右侧图标用来展开或收起行情、下单、持仓、分析等面板|Right-side icons toggle watchlist, orders, positions and analytics
最后成交价|Last price
最多|Max
最多两位小数|Up to two decimals
最多保存 20 个模板|Up to 20 templates
最多同时打开|Max open
最大|Max
最大值|Max
最大允许亏损|Max permitted loss
最大化|Maximize
最大回撤额度必须小于初始资金|Drawdown must be below starting funds
最大总亏损|Max total loss
最大持仓（|Max position (
最大日亏损|Max daily loss
最大日亏损必须大于零|Daily loss limit must be positive
最小价格跳动|Minimum tick
最小值|Min
最小化|Minimize
最小化下单面板|Minimize order panel
最小成交量（张）|Min volume (contracts)
最新价格标签|Last price label
""")
    addLabels("""
最新价格线|Last price line
最早可选|Earliest
最早日期以所选品种都可用的历史为准|the start date requires history for all
最近|Last
最近 12 根|Latest 12 bars
最高价|High
最高净值|Peak equity
月|month
月份待确认|Contract month pending
月均盈亏|Monthly average
月度表现|Monthly performance
月线|Monthly
有效|Valid
服务器也可能调整关联订单|Broker may adjust related orders
服务器地址已变更|Server address changed
服务器委托|Broker order
服务器撤销另一条|broker cancels the other
服务器确认撤销后|Once cancellation is confirmed
期货|Futures
未使用返回内容|Response ignored
未占用保证金|No margin reserved
未发送交易指令|No trading instructions sent
未取得券商的回撤规则|No broker drawdown rules
未启用|Disabled
未填单笔最大数量|Order limit missing
未完成|Incomplete
未成交|Unfilled
未找到品种|No instruments found
未找到已发布的版本|No published release
未显示汇总|Summary unavailable
未登录|Signed out
未知|Unknown
未知 / 服务器校验|Unknown / broker verification
未知方向不计入 Delta|Unknown side excluded from delta
未确认全部撤单和平仓|Cancellation and flattening unconfirmed
未计入|Excluded
未计手续费与成交滑点|Excludes fees and slippage
未设置|Not set
未设置限制|No limits
未识别包|Unknown packets
未连接|Disconnected
未选择|None selected
未配置原生登录窗口|Native sign-in unavailable
未重发交易指令|No orders resubmitted
未锁定|Unlocked
末列三图|Three in last column
末列两图|Two in last column
本交易日盈亏|Session P&L
本地|Local
本地 KXZ|Local KXZ
本地 Pine 库源码总量超过限制|Local source limit exceeded
本地历史包优先|Local history first
本地模拟|Local demo
本月|This month
本月平仓记录|Closed this month
本机 Tradovate K 线缓存|Local Tradovate bars
本机全局同步|Sync on this device
本机分析缓存一并清除|Local analytics will also be cleared
本机回放缓存|Local replay cache
本机已保存|Saved locally
本机风控记录无法读取|Cannot read local risk settings
本次只改入场价|Only entry price changes
本次回放|Current replay
本次回放仅临时保留|Temporary replay
本次回放已保存|Replay saved
本次回放已自动平仓并撤销挂单|Positions closed and orders canceled
本次校验失败|Verification failed
本次模拟仓位和挂单将清除|Positions and orders will be cleared
本次模拟持仓将按回放价平仓|Positions will close at replay prices
本次订阅|This subscription
本次载入|Loaded
本设备的安全存储不可用|Secure storage unavailable
查看|View
查看交易|View trades
查看占用与清理|View usage and clear
查看和管理本机保存的账户登录|Manage logins stored on this device
查看并管理所选子账户的风控规则|View and manage risk rules for the selected subaccount
查看当前版本、检查更新和管理启动时自动检查|View the current version and manage update checks
查看当前登录与子账户状态|View login and subaccount status
查看当前账户的交易与操作记录|View trades and activity for this account
查看更新说明|Release notes
查看本次回放分析|Analyze this replay
查看本次回放或选择已保存的记录|View this replay or a saved session
查看活动记录|View activity
查看订单记录|Order history
查看账户连接、交易偏好、图表与缓存等设置在哪|Find account, trading, chart and cache settings
查询|Search
查询合约|Find contracts
柱 Delta|Bar delta
柱体颜色跟随 K 线涨跌|Bar color follows candle direction
柱值为差离线与信号线之差的两倍|Twice the difference between MACD and signal
柱状图|Columns
标注|Callout
标签数|Tags
校验中|Validating
样式|Style
核实中|Verifying
根|bars
根K线|bars
根数上限和清理操作只应用于这部分数据|Limits and removal apply only to this data
桌面布局保存失败|Layout not saved
桌面布局无法读取|Cannot read layout
检查依赖并编译|Check dependencies and compile
检查并|Review and
检查并下单|Review order
检查时间|Last check
检查更新|Check for updates
检查重置操作|Review reset
椭圆|Ellipse
模拟|Simulated
模拟K线|Ghost feed
模拟仓位和挂单将清除|Simulated positions and orders will be cleared
模拟仓位已平仓|Position closed
模拟仓位或止损/止盈已更新|Position or SL/TP updated
模拟余额|Simulated balance
模拟存档无法读取|Cannot read demo archive
模拟已暂停|Simulation paused
模拟挂单|Simulated order
模拟挂单不存在|Simulated order missing
模拟挂单修改无效|Invalid simulated order edit
模拟时间每秒推进 15 秒|Each second advances 15 simulated seconds
模拟订单无效|Invalid simulated order
模拟运行中|Simulation running
模板名称|Template name
模板名称须为 1–48 个字符|Template name must contain 1–48 characters
横线|Cross line
橡皮擦|Eraser
檀香山|Honolulu
次|times
次级浪|Minor
次要文字|Secondary text
次请求|requests
止损|Stop loss
止损 SL|Stop loss SL
止损/止盈|SL/TP
止损/止盈尚未改变|SL/TP unchanged
止损:|Stop:
止损、止盈等减仓单不占额度|Excludes exit orders such as SL/TP
止损、止盈等减仓单由应用保留到平仓确认后再撤|Keep protective exits until flat is confirmed
止损不能移除|Stop cannot be removed
止损以普通 Stop 单提交|Submit a standalone stop
止损价|Stop price
止损价 SL（可在图表拖动）|Stop loss SL (drag on chart)
止损价格无效或方向不正确|Invalid stop price or direction
止损净盈亏|Stop net P&L
止损单|Stop loss order
止损向较小亏损取整|Stops round toward smaller loss
止损毛盈亏|Stop gross P&L
止损离入场价越近|Closer stops
止损等减仓单由应用保留到平仓确认后再撤|Keep protective exits until flat is confirmed
止损线|Stop loss line
止损距离小于合约允许的最小距离|Stop distance below minimum
止损预览|Stop loss preview
止损（Stop）和止盈（Limit）作为一组 OCO 提交|Submit stop loss and limit target as OCO
止损／突破|Stop
止盈|Take profit
止盈 TP|Take profit TP
止盈不能移除|Target cannot be removed
止盈以普通 Limit 单提交|Submit a standalone limit
止盈价|Target price
止盈价格无效或方向不正确|Invalid target price or direction
止盈净盈亏|Target net P&L
止盈单|Take profit order
止盈只能设得更远|Target can only move further
止盈向较大利润取整|Targets round toward larger profit
止盈止损须位于入场价的正确两侧|SL and TP must straddle entry correctly
止盈毛盈亏|Target gross P&L
止盈线|Take profit line
止盈预览|Take profit preview
正在下载|Downloading
正在准备历史数据|Preparing history
正在切换窗口|Switching windows
正在切换订单流订阅|Switching order flow
正在加载|Loading
正在加载下一批 1 分钟 K 线|Loading next 1-minute batch
正在加载历史|Loading history
正在加载当前图表合约|Loading chart instrument
正在加载指标|Loading indicators
正在同步|Syncing
正在向券商获取|Fetching from broker
正在向券商获取交易日|Fetching broker trade date
正在处理|Processing
正在将账户信息传回应用|Returning account information
正在恢复|Restoring
正在恢复已保存的登录|Restoring saved logins
正在打开官方登录窗口|Opening login window
正在撤单和平仓|Canceling and flattening
正在查找合约|Looking up contracts
正在校验|Verifying
正在核实主力|Verifying front month
正在核对 Hyperprop 基础上限|Checking Hyperprop limit
正在核对券商上限|Checking broker limit
正在检查|Checking
正在检查授权|Checking license
正在比较上一交易日收盘价与成交量|Checking previous close and volume
正在清理|Clearing
正在确认可下单数量|Checking capacity
正在等待该品种的历史 K 线|Waiting for symbol history
正在绑定|Binding
正在获取券商 Range 行情|Retrieving range data
正在补充|Loading gaps
正在读取|Reading
正在读取 KXZ 日期|Reading KXZ dates
正在读取常规时段历史 K 线|Loading RTH bars
本次未确认数量上限，可使用右上角的平仓功能。|Maximum not confirmed. You can use the flatten controls at the top right.
本次未确认交易数量，可使用右上角的平仓功能。|Quantity not confirmed. You can use the flatten controls at the top right.
正在读取更早的历史 K 线|Loading earlier bars
正在读取更早的回放 K 线|Loading earlier replay bars
正在读取未到期合约|Loading unexpired contracts
正在读取本地历史|Reading local history
正在连接 Rithmic（|Connecting to Rithmic (
正在连接服务器账户|Connecting to broker
正在重启并更新到|Restarting and updating to
正在验证|Verifying
正弦线|Sine line
此图表的 Pine 指标需要时间周期|Pine indicators require a time interval
此处不推算缺失历史、不生成评分或交易建议|Missing trades are not inferred. No ratings or recommendations
此指标没有可调输入|No adjustable inputs
此操作不能撤销|This cannot be undone
此脚本的绘图样式由源码定义|Script defines drawing styles
此设置不限制下单|This setting does not restrict orders
此运行方式请从发布页手动下载|Download manually from releases
此连接未提供盘口|DOM unavailable
此连接未提供订单流|Order flow unavailable
步|step
步长|Step
步长控制每次推进多少历史时间|Step controls the bar interval
段|segments
段读取失败|segment read failed
每1秒更新|Updates per second
每个品种、周期和时段后台先缓存约|Initial bars per symbol, interval and session
每个品种、周期和时段最多|Max per symbol, interval and session
每个品种最多|Limit per symbol
每个标签可保留自己的品种、周期和分屏|Each tab keeps symbols, intervals and layout
每品种、周期最多|Max per symbol and interval
每日|Daily
每日平仓时间（芝加哥）|Daily cutoff (Chicago)
每日盈亏日历|Daily P&L calendar
每日软止损自动平仓|Soft loss limit exit
每档 tick|Ticks per level
每次只能修改一条保护线|Edit only one protection at a time
毛|Gross
毛盈亏|Gross P&L
水印|Watermark
水平参考线|Horizontal levels
水平射线|Horizontal ray
水平线|Horizontal line
水平镜像|Mirror
江恩|Gann
江恩和斐波那契工具|Gann and Fibonacci tools
江恩扇|Gann fan
江恩正方|Gann square
江恩箱|Gann box
没有匹配的指标|No matches
没有参数|No inputs
没有可以处理的子账户|No eligible subaccounts
没有可用的平仓 K 线|No exit bar available
没有可设置的线|No editable lines
没有可配色的线|No editable colors
没有同步|No sync
没有开始更新|Update not started
没有更高的正式版本|No newer release
没有独立窗口|No detached panels
波动|Volatility
波段倍数 1|Band multiplier 1
波段倍数 2|Band multiplier 2
波段倍数 3|Band multiplier 3
注释工具|Annotations
活动记录|Activity
浅色|Light
测量|Measure
浏览器密码、服务器订单和仓位不受影响|Browser passwords and broker orders and positions remain unchanged
浪级|Wave degree
浮动|Trailing
浮动回放控制栏|Float controls
浮动盈亏|Open P&L
浮动盈亏 USD|Open P&L USD
浮动盈亏使用所选行情源估算|Open P&L estimated from selected feed
浮动盈亏（估算）|Open P&L (est.)
浮动追踪|TDD
涨跌|Change
深度为空时不补造价格或挂单量|No estimates when depth is empty
深度数量为张|Sizes in contracts
深色|Dark
添加|Add
添加交易品种|Add instrument
添加列|Add column
添加到图表|Add to chart
添加参考线|Add level
添加品种后在这里查看实时买卖价|Add instruments to see real-time bids and asks
添加层级|Add level
添加或重新登录 Demo / Live 账户|Add or sign in to a Demo / Live account
添加或重新连接 Tradovate、Rithmic|Add or reconnect Tradovate or Rithmic
添加指标|Add indicator
添加指标失败|Cannot add indicator
添加止损 / 止盈|Add SL / TP
添加自定义 Range|Add custom range
添加自定义周期|Add custom interval
添加行|Add row
清理|Clear
清理所选|Clear selected
清理该品种在本机保存的全部回放周期|Clear all local replay intervals for this symbol
清空|Clear
清空搜索|Clear search
清空本地模拟交易并恢复初始资金|Clear local demo trades and reset funds
清除|Clear
清除全部|Clear all
清除后将断开本机已保存的 Tradovate、Rithmic 和 Hyperprop 连接|Disconnect saved Tradovate, Rithmic and Hyperprop connections
清除已保存登录|Clear saved logins
清除已保存登录失败|Could not clear logins
清除并重置|Clear and reset
滚动|Scroll
滚动窗口|Rolling window
滚轮前后移动图表|Scroll to pan
滚轮改为前后移动|Scroll to pan
滚轮缩放时间|Scroll for time zoom
激活此窗口|Activate window
点|Point
点 + 搜索并添加品种|Press + to search and add symbols
点 1m、5m 等切换时间周期|Select 1m, 5m or another interval
点“确定”后这个图形也改用|Click OK to apply here too
点「重新开始」可选择是否保存本次记录|Restart offers a choice to save
点一下图表后|Click the chart first
点一下这里|Click here
点击图表设置|Click the chart to set
点击打开系统安装界面|Open installer
点击播放或前进一步显示首根 K 线|Play or step to see the first bar
点击日期后|Select a date
点击查看详情|Click for details
点右上方账户栏|Use the account bar at top right
点右侧箭头按当前步长推进一次|Right arrow advances one step
点工具旁的星标可加入收藏|Star tools to add favorites
点差|Spread
点弹出图标或拖离标签栏|Click detach or drag it away
点按解锁|Click to unlock
点播放或暂停控制自动推进|Play or pause automatic playback
点标签切换整套图表|Switch layouts using tabs
点独立窗口的「收回标签」可返回主窗口|Dock tab returns it to the main window
点线|Dotted
点绘图工具旁的星标后|Star a drawing tool
点铅笔编辑自选|Use the pencil to edit
点顶部 + 新建标签|Press + to add a tab
爆号线|Liquidation level
状态以服务器为准|Server status applies
独立弹窗|Pop-up
独立窗口|Detached window
现金余额|Cash balance
甘比尔群岛|Gambier Islands
生效|Active
用上方账户栏切换已连接的平台登录和交易子账户|Use the top bar to switch logins and trading subaccounts
用导航栏切换账户、行情、图表和设置|Use navigation for accounts, watchlist, charts and settings
用户名（Rithmic 登录 ID）|Username (Rithmic ID)
用逗号或换行分隔|Separate with commas or newlines
电子交易时间|Electronic trading hours
电子盘|Electronic session
画图工具|Drawing tools
画水平线|Draw horizontal line
画笔|Brushes
界面|Interface
留空不限）|blank for unlimited)
留空即恢复原名|Leave blank to reset
留空可关闭对应设置|Leave blank to disable
登录|Login
登录 Rithmic|Sign in to Rithmic
登录 Test / Paper / Live 系统|Sign in to Test / Paper / Live
登录 Tradovate|Sign in to Tradovate
登录交易账户|Sign in to trade
登录信息未能传回应用|Could not return credentials
登录已过期|Session expired
登录成功|Login successful
登录时将由服务器验证|Server verifies at login
登录状态|Login status
登录状态保存失败|Cannot save login
登录由 Tradovate 认证服务处理|Tradovate handles authentication
登录组件未构建|Login component missing
登录被拒绝|Login denied
登录账户|Login account
登录账户别名|Login alias
百分比|Percent
的|of
的 1 分钟 KXZ 缺失或无法读取|1-minute KXZ missing or unreadable
的 Tradovate 本机 K 线缓存及所有标签页中的 Tradovate 图表|Tradovate cache and charts in all tabs
的别名|alias
的到期合约|contract month
的回放日期|replay dates
的回放缓存|replay cache
的绘图更改|drawing changes
的这条回放记录及其已平仓交易|and its closed trades
盈亏|P&L
盈亏:|P&L:
盈亏按挂单入场价估算|P&L estimated at order entry
盈亏数字|P&L figures
盈亏表现|Performance
盈利|Profit
盈利因子|Profit factor
盈利因子 = 总盈利 / 总亏损绝对值|Profit factor = total profit / absolute total loss
盈利数字|Profit figures
盈利目标|Profit target
盈利目标自动平仓|Profit target exit
盈利目标过小|Target too small
盈利目标（|Profit target (
盘口随当前活动窗口切换|DOM follows active window
目录恢复后才能操作|Wait for the catalog to recover
目标|Target
目标:|Target:
相对强弱指标|Relative strength index
知道了|OK
矩形|Rectangle
硬止损|Hard limit
确定|OK
确定重置|Confirm reset
确认|Confirm
确认修改|Confirm changes
确认后会按最新报价重新校验|Rechecked at the latest quote on confirmation
确认后按最新报价重新校验|Recheck latest quote on confirmation
确认后由交易商校验并更新|Broker validates and updates on confirmation
确认平仓|Confirm close
确认平仓全部子账户|Confirm flatten all subaccounts
确认平仓此子账户|Confirm flatten subaccount
确认撤单|Confirm cancellation
确认改价|Confirm price
确认模拟下单|Place simulated order
确认模拟订单|Confirm simulated order
确认清理|Confirm removal
确认清理缓存|Confirm cache removal
确认清除|Confirm removal
确认绑定|Confirm binding
磁铁模式会将放置在价格K线附近的绘图吸附到最近的OHLC值|Snap to the nearest OHLC price
禁止|Blocked
禁止交易品种（留空不限）|Blocked symbols (blank for none)
禁止过夜|No overnight positions
禁止过夜的平仓时间无效|Invalid overnight cutoff
禁止过夜自动平仓|Overnight cutoff exit
禁用|Disabled
秒|sec
秒后自动返回|seconds until return
秒更新1次|seconds per update
秒线由 1 秒数据合成|Second bars use 1-second data
移除|Remove
移除全部参考线即可关闭|Remove all levels to disable
移除参考线|Remove level
移除对象|Remove objects
移除层级|Remove level
移除止损|Remove stop loss
移除止盈|Remove take profit
程序所在文件夹无法写入|Application folder not writable
程序文件被占用|Files in use
稍后|Later
空|Short
空仓|Flat
空头仓位|Short position
空头持仓|Short position
空心K线图|Hollow candles
突破|Stop
突破单|Stop order
突破触发价|Stop trigger
窗口|Window
窗口位置超出范围|Window position out of range
窗口布局或绘图保存失败|Cannot save window layout or drawings
窗口设置|Window settings
窗口高度|Pane height
立即下单|Place order
立即更新|Update now
笔|trades
笔净盈亏待确认|pending P&L
笔刷|Brush
笔已平仓交易|closed trades
笔已知记录|known records
笔记|Note
笔（上限 20,000）|ticks (max 20,000)
符号|Symbols
第|No.
等待中|Waiting
等待主力合约确认|Awaiting contract confirmation
等待交易商提供历史 K 线|Waiting for broker history
交易商未返回历史 K 线|The broker returned no historical bars
历史行情请求超时|The history request timed out
历史行情服务暂不可用，请稍后重试|Historical data is temporarily unavailable. Please try again later.
交易商拒绝了历史行情请求，请检查行情权限|The broker rejected the history request. Check your market data permissions.
历史行情加载失败，请检查连接|Could not load history. Check your connection.
实时 K 线订阅失败，图表仅显示历史数据|Live bar subscription failed. Showing history only.
等待券商交易日数据|Waiting for broker trade date
等待券商当日盈亏数据|Waiting for broker daily P&L
等待券商数据|Awaiting broker data
等待券商逐项确认|Awaiting broker confirmations
等待合约加载|Waiting for contract
等待实时逐笔成交|Waiting for live prints
等待执行撤单和平仓|Awaiting cancellation and flattening
等待报价|Waiting for quote
等待数据|Waiting for data
等待服务器深度|Waiting for depth
等待服务器解析可执行合约|Waiting for tradable contract
等待浏览器保存密码|Waiting for browser password save
等待盘口数据|Waiting for depth
等待盘口订阅|Awaiting DOM subscription
等待行情|Waiting for data
等待订阅|Waiting for subscription
等待读取|Waiting
等待连续合约匹配实际月份|Matching contract month
等待重新订阅|Awaiting subscription
等待重连|Waiting to reconnect
策略或复盘备注|Strategy or review notes
筛选后最近 1,000 笔|Last 1,000 filtered trades
筛选后没有成交|No matching trades
筛选自选品种|Filter watchlist
简单移动平均|Simple moving average
算出的手数越大|increase calculated quantity
管理交易确认、键盘快捷键与成交音效|Manage confirmations, hotkeys and fill sounds
管理交易确认与成交音效|Manage confirmations and fill sounds
管理持仓盈亏通知|Manage open P&L notifications
箭头|Arrow
箭头标记|Arrow marker
粗体|Bold
粘贴|Paste
粘贴 Pine Script 源码|Paste Pine Script source
粘贴带 library() 的源码|Paste source with library()
系统不允许覆盖安装|In-place installation denied
系统凭据存储操作失败|Credential storage failed
紧凑窗口导航|Compact navigation
累计|Cumulative
累计 Delta|Cumulative delta
红|Red
约每|Every
约翰内斯堡|Johannesburg
纽约|New York
线|Line
线上按钮可平仓或撤单|Use the line buttons to close or cancel
线型|Line style
线宽|Line width
线宽须在 1–5 之间|Width must be 1–5
线形图|Line
线条|Lines
线条颜色|Line color
细浪|Minute
终点箭头|End arrow
绑定|Bind
绑定后|After binding
绑定失败|Binding failed
结束日期（含当天）|End date (inclusive)
结果待核对|Verify results
结算|Settlement
绘图|Drawings
绘图价格不符合合约最小变动单位|Price must align to ticks
绘图价格无效|Invalid drawing price
绘图保存失败|Cannot save drawing
绘图图片尚未保存|Image not saved
绘图工具|Drawing tools
绘图已发生变化|Drawings changed
绘图布局标识已用尽|No more drawing layout IDs
绘图布局标识无效|Invalid drawing layout ID
绘图或合约数据不完整|Incomplete drawing or instrument
绘图手数按合约步长向下取整|Quantity rounded down to the contract step
绘图计算手数超出合约允许范围|Size outside allowed range
绘图订单参数无效|Invalid drawing order
绘图风险金额或每跳价值无效|Invalid risk or tick value
继续|Continue
""")
    addLabels("""
继续下单|Continue trading
继续模拟行情|Resume simulated quotes
继续绘图|Stay in drawing mode
继续行情|Resume quotes
继续重置会覆盖所有模拟账户|Reset will overwrite all demo accounts
绿|Green
缓存已删除|Cache removed
缓存快照|Cached snapshot
缓存根数|Cached bars
缓存设置保存失败|Cache settings not saved
编译中|Compiling
编译并保存|Compile and save
编辑|Edit
编辑下单数量|Edit quantity
编辑文字|Edit text
编辑绘图|Edit drawing
编辑自选|Edit watchlist
缩小图表|Zoom out
缺失区间可复用券商补齐缓存|Fill gaps from cached broker data
缺失区间将通过券商补齐|Request missing intervals from broker
网关地区|Gateway region
网格|Grid
网页登录已完成|Web sign-in complete
网页登录成功|Web sign-in complete
置于底层|Send to back
置于顶层|Bring to front
置顶|Pin
美国线|Bars
美盘账户|US account
考核失败|Evaluation failed
考核规则（美元）|Evaluation rules (USD)
股票|Stocks
胜|Wins
胜率|Win rate
胜率 = 盈利笔数 / 已知盈亏笔数（含持平）|Win rate = wins / known trades including break-even
自动|Auto
自动切换|Automatic
自动平仓未完成|Auto flatten incomplete
自动平仓被中断|Auto flatten interrupted
自动手数|Auto size
自动手数不会超过这个数量|Auto size respects this cap
自动检查只读取 GitHub 公开发布信息|Automatic checks read public GitHub releases only
自动计算手数|Auto size
自动适应屏幕|Auto fit
自动选择周期|Auto interval
自定义|Custom
自定义 Pine 指标|Custom Pine indicator
自定义周期|Custom interval
自定义资金（美元）|Custom capital (USD)
自定义配色|Custom colors
自定义颜色|Custom color
自营公司名称|Prop firm
自选|Watchlist
自选、修改绑定合约、图表工具和工作区|Watchlist, contract binding, chart tools and workspace
自选中没有该品种|Symbol not on watchlist
自选保存失败|Cannot save watchlist
至|to
艾略特三角波（A·B·C·D·E）|Elliott triangle (A·B·C·D·E)
艾略特三重组合浪（W·X·Y·X·Z）|Elliott triple combo (W·X·Y·X·Z)
艾略特修正浪（A·B·C）|Elliott correction (A·B·C)
艾略特双重组合浪（W·X·Y）|Elliott double combo (W·X·Y)
艾略特脉冲波（1·2·3·4·5）|Elliott impulse (1·2·3·4·5)
芝加哥|Chicago
芝加哥时间|Chicago time
若已被触发|If already triggered
若当前报价已满足限价|If already marketable
范围图|Range
荧光笔|Highlighter
莫斯科|Moscow
菲尼克斯|Phoenix
蓝|Blue
蓝底为 POC|Blue marks POC
蓝线 CVD|Blue CVD
虚线|Dashed
行情|Watchlist
行情、图表和回放历史由所选账户提供|Selected account supplies quotes, charts and replay history
行情与自选|Quotes and watchlist
行情中断|Feed interrupted
行情可能缺失或延迟|Quotes may be missing or delayed
行情实时|Live feed
行情已连接|Feed connected
行情延迟|Delayed
行情未连接|Feed disconnected
行情来自另行选择的 Tradovate 或 Rithmic|Quotes come from Tradovate or Rithmic
行情栏宽度|Watchlist width
行情连接不可用|Feed disconnected
行数|Rows
表情|Emoji
表格|Table
要先填写止损价|Enter a stop price first
观点|Idea
规则已冻结|Rules frozen
视觉顺序|Visual order
角度线|Angle lines
解锁|Unlock
触及最大总亏损|Total loss limit hit
触及最大日亏损|Daily loss limit hit
触及每日软止损|Daily soft limit hit
触发后|On trigger
触发后本应用暂停开仓、加仓和放宽止损|Blocks entries, additions and wider stops
触发时重新校验资金与止损/止盈|Funds and protection are checked at trigger
触发盈亏|P&L at trigger
计算中|Calculating
计量单位|Unit
订单|Order
订单参数尚未准备好|Order parameters not ready
订单参数无效|Invalid order parameters
下单手数|Order size
订单已成交、已撤销或已更新|Order filled, canceled or updated
订单流|Order flow
订单流分析|Order flow analytics
订单流宽度|Order flow width
订单流已断开|Order flow disconnected
订单流面板比例超出范围|Order flow ratio out of range
订单状态已变化|Order status changed
订单状态或保护关联已变化|Order or protection link changed
订单类型|Order type
订单类型、数量和 SL/TP 不变|Order type, size and SL/TP stay unchanged
订单线可拖动预览|Drag order lines to preview
订单风控|Order risk
认识主界面|Workspace tour
认识设置|Settings tour
设置|Settings
设置参考 SL / TP|Set reference SL / TP
设置未变更|Settings unchanged
设置模拟账户、连续合约和历史日期|Set account, continuous contracts and dates
设置界面导览|Settings tour
评论|Comment
该周期暂不支持常规时段|RTH unavailable for this interval
该品种在当前回放时刻没有可成交的 K 线|No tradable bar at this time
该品种暂无常规时段模板|No RTH template for this symbol
该品种的回放使用 1 分钟历史|Replay uses 1-minute history
该品种的回放缓存已清理|Replay cache cleared
该子账户正在批量撤单和平仓|Canceling and flattening subaccount
该子账户的订单必须带止损|Stop required by subaccount
该子账户的订单必须带止盈|Target required by subaccount
该子账户禁止交易品种|Symbol blocked for this subaccount
该子账户设有利润金额|Profit target set
该子账户设有风险金额|Risk amount set
该绘图不是多头或空头仓位|Not a position drawing
语言 / Language|Language
请与 TL 核对|Verify with TL
请为修改后的源码使用新的版本号|Use a new version for modified source
请从发布页下载|Download from releases
请使用 UTF-8 或带 BOM 的 UTF-16 文本|Use UTF-8 or UTF-16 with BOM
请保留原价|Keep original price
请修改模拟账户时间|Change the simulated cutoff
请先切换时间周期|Switch to a time interval first
请先向左加载历史|Drag left for earlier history
请先在下单面板输入有效数量|Enter valid size in order panel
请先在图表周期菜单选择一个 Range 参数|Choose range size in the interval menu first
请先在设置中填写风险计算手数的单笔最大数量|Set maximum size per order first
请先在设置中连接 Tradovate 或 Rithmic|Connect Tradovate or Rithmic in Settings first
请先备份原文件|Back up the original file first
请先完成当前交易操作|Finish the current trade action first
请先平仓、撤单|Flatten and cancel first
请先撤销或减少其他减仓单|Cancel or reduce other exits first
请先撤销或减少已挂的减仓单|Cancel or reduce existing exits
请先播放到该品种有 K 线的时刻|Advance to a bar for this symbol
请先播放或前进一步|Play or step forward first
请先新建一个布局|Create another layout first
请先调整绘图|Adjust drawing first
请先输入有效的订单价格|Enter a valid price
请先选择交易账户|Select a trading account first
请关闭旧登录窗口后重试|Close old sign-in window and retry
请切换电子交易时间|Switch to ETH
请切换电子交易时间或日线|Switch to ETH or daily
请切换至已连接的 Rithmic 合约|Select a connected Rithmic contract
请到发布页下载新版本|Download from releases
请到发布页手动下载|Download manually
请刷新|Refresh
请取消后重新选择|Cancel and select again
请在|Try again in
请在官方网页中登录|Sign in on the official website
请在此窗口重新选择子账户|Select the subaccount again in this window
请在每个子窗口重新选择子账户|Select subaccounts again
请在行情页添加|Add in Watchlist
请导入该版本源码|Import this version's source
请手动绑定|Bind manually
请打开官方登录页|Open official sign-in page
请核对订单信息|Review order details
请核对账户|Check account
请检查 replay-data|Check replay-data
请检查券商持仓和挂单|Check broker positions and orders
请检查后重试|Review and retry
请检查存储后重试|Check storage and retry
请检查存储并手动核对持仓|Check storage and positions manually
请检查数量与报价|Check size and quote
请检查新合约并重新确认订单|Check the new contract and confirm the order again
请检查日期顺序和所选时区的夏令时切换|Check date order and daylight saving transitions
请检查时间和价格|Check time and price
请检查本机存储|Check local storage
请检查本机存储后重试|Check storage and retry
请检查网络和磁盘空间后重试|Check connection and disk space
请检查网络或账户权限后重试|Check connection and permissions
请检查行情连接|Check feed connection
请检查设备存储后重试|Check storage and retry
请检查设备安全存储后重试|Check secure storage and retry
请检查账户与合约后重试|Check account and contract
请检查输入|Check inputs
请检查连接与合约是否到期|Check connection and expiry
请检查连接与授权|Check your connection and permissions
请检查连接及 Level 2 行情权限|Check connection and Level 2 permissions
请检查连接后重试|Check connection and retry
请检查连接和权限|Check connection and permissions
请点击行情更新|Refresh in Watchlist
请确认网络后重试|Check connection and retry
请稍候或切换电子交易时间|Wait or switch to ETH
请稍后再试|Try again later
请稍后重新拖动重试|Drag again to retry
请稍后重试|Retry later
请等待有效行情|Wait for a valid quote
请等服务器确认后再修改另一条|Wait for broker confirmation first
请至少输入一项有效的盈亏额度|Enter at least one valid limit
请调整数量|Adjust size
请调整风险或止损距离|Adjust risk or stop distance
请调整风险金额或止损价|Adjust risk or stop price
请输入|Enter
请输入 Pine 库源码|Enter Pine library source
请输入 Pine 源码|Enter Pine source
请输入作者/库名/版本|Enter author/library/version
请输入大于 0 的有效根数|Enter a positive bar count
请输入大于 0 的根数|Enter positive bar count
请输入大于零且符合合约步长的数量|Enter a positive quantity aligned to the contract step
请输入挂单价格|Enter an order price
请输入授权码|Enter activation code
请输入新的授权码|Enter new code
请输入有效数量|Enter a valid quantity
请输入有效数量与价格|Check quantity and price
请输入有效止损价|Enter a valid stop
请输入有效止损价 SL|Enter a valid stop price
请输入有效止盈价|Enter a valid target
请输入有效的减仓数量|Enter a valid reduction quantity
请输入有效的初始资金|Enter starting capital
请输入有效的平仓时间|Enter a valid cutoff
请输入有效的最大总亏损|Enter a total loss limit
请输入有效的最大日亏损|Enter a daily loss limit
请输入有效的盈利目标|Enter a profit target
请输入有效的起止范围|Enter a valid range
请输入有效的金额|Enter a valid amount
请输入符合品种精度的有效价格|Enter a valid price at contract precision
请运行 buildTradovateLoginHost|Run buildTradovateLoginHost
请选择|Choose
请选择 .pine 或 .txt 文本文件|Choose .pine or .txt
请选择 Pine 文本文件|Select a Pine text file
请选择可用的图表周期|Select an available interval
请重新切换同步范围|Select sync scope again
请重新加载回放|Reload replay
请重新安装应用|Reinstall application
请重新安装应用或导入可用源码|Reinstall application or import source
请重新检查后操作|Review before proceeding
请重新检查订单|Review order again
请重新登录|Sign in again
请重新登录或清除已保存登录|Sign in again or clear saved login
请重新输入授权码|Enter activation code again
请重新选择|Select again
请重新选择仓位|Select position again
请重试|Retry
请重试保存后再退出|Retry saving before exit
请重试或重新登录|Retry or sign in again
读取中|Loading
读取合约超时|Contract lookup timed out
读取本地记录失败|Could not read local records
调整指标顺序|Reorder indicators
调整最小成交量|Adjust minimum volume
调整本机时间不会提前解除|Local clock changes do not unlock trading
负|Losses
账户|Account
账户与连接|Accounts & connections
账户为测试账户|Test accounts
账户交易时段|Trading sessions
账户净值|Account equity
账户别名保存失败|Could not save alias
账户别名无法读取|Cannot read aliases
账户和合约由交易商提供|Accounts and contracts come from the broker
账户和行情使用你选择的 Demo/Live 环境|Account and feed use your selected Demo/Live environment
账户已切换|Account changed
账户已断开、切换或为只读|Account disconnected, changed or read only
账户总览|Account overview
账户或行情尚未就绪|Account or feed unavailable
账户数据保存失败|Could not save account data
账户方案|Plan
账户是否为实盘由服务端决定|Server determines live status
账户有持仓或挂单|Open positions or orders
账户有持仓或挂单时不能更新|Close positions and cancel orders before updating
账户未连接|Account disconnected
账户未连接或未同步完成|Account disconnected or not synced
账户汇总仍显示金额|Account totals remain monetary
账户状态已同步|Account synced
账户规模|Account size
账户触及最大总亏损|Total loss limit reached
账户触及最大日亏损|Daily loss limit reached
账户资金|Starting capital
账户连接、交易偏好、图表和更新|Connections, trading preferences, charts and updates
贴纸|Stickers
费用和风控判断以 Hyperprop 为准|Hyperprop determines fees and risk
费用未知|Fees unknown
资金、回撤额度和盈利目标必须大于零|Funds, drawdown and target must be positive
资金会在触发时重新校验|Funds are checked again at trigger
赛福形态|Cypher pattern
起|onward
起可修改|editable from
起点箭头|Start arrow
超出的部分是不带止损的开仓|Excess quantity would open an unprotected position
超出范围|Out of range
超级大循环|Grand supercycle
超过子账户最大持仓|Exceeds subaccount position limit
超长输入未应用|Long input not applied
趋势工具|Trend tools
趋势线|Trend line
趋势角度|Trend angle
足迹|Footprint
距离收线|Time to close
跟随系统|System
跨周期数据|Cross-interval data
跨品种回放需要已选品种及可由回放原始周期合成的日内周期|Cross-symbol replay requires selected symbols and compatible intraday intervals
路径|Path
跳|ticks
跳空可能使实际结果与预估不同|Gaps may change results
跳过|Skip
跳过交易确认|Skip trade confirmation
软止损|Soft limit
较新|Later
较早|Earlier
输入|Inputs
输入代码搜索服务器|Enter a symbol to search the server
输入授权码|Enter activation code
输错次数过多|Too many attempts
达到今日一致性盈利上限|Daily consistency cap reached
达卡|Dhaka
返回|Back
返回回放起点|Return to start
返回图表|Back to chart
还原|Restore
还原图表面板|Restore chart pane
还原默认设置|Restore defaults
还可尝试|Attempts remaining
这个版本没有可核实的安装包|No verifiable package
这个登录未保存|This login is unsaved
这是当前回放的记录|This is the current session
这条线由程序计算|Calculated locally
这种运行方式不能在应用内更新|In-app updates unavailable
这里显示前 24 个|Showing first 24
这里记录交易指令、触发情况和拒绝原因|Orders, triggers and rejection reasons appear here
进行中|In progress
远程 Demo|Remote demo
连接|Connect
连接 / 重新登录 Rithmic|Connect / sign in to Rithmic
连接 / 重新登录 Tradovate|Connect / sign in to Tradovate
连接 Hyperprop|Connect Hyperprop
连接 Rithmic|Connect Rithmic
连接 Tradovate|Connect Tradovate
连接 Tradovate 后查看账户、行情和图表|Connect Tradovate to see accounts, quotes and charts
连接 Tradovate 或 Rithmic 后查看账户、行情和图表|Connect Tradovate or Rithmic to see accounts, quotes and charts
连接中|Connecting
连接后不会自动下单|Connecting does not place orders
连接失败|Connection failed
连接已断开|Disconnected
连接状态|Connection status
连接超时|Connection timed out
连续|Continuous
连续合约|Continuous contract
连续合约上一交易日日线不完整|Incomplete previous daily bar for continuous contract
连续合约月份未匹配或已到期|Contract month unresolved or expired
迪拜|Dubai
追踪回撤|Trailing drawdown
退出|Exit
退出全屏|Exit full screen
退出时保存布局|Save layout on exit
退出时放弃本次图表和窗口布局修改|Discard layout changes on exit
退出时自动保存图表和窗口布局|Save chart and window layouts on exit
逆时针|Counterclockwise
选中历史|Selected history
选中成交|Selected fill
选择|Select
选择一个或多个支持回放的连续合约|Select one or more supported symbols
选择交易商|Choose broker
选择历史日期和使用回放控件|Choose a historical date and use replay controls
选择参考线|Select level
选择周期|Select interval
选择品种|Select an instrument
选择回放日期|Select replay dates
选择回放记录|Select replay
回放记录|Replay history
全部删除|Delete all
删除全部回放记录？|Delete all replays?
将永久删除列表中的所有回放记录，包括临时记录。不会清除行情缓存或当前模拟持仓。|All listed replays, including temporary records, will be permanently deleted. Cached market data and current simulated positions will be kept.
临时|Temporary
已添加成交量。|Volume added.
透明度|Transparency
导入或导出图表设置|Import or export chart settings
导出当前图表|Export current chart
导出模板|Export template
导入模板|Import template
文件包含当前主题、外观、周期及指标的 Pine 源码和参数，请仅与可信的人分享。|Files include your current theme, appearance, interval, Pine code and inputs. Only share with people you trust.
应用导入的模板？|Apply imported template?
将替换当前图表的指标、周期和外观，并应用全局主题。只导入可信来源的 Pine 脚本。|This replaces the current chart’s indicators, interval and appearance, and applies the global theme. Only import scripts you trust.
无法读取模板，请检查文件格式和版本。|Cannot read this file. Check the template format and version.
导出失败，请检查文件权限和剩余空间。|Export failed. Check permissions and free space.
无法导出模板，请检查指标和 Pine 依赖。|Cannot export. Check your indicators and Pine dependencies.
应用失败，请检查周期支持、Pine 依赖和本机存储。|Cannot apply. Check the interval, Pine dependencies and local storage.
选择图片|Select image
选择图表周期|Select interval
选择子账户|Select subaccount
选择已登录的 Tradovate 或 Rithmic|Select a connected Tradovate or Rithmic login
选择日期|Choose date
选择行情数据源|Choose data source
选择行情来源失败|Feed selection failed
选择账户|Select account
选择账户」切换已连接的平台登录|Choose account switches between connected logins
选择连续合约|Choose continuous contracts
选择退出时是否保存窗口与图表布局|Choose whether to save window and chart layouts on exit
选择限价或突破订单|Choose a limit or stop order
选项|Options
逐笔|Time & sales
通知|Notifications
通知设置保存失败|Cannot save notifications
通知设置无法读取|Cannot read notification settings
通道|Channels
速度|Speed
速度和步长|Speed and step
部分 K 线没有成交量|Volume missing for some bars
部分成交|Partially filled
部分缓存无法删除|Some cached data could not be removed
都使用这些设置|will use these settings
重做|Redo
重启并更新到|Restart and update to
重启应用无需再次输入|No need to enter again on restart
重新加载|Reload
重新开始|Restart
重新开始与保存|Restart and save
重新开始会回到原先选择的开始日期|Return to the original start date
重新开始前将平仓并撤销剩余挂单|Positions and orders will be cleared before restart
重新开始回放|Restart replay
重新开始回放平仓|Closed on restart
重新登录|Sign in again
重新连接|Reconnect
重看主界面、设置和回放说明|Reopen the workspace, settings and replay tours
重置|Reset
重置会清除这台设备上所有子账户的交易锁定、手数与品种限制、金额止损止盈规则|Reset clears local lock, size, symbol and cash SL/TP rules for all subaccounts
重置全部模拟数据|Reset all demo data
重置图表|Reset chart
重置图表视图|Reset chart view
重置失败|Reset failed
重置布局|Reset layout
重置所有模拟账户|Reset all demo accounts
重置视图|Reset view
重置风控设置|Reset risk controls
重试|Retry
重试保存|Retry save
重试恢复登录|Retry login restore
量|Vol
金额|Money
金额:|Amount:
金额可超出初始设置|Amounts may exceed original settings
金额按毛盈亏估算|Amounts use gross P&L
金额止损止盈|Cash SL/TP
金额止损止盈保存失败|Cannot save cash brackets
金额止损止盈超出有效价格范围|Brackets out of price range
金额止损止盈需要有效手数和合约每跳价值|Cash brackets require valid size and tick value
金额超出计算范围|Amount out of range
钥匙串中没有此文件的密钥|Key missing from keychain
钥匙串中的密钥无效|Invalid keychain item
链接|Link
锁定|Lock
锁定价格与 K 线比例|Lock price to bar ratio
锁定图表|Lock chart
锁定所有|Lock all
锁定指标|Lock indicators
锁定未能保存|Could not save lock
锁定比例|Lock ratio
锁定绘图|Lock drawings
锁定绘图和指标|Lock drawings and indicators
锚定VWAP|Anchored VWAP
锚定成交量分布图|Anchored volume profile
键盘下单|Trading hotkeys
长按时显示数值工具提示|Hold for value tooltip
闭合|Closed
阈值|Threshold
阶梯 EOD|Stepped EOD
阶梯 TDD|Stepped TDD
阶梯线|Step line
阿皮亚|Apia
限价|Limit
限价单|Limit order
限价是最高买入价或最低卖出价|A limit sets the highest buy or lowest sell price
限制|Limit
限制只在本应用生效|Applies only in this app
随应用提供的库源码校验失败|Bundled library validation failed
随机开始|Random start
随机指标|Stochastic
随附 Pine 指标源码校验失败|Bundled indicator validation failed
随附指标|Bundled indicators
隐藏|Hide
隐藏持仓|Hide positions
隐藏交易记录|Hide trade history
隐藏警报|Hide alerts
部分隐藏|Partially hidden
隐藏密码|Hide password
隐藏所有|Hide all
图表可见性|Chart visibility
隐藏指标|Hide indicators
隐藏授权码|Hide code
隐藏绘图|Hide drawings
需到 Hyperprop 核对|Verify with Hyperprop
需要下单时请选择“读写”权限|Select read/write access to place orders
需要卸载后手动安装|Uninstall and reinstall manually
需要有效入场价或报价|Valid quote or entry required
静态|Static
非交易所结算日|Independent of settlement date
面板|Panels
面板尺寸超出范围|Panel dimensions out of range
面板背景|Panel background
面积图|Area
页面背景|Page background
顶部「平台」切换已连接的登录|Platform switches connected logins
顶部可切换图表样式、管理指标和图层|Change chart type, indicators and layers at the top
须为整数|must be an integer
须在|must be within
预估与合约信息|Estimates & contract
预测|Forecasting
预测和测量工具|Forecasting and measurement
预览|Preview
预览配色|Preview
预计保证金|Est. margin
预计保证金 USD|Est. margin USD
颜色|Color
颜色须为 #RRGGBB|Use #RRGGBB
风控口径|Risk
风控设置保存失败|Could not save risk controls
风控设置已冻结|Risk settings frozen
风险|Risk
风险回报比|Reward/risk
风险回报比:|Reward/risk:
风险按毛亏损估算|Risk uses gross loss
风险计算手数|Risk sizing
风险金额不足以下最小手数|Risk below minimum size
风险金额不足以覆盖该手数的最小止损距离|Risk too small for minimum stop distance
风险金额留空可关闭此设置|Leave risk blank to disable
风险金额（|Risk amount (
首列三图|Three in first column
首列两图|Two in first column
首次登录最多等待 60 秒|First login can take 60 seconds
首行两图|Two in first row
验证并进入|Verify and enter
验证通过后本机保持授权|This device stays activated
高|H
高-低|High-low
高于最新正式版|Newer than latest release
默认|Default
默认设置|Default settings
默认配色|Default colors
齿轮打开设置|Gear opens settings
（估算）|(est.)
（保留原价或修改）|(keep or edit)
（另有|(plus
（按持仓和全部挂单成交后的最大持仓计）|(including potential fills of working orders)
（留空不设置）|(blank to omit)
（留空移除）|(blank to remove)
（等待行情时间）|(waiting for quote time)
（结束时间不含）|(exclusive end)
（预估）|(est.)
""")
}
