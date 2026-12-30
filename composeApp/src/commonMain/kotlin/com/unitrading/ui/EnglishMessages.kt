package com.unitrading.ui

// Presentation strings only. Keep numeric values, symbols and identifiers outside translations.
internal fun addEnglishMessages(addLabels: (String) -> Unit) {
    addLabels("""
新建订单流|New order flow
本地模板|Local templates
本地订单流模板|Local order flow templates
保存或应用后，切回该品种时自动加载。周期和指标保持不变。|Saving or applying a template sets it as the default for this product. Timeframe and indicators stay unchanged.
记住上次设置|Remember last settings
自动加载|Load automatically
改为记住上次设置|Use last settings
旧版通用模板 · 载入后可另存到当前品种|Legacy templates · Load one to save it for this product
载入|Load
从开盘重新回补|Reload from open
自定义过滤手数|Custom minimum volume
常用手数|Volume presets
无法读写模板，请重新打开并检查本地存储。|Cannot access templates. Reopen this dialog and check local storage.
确认用当前设置覆盖模板？|Replace the template with your current settings?
确认删除本地模板？|Delete this local template?
保存气泡、足迹、过滤和副图设置。应用时保留当前品种和周期。|Save bubbles, footprints, filters and panes. Applying keeps your current symbol and timeframe.
模板名称|Template name
覆盖|Replace
订单流设置未能保存，请检查本地存储空间。|Could not save order flow settings. Check local storage.
左侧成交量分布|Volume profile on left
下方 Delta 副图|Delta pane below
全时段|All
缩小|Zoom out
上一段|Previous page
下一段|Next page
达标|Qualified
明细|Details
返回主图|Back
专注模式|Focus mode
退出专注|Exit focus
历史回补中|Loading history
历史重试中|Retrying history
历史无返回|No history returned
历史请求被拒|History request rejected
历史请求超时|History timed out
历史数据异常|Invalid history
历史回补失败|History failed
重试历史|Retry history
回补中 · 暂计|Loading · partial totals
已回补至|Loaded back to
正在计算订单流…|Calculating order flow…
首柱|First bar
对角失衡|Diagonal
最新|Latest
仅价格图|Price chart only
订单流仅提供当前合约的本交易日数据|Order flow only has the current contract and trading day
同档失衡|Same price
Delta 热力|Delta heat
价档着色|Cell color
失衡比例|Imbalance ratio
强侧最低量|Min. dominant volume
连续档数|Stack length
允许对侧为零|Allow zero opposite volume
300% 表示强侧至少是对侧的 3 倍。竖线标记连续失衡，缺档会中断比较。|300% means at least three times the opposite volume. Vertical lines mark stacked levels. Gaps break a stack.
高低点信号|High and low signals
A 吸收候选 · E 衰竭候选 · U 未完成拍卖。仅在 1 tick 且数据完整时显示，未收盘前可能变化。|A possible absorption · E possible exhaustion · U unfinished auction. Only shown at 1 tick without flagged gaps. Signals can change before the bar closes.
单柱分价量条|Bar volume by price
单柱 Delta %|Bar Delta %
单柱|Bar
单柱 POC 边框|Bar POC outline
显示设置|Display settings
足迹显示设置|Footprint settings
气泡显示设置|Bubble settings
CVD 图形|CVD style
底部 CVD|CVD pane
折线|Line
拖动调整Delta 副图高度，双击恢复默认|Drag to resize Delta, double-click to reset
聚合筛选|Filters
分区规则|Zones
图表模式|Chart type
成交方式|Trade mode
聚合方式|Grouping
时间窗口|Timing
标记价格|Marker price
成交方向|Trade side
气泡透明度|Bubble transparency
分布宽度|Profile width
分布透明度|Profile transparency
隐藏重叠气泡|Hide overlapping bubbles
拖动副图上边缘调整高度，双击恢复默认。|Drag the top edge to resize Delta. Double-click to reset.
热力强度|Heat level
气泡大小|Bubble size
气泡内显示张数|Volume inside bubbles
右侧成交量分布|Right volume profile
底部 CVD 曲线|CVD below footprint
K 线轮廓|Candle outline
跨价扫单按时间、方向和相邻价位推断。位置按所选价格及该价最后成交的 K 线判断，收盘前可能变化。|Sweeps are inferred from timing, side and adjacent prices. Location uses the selected price and the candle of its last fill and may change until the candle closes.
上针尖|Upper wick
下针尖|Lower wick
实体 Body|Body
最低张数|Min. lots
气泡门槛|Min. lots
数字门槛|Label min.
显示张数|Show lots
气泡数字总开关|Show bubble labels
整体气泡大小|Overall size
气泡门槛留空时跟随聚合筛选。显示张数只控制气泡内数字，留空时从 5 张起显示。|Blank bubble minimum uses the aggregation filter. Show lots only controls marker text. Blank label minimum starts at 5 lots.
成交位置|Location
清空数值后跟随工具栏门槛。|Clear a value to use the toolbar minimum.
重叠|Overlaps
圆形|Circle
上三角|Triangle up
下三角|Triangle down
方形|Square
菱形|Diamond
跨价扫单|Sweep
同价聚合|Same price
首笔价|First price
逐价|By price
缩放价格轴查看每档|Zoom price axis for individual levels
首末中价|Midpoint
相邻间隔|Trade gap
自动估算|Estimate automatically
根据当日同向成交估算 1–50 ms，样本不足时使用 5 ms。|Use this session’s same-side trades to estimate 1–50 ms. Defaults to 5 ms with limited data.
同向成交间隔小于所设毫秒数、单次最多顺向跨 8 跳时合并。点击毫秒数可自动估算或手动设置。|Group same-side fills below the selected time gap with moves of up to 8 ticks per step. Tap the milliseconds to estimate or set the gap.
同向扫单按相邻成交间隔小于 5 毫秒、单次最多跨 8 跳聚合。按末笔确定 K 线及分区，放大可看逐价成交。|Same-side sweeps allow gaps under 5 ms and moves up to 8 ticks per print. The last print sets the candle and zone. Zoom in for volume at each price.
末笔价|Last price
加权均价|VWAP
跟随主题|Use theme
窄面板自动收起右侧分布，完整数据可在分布页查看。|On narrow panels, use the Profile tab for the full distribution.
本档买 ÷ 下档卖|Ask ÷ lower bid
本档卖 ÷ 上档买|Bid ÷ higher ask
本档买 ÷ 本档卖|Ask ÷ bid
本档卖 ÷ 本档买|Bid ÷ ask
缺档|Missing level
失衡|Imbalance
连续失衡|Stacked
高点|High
低点|Low
吸收候选|Possible absorption
衰竭候选|Possible exhaustion
未完成拍卖|Unfinished auction
极端价双向成交|Both sides traded at the extreme
单侧放量后价格回撤|Price retreated after high one-sided volume
单侧缩量后价格回撤|Price retreated after low one-sided volume
滑动窗口|Sliding
固定窗口|Fixed
聚合|Group
单笔|Single
气泡|Bubbles
每档|Per row
档|levels
大单明细|Large trades
单柱 POC|Bar POC
""")
    addLabels("""
平仓被中断|Flattening interrupted
指令未受理|Command not accepted
同一登录收到|This login received
若适用合作方用户限流规则|If partner user-level limits apply
请停止请求一小时|stop requests for one hour
当前额度|Quota used
首个额度预计在|First slot in
秒后恢复|sec
预计首个试算额度已释放|The first dry-run slot should now be available
请手动刷新确认|refresh manually to check
平仓此子账户会处理该账户的全部持仓和挂单|Flatten this subaccount covers all its positions and working orders
请确认范围|check the scope
最终以券商确认为准|Broker confirmation is required
券商返回|Broker returned
请暂停请求并通过券商官方渠道核对|pause requests and verify directly with your broker
请核对账户状态|check the account status
数量试算受到券商时间惩罚|The broker imposed a dry-run time penalty
账户断开|Account disconnected
结果待核对|Verify the outcome
账户授权已变化|Account authorization changed
操作停止|Operation stopped
券商接口时间惩罚|Broker endpoint time penalty
指令未处理|Command not processed
账户或持仓已变化|Account or position changed
未发送指令|No command sent
券商 HTTP 错误|Broker HTTP error
请核对指令状态|verify the command status
交易结果未知|Trade outcome unknown
未自动重试|no automatic retry
券商拒绝指令|Broker rejected the command
撤单未确认|Cancellation unconfirmed
已受理|Accepted
等待持仓确认|waiting for position confirmation
结果未知|Outcome unknown
请通过券商官方渠道核对|verify directly with your broker
部分完成|Partially completed
已确认撤单|Cancellation confirmed
仍有挂单|Working orders remain
未发出撤单|No cancellation sent
警告|Warning
平仓尚未确认|Flattening has not been confirmed
部分止损或止盈订单可能已被撤销|Some stop-loss or take-profit orders may have been cancelled
请立即核对券商端持仓、挂单及保护单状态|Immediately check positions, working orders and protection with your broker
范围包括所有已接入券商中列出的可交易子账户|Includes the listed tradable subaccounts across all connected brokers
仅处理下列子账户的全部持仓和挂单|Only the positions and working orders in the following subaccount will be handled
子账户总数|Total subaccounts
未确认或失败|Unconfirmed or failed
请立即核对|Verify immediately
""")
    addLabels("""
无法保存语言设置，请重试。|Could not save the language setting. Please try again.
验证通过后本机保持授权，重启应用无需再次输入。|This device stays activated after you restart the app.
""")
    addLabels("""
绘图参数|Drawing parameters
仓位与风险|Position and risk
比例层级|Levels
层级设置|Levels
字号|Font size
字体大小|Font size
跟随脚本|Script colors
恢复脚本颜色|Use script colors
柱宽|Bar width
界面与布局|Interface & layout
图表显示|Chart display
社区指标|Community indicators
布局绑定未保存|Layout link not saved
K 线颜色|Candle colors
实体、边框与影线|Bodies, borders and wicks
数据与缓存|Data & cache
设置当日亏损上限、盈利目标和触发操作|Set daily loss limits, profit targets and the action to take
按金额附加止损止盈，或按风险计算手数|Attach cash stops and targets or size orders by risk
限制最大持仓，或禁止交易指定品种|Cap total position size or block individual symbols
当日盈亏阈值|Daily P&L thresholds
下单方式|Order method
持仓限制|Position limit
禁止交易品种|Blocked symbols
留空不限|Leave blank for no limit
回放已暂停|Replay paused
目标价已存在|This price is already set
价格须符合最小变动单位|Enter a valid tick price
已触发价格警报|Price alert triggered
待触发|Armed
""")
    // Local market alerts
    addLabels("""
警报|Alerts
监控时段|Schedule
非监控时段|Outside schedule
不限时段|Any time
监控时区|Time zone
监控日|Days
周一至周五|Mon–Fri
每天|Every day
周一|Mon
周二|Tue
周三|Wed
周四|Thu
周五|Fri
周六|Sat
周日|Sun
次日|next day
结束时间|End time
结束时间（次日）|End time (next day)
地区时区自动适配夏令时。|Regional time zones follow local daylight saving rules.
固定 UTC 偏移不随夏令时变化。|Fixed UTC offsets do not adjust for daylight saving time.
跨午夜时按开始日选择星期。|Overnight windows use the starting weekday.
到结束时间即停止监控。|Monitoring stops at the end time.
本次结束（设备时间）|Ends in device time
下次开始（设备时间）|Next start in device time
到期前无监控时段|No window before expiry
请至少选择一个监控日|Select at least one weekday.
请输入有效时间，如 09:30|Enter a valid time such as 09:30.
开始和结束时间不能相同，全天请用 00:00 至 24:00|Use different start and end times. For a full day use 00:00 to 24:00.
有效期内没有监控时段，请延长有效期或修改时段|No window before expiry. Extend the expiry or change the schedule.
已停用不再支持的旧警报和模板，原配置已保留。|Unsupported legacy alerts and templates are inactive. Their original settings are preserved.
运行详情|Monitor details
最后行情|Last quote
最后计算|Last calculation
已过滤重复或乱序行情|Duplicates or old updates filtered
行情静默|No recent quotes
行情已断开|Feed disconnected
尚未收到有效行情|No usable quotes yet
监控已恢复|Monitoring resumed
警报监控|Alert monitoring
警报通知异常|Alert delivery problem
请检查行情源连接。收到新报价后重新建立基准，不补发断线期间的警报。|Check the market data connection. New quotes reset the baseline. Missed alerts are not replayed.
临时失败最多重试两次。测试消息和送达结果不明的消息不会重试。|Temporary failures get up to two retries. Test messages and uncertain deliveries are never retried.
等待重试|Retry pending
尝试次数|Attempts
发送结果未知|Delivery unconfirmed
已超过发送时限|Delivery expired
渠道设置已更改|Channel settings changed
超过两分钟没有新报价，可能休市或行情中断。|No new quotes for two minutes. The market may be closed or the feed interrupted.
请检查行情连接、合约映射和数据权限。|Check the connection, contract mapping and market data access.
请检查脚本、参数和当前周期是否受支持。|Check whether the script, inputs and interval are supported.
等待历史数据、成交量或下一次收盘确认。|Waiting for history, volume or a confirmed close.
价格超出目标品种支持的范围。|Price out of range for this symbol.
价格会按目标品种的最小跳动单位取整，请核对。|Review prices rounded to the new symbol's tick size.
警报模板|Alert templates
套用后先检查品种、价格和通知渠道，保存后才启动监控。|Check the symbol, prices and notification channels before saving to start monitoring.
在警报列表选择「存为模板」，即可在其他品种使用。|Choose Save template on a rule to reuse it on another symbol.
套用到当前品种|Use on this symbol
模板已保存|Template saved
存为模板|Save template
脚本消息|Script message
任意 alert() 函数调用|Any alert() function call
默认按脚本频率发送。可用自定义消息中的脚本消息变量引用实时内容。|Uses the frequency in the script by default. Add the script message variable for dynamic text.
价格与指标线|Price vs indicator
两条均线|Two moving averages
指标与数值|Indicator vs value
两条指标线|Two indicator lines
成交量与均量倍数|Volume vs average multiple
Pine 条件|Pine condition
等待指标数据|Waiting for bars
指标暂不可用|Indicator unavailable
请检查指标参数和比较条件|Check the indicator inputs and comparison.
VWAP 需要使用日内周期|VWAP requires an intraday interval.
创建指标警报|Create indicator alert
指标周期|Indicator period
比较方式|Compare
指标线|Indicator line
对比线|Compare with
均量周期|Volume period
对比周期|Other period
阈值|Threshold
前 N 根已收盘均量的倍数|Multiple of the last N closed bars' average volume
保存当前参数，使用该行情源的完整时段。切换品种或关闭图表后继续本机监控。|Uses saved inputs and all sessions. Local monitoring continues after switching symbols or closing the chart.
指标值|Indicator value
无法移动，请检查警报状态或区间上下限。|Check the alert status or range limits and try again.
复制警报|Duplicate alert
触发规则|Trigger rules
输入警报名称|Enter an alert name
增加一个最小跳动|Increase by one tick
减少一个最小跳动|Decrease by one tick
外部通知|External notifications
留空使用默认警报消息|Leave blank for the default message
插入变量|Insert variable
触发价格|Trigger price
设置目标价格和通知方式，也可从绘图菜单创建警报。保存后，点图表上的铃铛价签可编辑警报。|Choose a price and how to be notified, or create an alert from a drawing. Tap the bell label on the chart to edit a saved alert.
创建和管理警报|Create and manage alerts
给 MNQ 设置 26600 的价格警报后，可拖动图表上的铃铛价签改价。点指标旁的铃铛可创建指标警报。在「监控时段」选择星期、时间和时区。点实心铃铛查看触发详情。关闭图表后仍在本机监控，请保持应用运行并连接行情。|Set an MNQ price alert at 26600 and drag its bell label to change the price. The bell beside an indicator creates an indicator alert. Choose days, times and a time zone under Schedule. Select a filled bell to review a trigger. Alerts keep running after the chart closes while the app stays open and connected.
警报触发后，可在这里查看时间、消息和发送结果。|Trigger times, messages and delivery results will appear here.
所有警报共用此设备的渠道配置|Settings apply to all alerts on this device
已填写|Configured
测试只发送示例数据|Tests send sample data only
本机加密存储|Stored securely on this device
清除配置|Clear settings
登录名（可选）|Username (optional)
默认使用发件邮箱|Defaults to the sender address
邮件通知|Email notifications
显示主窗口|Show main window
最小化到托盘|Minimize to tray
创建价格警报|Create price alert
创建绘图警报|Create drawing alert
创建警报|Create alert
编辑警报|Edit alert
新建警报|New alert
警报名称|Alert name
警报列表|Alerts
触发历史|History
通知渠道|Channels
清空历史|Clear history
暂无触发记录|No alerts have fired yet
暂无警报|No alerts yet
本机运行，退出应用、休眠或行情断开后停止监控。|Local monitoring stops when you quit, your device sleeps or the feed disconnects.
点「新建警报」监控当前品种。也可在图表上右键或长按价格、水平线、趋势线、射线或矩形创建警报。|Choose New alert for this symbol, or right-click or hold a price, horizontal line, trend line, ray or rectangle on the chart.
保存并启用|Save and enable
监控中|Monitoring
等待行情|Waiting for quotes
绘图不存在或不可用|Drawing missing or unavailable
等待进入绘图时间范围|Outside the drawing's time range
已过期|Expired
已触发|Triggered
已暂停|Paused
重新启用|Rearm
最近触发|Last triggered
到期时间|Expires
价格来源|Price source
最新成交价，无成交价时用买价|Last trade or bid
最新成交价|Last trade
买价 Bid|Bid
卖价 Ask|Ask
触发条件|Condition
目标价格|Target price
区间下限|Lower bound
区间上限|Upper bound
穿越|Crossing
上穿|Crossing up
下穿|Crossing down
大于|Greater than
小于|Less than
进入区间|Entering range
离开区间|Leaving range
触发频率|Frequency
仅一次|Only once
每次触发|Every match
每根 K 线一次|Once per bar
每根 K 线收盘时|At bar close
自定义间隔|Custom interval
收到下一周期报价后，用上一周期最后一笔已接收报价确认。|The first quote in the next interval confirms the last observed quote of the previous one.
冷却时间（秒）|Cooldown in seconds
有效期|Duration
永久有效|Until cancelled
向右延展监控|Extend monitoring to the right
警报跟随原绘图，删除绘图后将停止触发。|Tracks the original drawing. Deleting it stops the alert.
通知方式|Deliver via
配置渠道|Set up channels
软件内弹窗|In-app notice
系统通知|System notification
提示音|Sound
清脆|Chime
铃声|Bell
强调|Pulse
试听|Preview sound
自定义消息（可选）|Custom message (optional)
触发后将向所选渠道发送警报内容，请勿在消息中填写密码或交易凭据。|Selected channels receive your message. Keep passwords and trading credentials out of it.
最多可保存 30 条警报，请先删除一条再添加|You can save up to 30 alerts. Delete an alert before adding another.
警报保存失败，请检查本机存储|Couldn't save alerts. Check local storage.
无法读取警报，已保留原文件|Couldn't read alerts. The original file is intact.
请输入有效的警报名称|Enter a valid alert name
品种信息无效|Invalid instrument details
请检查最小跳动单位和区间上下限|Check tick size and range bounds
绘图条件不匹配|Condition doesn't match the drawing
请至少选择一种通知方式|Select at least one channel
请检查冷却时间|Check the cooldown
消息最多 1000 个字符|Message limited to 1,000 characters
请检查价格和小数位数|Check the price and decimals
请重新选择有效期|Choose a new expiry
请先配置所选通知渠道|Set up the selected channels first
无法读取通知渠道|Couldn't read notification channels
加密保存失败，原配置保持不变|Couldn't save securely. Previous settings have been retained.
请检查渠道配置|Check the channel settings
无法播放提示音|Couldn't play the selected sound
待发送|Queued
已发送|Sent
发送中断|Interrupted
发送失败|Failed
发送队列已满|Queue full
正在发送测试消息|Sending test message
通知渠道由本机所有警报共用。密钥使用系统凭据存储加密，发送测试只使用示例数据。|Channel settings apply to all alerts on this device. Secrets use system credential protection. Tests use sample data.
此环境不支持保存通知凭据|Secure credential storage isn't available here
渠道|Channel
SMTP 服务器|SMTP server
端口|Port
使用 STARTTLS（通常为 587）|Use STARTTLS (usually 587)
默认使用隐式 TLS（465）。支持 SMTP LOGIN 或 PLAIN，请使用邮箱授权码。|Implicit TLS (465) by default. Use an app password with SMTP LOGIN or PLAIN.
发件邮箱|From address
登录名（留空使用发件邮箱）|Username (defaults to sender)
邮箱授权码|App password
收件邮箱|To address
请先在 Telegram 向机器人发送 /start，或把机器人加入目标群组。|Start the bot with /start in Telegram or invite it to your group.
ntfy HTTPS 主题地址|ntfy HTTPS topic URL
访问令牌（可选）|Access token (optional)
请在手机端订阅相同主题。公共主题无法保证消息私密，建议使用受保护的主题。|Subscribe to this topic on your phone. Use a protected topic for privacy.
Bearer Token（可选）|Bearer token (optional)
仅向指定的 HTTPS 地址发送 JSON。测试请求包含 test=true，也可能触发对方的自动化操作。|Sends JSON over HTTPS. A test includes test=true and may trigger the recipient's automations.
请允许 UniTrading 发送系统通知，并检查设备的勿扰模式。|Allow notifications for UniTrading and check Do Not Disturb settings.
发送测试消息|Send test
清除所有渠道配置|Clear all channel settings
清除所有渠道配置？|Clear all channel settings?
已创建的外部通知将无法发送，直至重新配置。|External delivery will stop until the channels are configured again.
""")
    // Guides
    addLabels("""
点右上方账户栏。「选择账户」切换已连接的平台登录，「子账户」选择该登录下的交易子账户。|Tap the account bar at the top right. Use Select account to switch logins and Subaccount to choose a trading account.
用上方账户栏切换已连接的平台登录和交易子账户。|Use the account bar at the top to switch logins and trading subaccounts.
顶部「平台」切换已连接的登录，「子账户」选择该登录下的交易子账户。两处显示当前选择。|Use Platform to switch logins and Subaccount to choose a trading account. Both selectors show your current selection.
打开导航栏的「行情」。点 + 搜索并添加品种，点铅笔编辑自选。刷新按钮会重新核对自选中连续合约的报价月份。|Open Watchlist in the navigation bar. Tap + to add symbols or the pencil to edit the list. Refresh checks which contract month supplies quotes for each continuous symbol.
从右侧打开「行情」。点 + 搜索并添加品种，点铅笔编辑自选。刷新按钮会重新核对自选中连续合约的报价月份。|Open Watchlist on the right. Use + to add symbols or the pencil to edit the list. Refresh checks which contract month supplies quotes for each continuous symbol.
点 1m、5m 等切换时间周期，周期菜单可管理收藏。Range 按价格范围成柱，10r 表示 10 个最小价格跳动。可选预设值，也可自定义。|Select 1m, 5m or another interval. Manage favorites in the interval menu. Range bars use price movement. Choose a preset such as 10r (10 ticks), or enter your own size.
点 1m、5m 等切换时间周期，周期菜单可管理收藏。支持 Range 的行情源可按价格范围成柱，10r 表示 10 个最小价格跳动。|Select 1m, 5m or another interval. Manage favorites in the interval menu. On supported feeds, Range bars use price movement. A 10r bar spans 10 ticks.
顶部可切换图表样式、管理指标和图层。「布局」设置同一标签页显示几张图，也可设置实时分屏同步。回放与图表全屏也在这一栏。|Use the top bar to change chart style, manage indicators and layers, start replay or enter full screen. Open Layout to split a tab into charts and choose what to sync.
在图表左侧打开绘图工具。展开分类可选择工具，点工具旁的星标可加入收藏。|Open the drawing toolbar on the left. Expand a category to choose a tool. Select its star to add it to favorites.
点绘图工具旁的星标后，可在图上的收藏栏快速使用。拖动收藏栏的手柄可换位置。|Star a drawing tool to keep it on the favorites bar. Drag the handle to move the bar.
点顶部 + 新建标签，点标签切换整套图表，左右拖动可排序。每个标签可保留自己的品种、周期和分屏。|Select + at the top to add a tab. Click a tab to switch charts or drag it to reorder. Each tab keeps its symbols, intervals and layout.
点弹出图标或拖离标签栏，把布局移到独立窗口。只剩一个标签时，主窗口会保留相同的图表副本。点独立窗口的「收回标签」可返回主窗口。|Detach a tab with its icon or drag it off the bar. If it is the last tab, a copy stays in the main window. Use Dock tab in the new window to return it to the main window.
用导航栏切换账户、行情、图表和设置。|Use the navigation bar to switch between accounts, the watchlist, charts and settings.
最右侧图标用来展开或收起行情、下单、持仓、分析等面板。底部箭头展开或收起交易区，齿轮打开设置。|Use the icons on the right to show or hide panels. The bottom arrow toggles the trading area. The gear opens Settings.
展开列表，选择一个或多个支持回放的连续合约。多选时，最早日期以所选品种都可用的历史为准。|Expand the list and select one or more continuous contracts. Replay can start on the first date with history for all selected symbols.
填写起止日期，或点「随机开始」生成日期。准备好后点「开始回放」。|Enter the start and end dates or select Random start to pick a range. Select Start replay when ready.
时钟显示回放推进到的历史时间。分屏图表共用这个时间。|The clock shows the current replay time. All charts in the layout share this clock.
前进一步（空格）|Step forward (Space)
点播放或暂停控制自动推进。点击右侧箭头或按空格键，按当前步长推进一次。|Select Play or Pause to control playback. Click the right arrow or press Space to advance one step.
倍速控制自动推进的快慢，步长控制每次推进多少历史时间。回放控制栏也可收起或浮动。|Speed controls playback. Step size sets how far to advance with each click. You can collapse or float the replay toolbar.
在「布局」选择分屏，设置是否同步商品代码、周期、十字线、时间和日期范围。各图始终共用回放时钟。向左查看更早的历史。|Open Layout to split charts and sync the symbol, interval, crosshair, time or date range. All panes share the replay clock. Pan left to load earlier history.
点「重新开始」可选择是否保存本次记录，再回到原选定的开始日期。|Select Restart to return to your original start date. You can choose whether to save this session first.
快速查看图表、自选、绘图和工作区常用入口。|Get to know the charts, watchlist, drawing tools and workspace.
添加或重新连接 Tradovate、Rithmic，查看当前登录与子账户状态。|Connect or reconnect Tradovate and Rithmic. Check the status of your login and subaccounts.
查看和管理本机保存的账户登录。|View and manage logins saved on this device.
管理交易确认与成交音效。|Manage order confirmations and fill sounds.
管理交易确认、键盘快捷键与成交音效。|Manage order confirmations, keyboard shortcuts and fill sounds.
查看并管理所选子账户的风控规则。|Review and manage risk limits for the selected subaccount.
更改主题、图表时区、水印和交易日分割线。可分别管理 Tradovate 和 Rithmic 图表 K 线缓存。|Change the theme, chart time zone, watermark and session dividers. Manage the Tradovate and Rithmic chart caches separately.
更改主题、图表时区、水印和交易日分割线。可分别管理 Tradovate 和 Rithmic 图表 K 线缓存。回放 K 线缓存有独立的保留和清理设置。|Change the theme, time zone, watermark and session dividers. Manage Tradovate and Rithmic chart caches and the separate replay cache.
选择退出时是否保存窗口与图表布局。|Choose whether to save the window and chart layout on exit.
管理持仓盈亏通知。|Manage notifications for open position P&L.
暂停或继续模拟行情，或按需重置本地模拟账户。|Pause or resume simulated quotes, or reset the local demo account.
查看当前版本、检查更新和管理启动时自动检查。|Check the current version, look for updates and manage automatic checks at startup.
查看活动记录，也可在这里重看主界面、设置和回放导览。|View activity or repeat the workspace, settings and replay tours.
""")
    // Common
    addLabels("""
未找到可用的连续合约，请检查行情连接后重试|Continuous contract unavailable. Check the feed and try again.
未找到可用的连续合约|Continuous contract unavailable
请检查行情连接后重试|Check the feed and try again
按持仓和全部挂单成交后的最大持仓计|including all working orders if filled
等待行情时间|waiting for quote time
源码最多|source limit
源码须为|source must contain
源码和参数合计超过|source and inputs exceed
没有水平参考值|has no reference level at
保证金|Margin
订阅|Subscription
请求|Request
最近更新|Last update
脚本错误|script errors
另有|plus
艾略特波浪|Elliott wave
后这个图形也改用|to apply these defaults to this drawing too
券商已同步记录|Synced broker records
本机缓存|Local cache
自|since
以下盈亏|P&L
胜率和曲线仅包含|win rate and charts include only
单笔风险金额|Risk per trade
风险金额|Risk amount
利润金额|Profit amount
最大持仓|Max position
规则在券商进入|Rules stay locked until the broker reaches
秒更新|s per update
上限|limit
价值区域|Value area
原|Original
撤销到重新下单之间约|The position may be unprotected for about
秒没有这条|seconds while replacing
缺失或无法读取|missing or unreadable
在所选时段内没有已收线的|has no closed bars in the selected range for
分钟数据|minute data
正在连接|Connecting to
每个品种|Per symbol
周期和时段后台先缓存约|interval and session, preload about
将清理|Clear
每品种|Per symbol
周期最多|interval limit
原价格|Original price
新数量|New quantity
估算|estimated
单独修改|Edit separately
留空不设置|blank to omit
留空移除|blank to remove
保留原价或修改|keep or edit
校验后|after verification
也可点击|or select
立即返回|Return now
钥匙串|Keychain
无法删除|Unable to delete
项|item
无法创建回放缓存目录|Cannot create replay cache folder
无法写入回放缓存|Cannot write to replay cache
无法删除回放缓存|Cannot delete replay cache
结束时间不含|end excluded
每|Every
个人密钥|Personal key
估计|Estimated
请输入有效价格|Enter a valid price
可重试|Try again
请输入时间|Enter a time
""")
    // Services
    addLabels("""
历史数据起始日期必须早于结束日期|History must start before the end date
当前数据源仅提供已缓存的历史|Only cached history is available on this feed
所选日期可能不完整|The selected dates may be incomplete
当前交易商不支持修改挂单止损|This broker cannot edit pending order stops
当前交易商不支持单独修改这张订单|This broker cannot modify this order separately
价格已越过当前报价|Price has crossed the current quote
改后会立即触发或成交|The change would trigger or fill immediately
交易商|Broker
重复|Duplicate
周期必须在|Interval must be between
秒到|seconds and
天之间|days
期货合约|Futures contract
真实账户|Live account
价格分组与最小跳动必须为正数|Price grouping and tick size must be positive
按当前报价|At the current quote
这张限价单可能立即成交|This limit order could fill immediately
单|order
止损价须|Stop price must
止盈须大于零并符合最小变动单位|Take profit must be positive and aligned to the tick size
须|must
行情已断开|Feed disconnected
券商未接受|Broker rejected
行情请求|market data request
请检查行情权限或重试|Check market data permissions or try again
未能读取券商|Could not read broker
券商返回的|Broker response
数据格式暂不支持|Unsupported data format
更新缺少唯一标识|Update missing a unique ID
无法区分同时间的|Cannot distinguish simultaneous
收到无法匹配的|Unmatched
未知账户|Unknown account
无效订单|Invalid order
挂单已成交|Working order filled
已撤销或不属于当前账户|canceled or owned by another account
未知品种|Unknown symbol
单次模拟推进须在|Simulation step must be within
报价时间不可倒退|Quote time cannot move backwards
已用于另一指令|already used for another command
拒绝|Rejected
须为|must be
个非空字符|nonblank characters
仓位已关闭或不属于当前账户|Position closed or belongs to another account
挂单不存在或不属于当前账户|Order missing or belongs to another account
已撤单|Order canceled
挂单版本已过期|Order has changed
请刷新后重试|Refresh and try again
挂单入场价已更新并成交|Entry price updated and order filled
挂单入场价已更新|Entry price updated
挂单止损|Pending order stop
止盈已更新|take profit updated
仓位版本已过期|Position has changed
修改止损|Edit stop loss
无效交易请求|Invalid trade request
市价单已成交|Market order filled
限价单已成交|Limit order filled
不预占保证金|no margin reserved
挂单已提交|Order submitted
触发时重新校验保证金|margin checked again at trigger
市价单不可指定入场价|Market orders cannot specify entry price
挂单必须指定入场价|A pending order requires an entry price
挂单方向或最小距离无效|Invalid order side or minimum distance
挂单数量达到演示上限|Demo order limit reached
仓位数量达到演示上限|Demo position limit reached
可用保证金不足|Insufficient free margin
已计入点差与开仓手续费|includes spread and entry fees
止损方向或最小距离无效|Invalid stop side or minimum distance
止盈方向或最小距离无效|Invalid target side or minimum distance
止盈顺序无效|Invalid target order
触发为|triggered as
触发被拒绝|Trigger rejected
强平|Liquidation
暂无报价|No quote
报价已过期|Stale quote
演示数据|Demo data
通过模拟撮合生成的示例交易|Sample trades generated by simulated fills
数量不符合最小值|Quantity must match the minimum
最大值或步长|maximum and step
价格必须为正数且符合最小变动单位|Price must be positive and aligned to tick size
价格超过演示范围|Price exceeds demo limits
或报价时间无效|or quote time is invalid
不兼容的快照版本|Incompatible snapshot version
交易商身份或合约配置不匹配|Broker or contract configuration mismatch
行情历史时间无序|History is out of order
最新报价与历史不一致|Latest quote differs from history
账户身份不匹配|Account mismatch
实体|Entity
不属于当前交易商|belongs to another broker
序列无效|Invalid sequence
实体复用了|Entity reused
序号|sequence number
重复实体|Duplicate entity
快照包含未知品种|Snapshot contains unknown symbols
归档账本不完整|Incomplete ledger archive
成交净盈亏与费用不一致|Net P&L and fees do not reconcile
余额与账本不一致|Balance does not match ledger
净值或保证金与仓位不一致|Equity or margin differs from positions
模拟外汇与黄金|Simulated FX and gold
每手单边手续费|One-way fee per lot
欧元|EUR
美元|USD
英镑|GBP
黄金|Gold
贵金属|Metals
主账户|Main account
策略账户|Strategy account
模拟数字资产与黄金|Simulated crypto and gold
独立合约规格与费率|Separate contract specs and fees
比特币|Bitcoin
实时盈亏|Live P&L
当前账户浮动盈亏的常驻通知|Persistent notification for this account's unrealized P&L
无法创建数据目录|Could not create data directory
成功后将自动返回|Returns automatically after sign-in
官方网页登录|Official web sign-in
系统密码服务负责保存和自动填充|Your system password service manages saving and autofill
登录后可选择保存密码|You can save the password after signing in
系统自动填充尚未启用|System autofill is disabled
请到系统设置选择密码或自动填充服务|Select a password or autofill service in system settings
系统自动填充设置|Autofill settings
已阻止离开官方登录域名|Navigation outside the official sign-in domain blocked
官方页面完成登录|official page to complete sign-in
网页登录已成功|Web sign-in successful
正在自动返回交易终端|Returning to the terminal
等待系统提示保存密码|Waiting for the system password prompt
最多再等|up to
正在自动返回|Returning automatically
登录会话不完整或已过期|Sign-in session is incomplete or expired
""")
    // Accounts
    addLabels("""
券商未提供合约上限|Broker did not provide a contract limit
券商基础规则未设置固定合约上限|No fixed contract limit in broker rules
基础规则上限|Base limit
等值|equivalent
账户含阶梯规则|Tiered account rules
品种限制|Symbol restrictions
连续及所有月份|Continuous and all months
仅指定合约|Specific contract only
输入代码，如 MES、MNQ 或 MESZ6|Enter symbols, e.g. MES, MNQ or MESZ6
空格、逗号或回车添加，可一次粘贴多个代码。|Add with Space, comma or Enter. You can paste several codes at once.
请检查代码格式，每个最多 48 个字符，合计最多 200 个。|Check the format. Use up to 200 symbols of 48 characters each.
已在列表中|Already listed
阶梯和可追加数量以|tier limits and remaining capacity are set by
为准|rules
账户读取失败|Failed to load accounts
账户列表不可用|Account list unavailable
账户不存在或不唯一|Account missing or ambiguous
个人|Personal
的账户数据|account data
行情来自|Market data from
交易权限由个人密钥及|Trading permissions depend on the personal key and
账户授权决定|account authorization
账户类型未提供|Account type not specified
持仓或订单状态未确认|Position or order status unconfirmed
交易结果待核对|Trade result pending verification
请到|Check in
核对后重新连接|and reconnect after verifying
账户已同步|Account synced
交易权限以密钥和账户授权为准|Access depends on key and account permissions
账户未授权|Account not authorized
订单日志读取失败|Failed to load order journal
请刷新或在|Refresh or check in
核对|to verify
连接已关闭|Connection closed
请核对|Check
到期合约|dated contract
报价来自|Quotes from
成交以|Execution subject to
本单将作为仅减仓单提交|This order will be submitted as reduce-only
持仓减少后可能被缩量或取消|Quantity may be reduced or canceled if the position shrinks
挂单修改正在验证|Verifying order modification
账户状态未确认|Account status unconfirmed
持仓已结束或未同步|Position closed or out of sync
持仓数量无效|Invalid position size
订单已结束或未同步|Order closed or out of sync
持仓或保护单关系已变化|Position or protection links changed
每次只能修改一条止盈或止损|Edit only one stop or target at a time
合约规格未确认|Contract specs unconfirmed
该保护由多张订单组成|This protection includes multiple orders
中逐项移除|and remove each separately
主界面交易正在验证|Verifying trading access
当前只读|Read-only
当前密钥没有交易权限|This key lacks trading permission
交易请求标识无效|Invalid trade request ID
服务器状态同步失败|Server sync failed
本次未发送交易请求|No trade request was sent
交易参数无效|Invalid trade parameters
保护操作已发送|Protection request sent
但最终状态未确认|final status unconfirmed
拒绝了请求|rejected the request
请求中断|Request interrupted
订单结果待核对|Order status pending verification
确认后重新连接|Reconnect after verifying
当前账户没有期货市场权限|This account lacks futures permissions
期货账户|Futures account
请先核对连接|Check your connection first
行情合约规格不可用|Market data contract specs unavailable
期货数量必须为正整数张|Quantity must be a positive whole number of contracts
合约未确认|Contract unconfirmed
请输入符合最小变动单位的价格|Enter a tick-aligned price
下单数量超过|Quantity exceeds
基础规则估算上限|estimated limit under base rules
当前额度下本单需作为仅减仓单提交|Current capacity requires a reduce-only order
请取消本单止盈止损|Remove this order's stop loss and take profit
并检查账户规则和挂单|and check account rules and working orders
行情来源|Market data feed
请选择行情数据源|Select a market data feed
请选择行情数据源后操作|Select a feed before proceeding
行情数据源已断开|Feed disconnected
行情数据源尚未连接|Feed not connected
行情数据源账户已变化|Feed account changed
请先在设置中连接|Connect in Settings first
连接状态异常|Connection error
请重新连接|Reconnect
请先选择行情来源|Select a feed first
图表合约月份尚未确认|Chart contract month unconfirmed
行情来源没有提供可交易的到期合约|Feed did not provide a tradable dated contract
订单合约与行情来源提供的合约不一致|Order contract does not match the feed
行情合约规格无效|Invalid feed contract specs
行情来源或图表品种已切换|Feed or chart symbol changed
合约月份已变化或尚未确认|Contract month changed or unconfirmed
合约规格已变化|Contract specs changed
行情不可用或已延迟|Market data unavailable or delayed
请重新检查报价|Check the quote again
美东|Eastern time
换日|day reset
美东自然日|Eastern calendar day
本机自然日|Local calendar day
日志读取失败|Unable to read log
日志数据不可用|Log unavailable
订单列表不可用|Order list unavailable
订单分页状态不可用|Order pagination unavailable
订单分页游标不完整|Incomplete order cursor
订单记录格式错误|Invalid order record
订单账户不匹配|Order account mismatch
订单编号缺失|Missing order ID
平仓记录不可用|Closed trades unavailable
平仓记录未完整返回|Incomplete closed trade history
平仓记录格式错误|Invalid closed trade record
平仓账户不匹配|Closed trade account mismatch
平仓合约缺失|Closed trade missing contract
平仓合约规格不可用|Closed trade contract specs unavailable
平仓数量不可用|Exit quantity unavailable
入场价不可用|Entry price unavailable
平仓价不可用|Exit price unavailable
平仓记录缺少编号|Missing closed trade ID
平仓方向不可用|Exit side unavailable
入场时间不可用|Entry time unavailable
平仓时间不可用|Exit time unavailable
订单分页重复|Duplicate order page
订单历史页数过多|Too many order history pages
当前列表可能不完整|This list may be incomplete
平仓记录读取失败或合约规格不完整|Could not load closed trades or verify contract specs
到期合约无法识别|Unknown dated contract
合约类型无法确认|Contract type unconfirmed
合约数量无法确认|Contract quantity unconfirmed
暂只允许仅减仓|Only reduce-only orders are available
未返回基础上限|No base limit returned
基础上限无法识别|Unrecognized base limit
未返回可用的正数基础上限|No positive base limit returned
未返回可识别的|Missing or invalid
换算比例|conversion ratio
部分减仓将按仅减仓提交|Partial exits will be submitted as reduce-only
基础值估算本单最多|Estimated quantity limit
已计入持仓及开仓挂单|includes positions and working entries
规则可能更严格|rules may be stricter
基础上限已返回|Base limit received
但合约或挂单数量无法计算|unable to determine contract or order quantities
会话请求未成功|Session request failed
会话数据缺失|Missing session data
会话类型不匹配|Session type mismatch
会话权限不可识别|Unknown session permissions
未返回授权账户|No authorized account returned
缺失|missing
服务器返回未授权账户|Server returned an unauthorized account
账户市场格式错误|Invalid market for this account
账户列表缺失|Missing account list
账户列表包含重复项|Duplicate accounts
挂单读取失败|Could not load working orders
订单缺少|Order missing
订单缺少合约|Order missing contract
挂单列表缺失|Missing working orders
请选择账户|Select an account
请输入到期合约|Enter a dated contract
例如|for example
不能使用连续合约|Continuous contracts are not accepted
订单类型错误|Invalid order type
数量必须为|Quantity must be
会话续期失败|Session renewal failed
会话权限已变化|Session permissions changed
会话账户不可用|Session account unavailable
账户授权已变化|Account permissions changed
会话令牌不可用|Session token unavailable
读取失败|Read failed
响应过大|Response too large
密钥只有只读权限|This key is read-only
不支持的交易操作|Unsupported trading action
请检查账户权限|Check account permissions
合约和限频|contract and rate limits
请求结果未确认|Request outcome unconfirmed
未接受请求|Request rejected
请检查账户权限和订单参数|Check permissions and order parameters
保护操作结果未确认|Protection result unconfirmed
保护操作结果不完整|Incomplete protection result
已返回结果|Result received
正在核对保护单|Verifying protective orders
命令未被受理|Command rejected
命令|Command
服务器已处理|Server processed the command
请刷新订单和持仓核对|Refresh orders and positions to verify
账户没有|Account lacks
市场权限|market access
请选择有|Choose an account with
权限的账户|permissions
服务器处理失败|Server processing failed
仍在处理|Still processing
核对后再操作|Verify before proceeding
当前账户仅支持永续合约|This account only supports perpetual contracts
请输入完整的|Enter your complete
开头|prefix
身份验证|Authentication
身份验证失败|Authentication failed
请检查密钥是否完整|Check the full key
身份验证被拒绝|Authentication rejected
请检查账户及密钥权限|Check account and key permissions
请求过于频繁|Too many requests
请检查网络或稍后重试|Check your network or try again later
缺少会话令牌|Missing session token
读取账户|Load account
读取账户失败|Could not load accounts
请检查账户权限或稍后重试|Check account permissions or try again later
没有找到可确认属于|No verified account found for
的账户|account
自带模拟账户不会显示|Built-in demo accounts are hidden
请检查该密钥的账户归属|Check which account owns this key
未发送订单|No order was sent
交易数据读取失败|Trade data read failed
交易数据格式错误|Invalid trade data format
交易数据不可用|Trade data unavailable
持仓读取失败|Position read failed
持仓列表不可用|Position list unavailable
持仓数据不可用|Position data unavailable
持仓数据格式错误|Invalid position data
缺少|Missing
的行情合约规格|market data contract specs
价格不可用或与最小变动不匹配|Price unavailable or off tick
持仓均价不可用或超出精度|Average entry price unavailable or too precise
合约规格不可用|Contract specs unavailable
行情不可用|Market data unavailable
持仓缺少账户标识|Missing position account ID
持仓数量不可用|Position quantity unavailable
持仓数量超出支持范围|Position size out of range
持仓缺少到期合约|Position missing dated contract
保护单关系尚未确认|Protective order links unconfirmed
订单缺少账户标识|Missing order account ID
订单缺少到期合约|Order missing dated contract
订单数量不可用|Order quantity unavailable
订单成交数量不可用|Filled quantity unavailable
未知挂单类型|Unknown working order type
未知订单方向|Unknown order side
订单缺少标识|Missing order ID
订单与保护关系待确认|Order and protection links pending
仓位保护同步|Sync position protection
保护单关联或数量未确认|Protective links or size unconfirmed
暂不可修改|Editing unavailable
""")
    // Rithmic
    addLabels("""
无法确认历史范围|Unable to confirm historical range
止损和止盈是两张互不关联的订单|Stop and target are independent orders
成交一条不会撤销另一条|Filling one will not cancel the other
这里不能移除止损|Cannot remove a stop here
要去掉一条|To remove a leg
请撤销它的挂单|cancel its working order
行情与净额期货账户|Quotes and netted futures accounts
尚未连接|Not connected
连接已重置|Connection reset
系统名称|System name
不在该网关提供的列表中|not listed by this gateway
正在登录|Signing in to
订单服务|order service
服务器已返回|Server returned
个账户|accounts
正在读取交易路由|Loading trade routes
订单和成交|orders and fills
正在登录盈亏服务|Connecting to P&L
正在登录行情服务|Connecting to quotes
正在登录历史数据服务|Connecting to history
正在加载合约规格|Loading contract specifications
连接期间服务中断|Service interrupted during connection
当前登录没有可访问的交易账户|No accessible trading accounts for this login
净额持仓|Net positions
正在加载默认合约|Loading default contract
正在等待重新连接|Waiting to reconnect
连接中断|Connection lost
逐笔窗口已清空|Time and sales cleared
连接恢复失败|Reconnection failed
未重放任何交易指令|No trade commands replayed
重新同步失败|Resync failed
请重试同步或在|Retry sync or check in
账户连接已断开|Account disconnected
请先恢复连接|Reconnect first
正在重新读取账户状态|Reloading account status
不会重发交易指令|Trade commands will not be resent
账户状态已重新同步|Account status synced
服务器拒绝|Server rejected
被拒绝|Rejected
服务器强制登出了订单连接|Server signed out the order connection
拒绝了一个请求|rejected a request
服务器强制登出了盈亏连接|Server signed out the P&L connection
行情连接已断开|Market data disconnected
服务器强制登出了行情连接|Server signed out the data connection
服务器强制登出了历史数据连接|Server signed out the history connection
主力无法确认|Lead contract unconfirmed
部分合约规格无法加载|Some contract specs failed to load
缺失规格的品种不可交易|Trading unavailable for missing specs
主力合约查询超时|Lead contract lookup timed out
连续合约下单已暂停|Continuous contract trading paused
主力已确认|Lead contract confirmed
服务器未返回主力合约|No lead contract returned
主力合约规格无法加载|Lead contract specs unavailable
部分行情订阅失败|Some subscriptions failed
未订阅订单流|Order flow not subscribed
等待连接或主力合约确认|Waiting for connection or lead contract
正在订阅实时逐笔|Subscribing to live trades
等待|Waiting for
深度|depth
服务器未提供|Server did not provide
逐笔仍可使用|Trades still available
深度不可用|Depth unavailable
所选日期超出券商历史接口范围|Selected dates outside broker history range
券商行情尚未连接|Broker quotes not connected
券商历史行情尚未连接|Broker history not connected
行情连接已变化|Feed connection changed
历史数据需要重新补取|History backfill required
券商未提供连续合约路由|No continuous route provided
历史只包含当前合约|History covers only the current contract
历史格式不完整|Incomplete history format
历史范围未确认|Historical range unconfirmed
暂无法订阅|Subscription temporarily unavailable
实时成交订阅尚未就绪|Live trade subscription not ready
历史数据请求超时|History request timed out
可重新选择品种或周期重试|Reselect symbol or interval to retry
历史数据加载失败|History load failed
服务器没有|No server data for
的连续历史|continuous history
图表只显示|Chart only shows
历史缺口超过当前缓存容量|History gap exceeds cache size
请增大缓存后重试|Increase cache size and retry
历史未与已有缓存接续|History does not connect to cache
券商返回不完整的历史|Incomplete broker history
该合约有多个保护单|Multiple protective orders for this contract
核对后再修改|Verify before editing
订单已部分成交|Order partially filled
暂不可改价|Price cannot be changed yet
订单状态为|Order status
止损和止盈互不关联|Stop and target are independent
只能单独修改这张单的价格|Only this order's price can be edited
仅显示|Display only
保护单尚未唯一关联到当前净仓|Protective order not uniquely linked to net position
无法识别的括号订单类型|Unknown bracket order type
有交易指令尚待核对|Trade command pending verification
已暂停发送后续指令|Further commands paused
请同步账户或在|Sync your account or check in
指令已受理|Command accepted
等待服务器订单|Waiting for server order
仓位更新|position updates
线正在补齐|bars loading
当前登录中没有该账户|Account outside this login
无法确认可下单数量|Tradable quantity unconfirmed
服务器风控的单笔最大数量|Server order size limit
服务器单笔上限|Server limit per order
持仓额度可用|Available position allowance
等待风控资料|Waiting for risk parameters
风控数据不完整|Incomplete risk data
持仓或挂单数据不完整|Incomplete positions or working orders
持仓或挂单数量异常|Invalid position or working order size
请先同步账户|Sync the account first
未确认 Micro 比例|Micro ratio unavailable
按原始限额估算|Using unscaled limits
已计入持仓和开仓挂单|Includes positions and working entries
正在核对 Rithmic 上限|Checking Rithmic limits
数量超过当前可下单上限|Quantity exceeds the current limit
服务器未提供数量上限|Server did not provide a size limit
以下单校验为准|subject to order validation
挂单已结束或不属于当前账户|Working order closed or belongs to another account
该单不是可编辑入场单|Entry cannot be edited
括号保护单请通过仓位止损|Edit brackets through position stop loss
止盈修改|take profit controls
该挂单的括号保护尚未确认或正在处理|Order brackets unconfirmed or processing
撤销或不属于当前账户|canceled or belongs to another account
挂单版本已变化|Working order changed
订单正在处理|Order processing
请重新确认订单|Confirm order again
没有可用的交易路由|No trade route available
核对账户权限|Check account permissions
止盈距离入场价至少一个最小变动单位|target must be at least one tick from entry
括号保护单或处理中的订单不能按入场单改价|Cannot reprice brackets or processing orders as entries
挂单正在处理|Working order processing
服务器不支持将两次修改作为一个操作执行|The server cannot combine these changes into one action
这里只能修改已有括号保护|Only existing brackets may be edited here
添加或删除保护请在|Add or remove protection in
括号保护的当前档位未知|Current bracket level unknown
请先同步账户|Sync account first
仓位已结束或不属于当前账户|Position closed or belongs to another account
仓位或保护订单关系已变化|Position or protective link changed
止盈修改需要有效的实时报价|target changes require live quotes
没有唯一可修改的保护订单|No unique editable protective order
保护订单已被替换或不再有效|Protective order replaced or invalid
已提交|Submitted
单正在处理或已结束|order processing or closed
撤销原|Cancel original
未下|Not submitted
已请求撤销原|Cancel requested for original
服务器|Server
秒内未确认|seconds without confirmation
请同步账户后核对|Sync the account and verify
在撤销前已成交|Filled before cancellation
未再下|No replacement sent
请核对仓位|Check position
但仓位已变化|but the position changed
请核对仓位与保护|Check position and protection
但仓位上又出现了其他保护单|but new protective orders appeared
但连接状态已变化|but connection status changed
仓位当前没有|Position currently has no
请立即处理|Action required immediately
但实时报价已失效|but live quote expired
但|but
已撤销原|Canceled original
止盈已作为|target submitted as
重新提交|resubmitted
被拒|Rejected
这张订单不能单独修改|This order cannot be edited separately
这里只能单独改价格|Only price can be changed here
数量请在|Adjust size in
连续合约不能直接下单|Cannot trade a continuous symbol directly
请等待主力合约解析|Wait for contract resolution
连续合约映射尚未加载|Continuous mapping not loaded
交易连接未就绪|Trade connection not ready
账户不在当前登录中|Account outside this login
数量超过服务器风控的单笔上限|Quantity exceeds the server order limit
无可用实时|No live
或报价超过|or quote older than
突破入场方向或距离无效|Invalid stop entry side or distance
该合约已有净仓|Contract already has a net position
不能再叠加括号保护|Cannot add more bracket protection
盈亏按合约价值估算|P&L estimated from contract value
未扣手续费|before fees
保证金和最终成交以|Margin and final fills determined by
市价单的括号保护按实际成交价加减相同|Market order brackets use the same distance from the fill in
数生成|units
实际|Actual
价位可能与输入不同|price may differ from input
订单无效|Invalid order
同一请求|Same request
不可用于不同指令|cannot be reused for different commands
无效|invalid
请求无效|Invalid request
操作未完成|Action incomplete
请刷新账户状态后核对|Refresh and verify account status
订单连接不可用|Order connection unavailable
缺少服务器回执|Missing server acknowledgment
缺少订单回执|Missing order acknowledgment
无法确认结果|Cannot confirm result
已受理|Accepted
最终结果以服务器订单|Final result depends on server order
仓位更新为准|and position updates
服务器已确认该指令|Server confirmed this command
未重发|Not resent
交易结果未知|Trade result unknown
未自动重试|No automatic retry
当前会话已暂停发送交易指令|Trade commands paused for this session
服务器状态已确认|Server state confirmed
未重发指令|Command not resent
深度已清空|Depth cleared
等待新批次|Waiting for next batch
服务器未提供此合约的|No data from server for this contract's
请检查行情权限|Check market data permissions
聚合深度快照边界尚未验证|Aggregate depth snapshot bounds unverified
仅显示买一|Showing best bid only
卖一|best ask
深度更新不完整|Incomplete depth update
等待有效快照|Waiting for valid snapshot
实时逐笔与|Live trades and
仅本次订阅窗口|Current subscription only
服务器已强制登出|Server forced sign-out
可能超过了该登录允许的并发会话数|Login may have exceeded its session limit
请求超时|Request timed out
结果未知|Outcome unknown
登录没有返回结果|No sign-in response
返回码|Return code
订阅未确认|Subscription unconfirmed
用户名|Username
网关地址必须是|Gateway address must be
主机|host
端口|port
网关端口无效|Invalid gateway port
""")
    // Tradovate
    addLabels("""
交易日数量无效|Invalid number of trading days
交易时段无效|Invalid trading session
交易日时段不唯一|Multiple sessions for one trading day
交易日时段重叠|Overlapping trading sessions
缺少上一完整交易日|Previous completed session unavailable
交易日历末尾已超过|Calendar data is older than
等待更新|Waiting for an update
合约月份品种不匹配|Contract month belongs to another product
缺少到期时间|Missing expiration
候选月份为空或超出完整查询上限|Candidate list empty or exceeds the query limit
候选月份重复|Duplicate candidate month
候选合约不完整或品种不匹配|Incomplete or mismatched candidate contracts
候选合约不唯一|Ambiguous candidate contract
部分候选月份缺少合约|Missing contracts for some months
无法完整比较成交量|Cannot compare all volumes
候选合约的完整交易日不一致|Candidate trading days do not match
日成交量无效|Invalid daily volume
上一完整交易日没有有效成交量|No valid volume for the last completed session
上一完整交易日成交量并列|Tied volume in the last completed session
无法唯一确定主力|Cannot identify a unique lead contract
日线交易日期无效|Invalid trading date on daily bar
日线数据格式无效|Invalid daily bar format
日线交易日期不匹配或无效|Invalid or mismatched daily trading date
日线交易日期不匹配或缺失|Missing or mismatched daily trading date
日成交量缺失|Missing daily volume
日线收盘价缺失|Missing daily close
已完成日线发生更新|Completed daily bar revised
已完成日线收盘价发生更新|Daily close revised
完整交易日日线缺失或不唯一|Missing or duplicate completed daily bar
完整交易日收盘价缺失或不唯一|Missing or ambiguous daily close
月份所属品种不一致|Contract months belong to different products
月份标识缺失|Missing maturity ID
月份到期时间缺失|Missing expiration date
月份重复|Duplicate month
没有可用月份|No available months
券商试算错误|Broker preflight failed
响应缺少数量校验结果|Response missing quantity check
券商试算拒绝|Broker rejected preflight
账户可用额度已变化|Account capacity changed
请刷新数量上限|Refresh the quantity limit
账户交易状态已变化|Account trading status changed
券商试算拒绝当前账户或交易时段|Preflight rejected for this account or session
保护|Protection
退出关联尚未确认|Exit link not verified
订单不在当前有效账户范围|Order outside the active accounts
存在反向挂单|Opposing order exists
保护关联尚未完整确认|Protection links not fully verified
存在多组保护|Multiple protection groups
请在挂单列表中逐项核对|Review each working order
存在多个同类止损|Multiple stops of the same type
无法确定哪一条对应当前仓位|Cannot identify which one belongs to this position
父子关系已确认|Parent and child link verified
但尚未确认两条保护单的|but the protection orders still lack a verified
互斥关系|mutual exclusion link
保护单剩余数量与当前净仓不一致|Remaining protection size differs from net position
仅显示订单|Order display only
另有反向单的关联尚未确认|Another opposing order is unverified
暂不能修改仓位保护|Position protection cannot be changed yet
保护订单正在处理|Protection being processed
父子订单的账户|Parent and child accounts
合约或方向冲突|contract or side conflict
入场尚未成交|Entry not yet filled
保护单等待激活|Protection awaiting activation
关联不完整或不唯一|Incomplete or ambiguous links
方向或作用域不匹配|Side or scope mismatch
不构成唯一止损|No unique stop loss
止盈组合|take profit pair
父订单冲突|Parent order conflict
父订单身份冲突|Parent order identity conflict
当前没有可确认的同向净仓保护关联|No verified matching protection for this net position
订单属于多个策略|Order linked to multiple strategies
关联不明确|Ambiguous link
策略信息缺失或不属于当前账户的|Strategy missing or outside this account
多级或不完整|nested or incomplete
请在官网核对|Verify on the broker site
订单作用域冲突或关联记录未齐|Order scope conflict or missing links
的入场|entry
止盈关联尚未完整确认|target links not fully verified
与原生父子关系冲突|Conflicts with native parent and child links
与|and
关联冲突|link conflict
已有保护腿成交|One protective leg filled
等待净仓和关联订单同步|Waiting for net position and order updates
服务器成交配对|Server-matched fills
该挂单的止损|Stop loss for this order
止盈关联未确认|target link unconfirmed
属于|belongs to
或正在处理|or processing
服务器行情与净额期货账户|Broker quotes and netted futures accounts
登录会话已交接|Session received
授权账户列表|authorized accounts
服务器账户列表格式无效|Invalid server account list
服务器账户标识无效|Invalid server account ID
个授权账户|authorized accounts
正在连接账户流|Connecting to account stream
正在验证账户访问令牌|Checking account access token
账户授权成功|Account authorized
正在读取完整账户快照|Loading full account snapshot
已同步|Synced
正在并行加载合约规格|Loading contract specifications
资金快照和行情|balances and quotes in parallel
账户已连接|Account connected
部分合约规格加载超时|Some contract specifications timed out
当前会话没有可访问的交易账户|No accessible trading accounts in this session
盘口数据已过期|Order book data expired
请重试同步或在官网核对|Retry sync or verify on the broker site
登录会话已失效|Sign-in session expired
请重新打开官方登录页|Reopen the official sign-in page
账户快照不完整|Incomplete account snapshot
未将缺失的订单或仓位当作空账户|Missing orders or positions were not treated as an empty account
请重新同步|Sync again
已发现授权账户|Authorized accounts found
但账户流未返回对应记录|matching account stream data missing
未将缺失状态当作空仓|Missing data was not treated as a flat position
成交配对暂时无法读取|Matched fills temporarily unavailable
可重试同步|Retry sync
行情重连|Reconnecting market data
等待深度订阅|Waiting for depth subscription
交易已暂停|Trading paused
服务器行情|Server quotes
行情授权超时|Market data authorization timed out
账户登录状态仍保留|Login retained
行情授权|Market data authorization
行情已重连|Market data reconnected
合约搜索返回无效|Invalid contract search response
部分自选行情订阅失败|Some watchlist subscriptions failed
行情模式|Quote mode
不允许使用延迟报价下单|Orders blocked on delayed quotes
月份列表不可用|Contract month list unavailable
可用月份超出查询上限|Too many months to query
月份合约不可用|Dated contracts unavailable
月份合约不完整或品种不一致|Incomplete or mismatched contract months
候选合约规格不完整|Incomplete candidate specifications
连续合约尚未加载|Continuous contract not loaded
请选择同品种的到期合约|Select a dated contract for the same product
合约已不可用|Contract no longer available
合约月份信息缺失|Missing contract month
合约到期时间缺失|Missing contract expiration
合约已到期|Contract expired
合约月份信息已变化|Contract month information changed
核对期间交易时段或行情连接已变化|Session or connection changed during verification
匹配月份的合约规格已变化|Matched contract specs changed
核对期间交易时段已变化|Session changed during verification
匹配月份已到期|Matched contract expired
请重新核实|Verify again
查询期间交易日已切换|Trading day changed during lookup
请重新查询|Search again
主力合约规格尚未加载|Lead contract specs not loaded
日成交量查询超时|Daily volume request timed out
日成交量不可用|Daily volume unavailable
成交量主力已确认|Volume leader confirmed
合约或交易时段返回无效|Invalid contract or session response
行情尚未就绪|Market data not ready
日成交量行情权限或模式不可用|Daily volume permission or quote mode unavailable
核实交易日历末尾需要实时日线权限|Real-time daily access required at calendar end
日成交量历史通道缺失|Daily volume history channel missing
日成交量历史包丢失|Daily volume history packet lost
核实交易日历末尾需要实时日线通道|Real-time daily channel required at calendar end
日线交易日或成交量已更新|Daily trading date or volume changed
连续合约月份依据已过期或无法确认|Contract month verification expired or unavailable
请重新选择连续合约|Select the continuous contract again
合约月份批量查询返回无效|Invalid maturity batch response
合约月份批量查询不匹配|Maturity batch mismatch
合约元数据标识不匹配|Contract metadata ID mismatch
账户同步事件过多|Too many account sync events
券商历史数据读取失败|Could not read broker history
券商历史分页未完成|History paging incomplete
券商历史分页未向前推进|No progress loading history
历史订阅请求超时|History subscription request timed out
历史订阅失败|History subscription failed
历史行情查询限流|History request rate limited
需要稍后在官方应用重试|Retry later in the official app
等待服务端恢复|Waiting for server recovery
历史行情查询仍受限|History requests still rate limited
历史行情通道缺失|Missing history channel
历史订阅标识重复|Duplicate history subscription ID
历史订阅超时|History subscription timed out
正在重建行情连接|Reconnecting market data
历史补取失败|History backfill failed
已保留原缓存|Original cache retained
更早的历史读取失败|Failed to load earlier history
已收盘|Closed
线历史通道缺失|bar history channel missing
历史行情处于延迟模式|History is delayed
历史订阅未能取消|Could not cancel history subscription
未订阅盘口|No order book subscription
等待连接或交易合约确认|Waiting for connection or contract confirmation
正在订阅实时盘口|Subscribing to live depth
行情模式不可用|Quote mode unavailable
无法订阅深度|Depth subscription failed
请检查券商|Check broker
行情权限|market data permissions
盘口数据不完整或已过期|Incomplete or stale order book
等待新快照|Waiting for a new snapshot
历史补取未接上缓存|Backfill did not connect to cached history
订单正在处理或已部分成交|Order processing or partially filled
保护关联尚未匹配当前净仓|Protection does not match the net position yet
只能单独修改这张单|Edit this order individually
请同步账户或到|Sync account or visit
官网核对|the broker site to verify
等待服务端订单|Waiting for server order
当前授权中没有该账户|Account outside current authorization
数量校验频率受限|Quantity checks rate limited
已达本地每小时数量校验上限|Local hourly quantity check limit reached
如需平仓|To close positions
可尝试使用右上角的平仓功能|try the Flatten controls in the upper right
账户状态已变化|Account status changed
保护单请使用仓位止损|Use the position stop loss
止盈入口|take profit control
关联待确认的订单不可改价|Cannot reprice an order with pending links
已有净仓时不能再添加括号单|Cannot add a bracket to an existing net position
请先在官网核对保护关系|Verify protection on the broker site
保护单或关联待确认订单不能按入场单改价|Protective or unverified orders cannot be repriced as entries
这里只能修改已有止损|Only an existing stop can be changed here
添加或删除保护请到官网操作|Add or remove protection on the broker site
保护订单已被替换|Protective order replaced
保护订单关联或版本已变化|Protection link or version changed
数量须大于已成交的|Quantity must exceed filled quantity
数量大于当前净仓|Quantity exceeds net position
全部成交后会反向持仓|A full fill would reverse the position
该账户只有读取权限|Read-only account
该账户仍有未加载规格或均价的净仓|Some positions lack specifications or average prices
暂不允许新订单|New orders blocked
账户为只读|Account is read-only
另一条订单的回执|acknowledgment for the other order
成交更新为准|and fill updates
请求被拒绝|Request rejected
登录回复指定的主机无效|Invalid host in sign-in response
本程序不会连接该主机|Connection to this host blocked
登录回复把本连接的交易主机指向另一环境|Sign-in response points to a different trading environment
已拒绝连接|Connection refused
登录令牌格式无效|Invalid sign-in token format
登录主机无效|Invalid login host
尚未收到有效登录会话|Valid session not received
请完成官方网页登录|Complete the official web sign-in
登录令牌已过期或缺少有效期|Token expired or missing expiration
正在等待重新同步|Waiting for resync
券商请求受到限制|Broker rate limit reached
不支持的认证端点|Unsupported authentication endpoint
不支持的交易主机|Unsupported trading host
服务器要求改用其他地址|Server requested another address
请检查授权|Check permissions
连接或请求频率|connection or request frequency
服务端响应过大|Server response too large
请求未取得确定结果|Request outcome uncertain
请核对服务端状态|Verify server status
勿重复提交|Do not submit again
""")
    // Pine
    addLabels("""
数组切片超出可插入范围|Array slice outside insertion bounds
数组切片索引超出范围|Slice index out of range
数组切片嵌套超过限制|Array slice nesting limit exceeded
数组总量超过限制|Total array limit exceeded
数组容量超过限制|Array capacity exceeded
需要有效的数组对象|Valid array required
无法推断|Cannot infer
的元素类型|element type
不能切片空数组|Cannot slice an empty array
绘图对象列表为只读数组|Drawing arrays are read-only
数组索引不能为负数|Array indices must be nonnegative
数组索引|Array index
数组需要布尔元素|Boolean array required
不能从空数组取出元素|Cannot remove from an empty array
拼接数组类型必须相同|Array types must match to concatenate
不能读取空数组|Cannot read an empty array
暂不支持连接这种数组类型|Joining this array type is unsupported
数组统计函数需要数值数组|Statistics require a numeric array
参数|Parameter
超出数组的有效元素范围|outside valid array bounds
不支持的数组函数|Unsupported array function
必须在|must be between
之间|inclusive
协方差需要等长数组|Covariance requires equal array lengths
集合元素类型不支持该排序或搜索|Cannot sort or search this element type
需要可排序的字段|requires a sortable field
数组需要|Array requires
类型的元素|elements
日线历史存在较大缺口|Large gap in daily history
无法确定多日周期分组|Cannot group multi-day bars
该周期缺少完整的起始日线|Missing complete first daily bar for this interval
请先加载更早历史|Load earlier history first
集合排序类型无效|Invalid sort type
暂不支持将该集合元素转换为文字|Cannot convert this element to text
矩阵不存在|Matrix not found
映射不存在|Map not found
映射容量超过限制|Map capacity exceeded
矩阵容量超过限制|Matrix capacity exceeded
需要键和值类型|requires key and value types
集合数量超过限制|Collection count exceeded
映射键不能为|Map keys cannot be
需要有效的源映射|requires a valid source map
的映射类型必须相同|map types must match
源映射不存在|Source map not found
集合容量超过限制|Collection capacity exceeded
不支持映射方法|Unsupported map method
需要有效的映射或矩阵|Valid map or matrix required
重塑矩阵必须保持元素总数|Reshaping must preserve element count
拼接矩阵需要相同的列数|Matrices must have equal column counts to concatenate
不支持矩阵方法|Unsupported matrix method
矩阵维度超过限制|Matrix dimensions exceed limit
需要矩阵|Matrix required
矩阵元素类型不匹配|Matrix element type mismatch
矩阵运算需要方阵|Square matrix required
需要数组|Array required
数组元素类型与矩阵不匹配|Array and matrix types differ
新增行或列的长度与矩阵不匹配|New row or column length does not fit
矩阵运算需要|Matrix operation requires
类型|type
矩阵乘法的内侧维度不匹配|Inner dimensions must match for matrix multiplication
矩阵加减法要求相同形状|Matrix addition and subtraction require equal dimensions
不能为|cannot be
集合需要|Collection requires
无效的交易时区|Invalid exchange time zone
的日期字符串无效|invalid date string
日期或时间超出范围|Date or time out of range
逐笔成交与券商方向|Trades with broker side data
逐笔成交含未知方向|Some trades have unknown sides
低周期|Lower interval
部分柱无可用数据|Data missing on some bars
需要|requires
对象|object
不支持的|Unsupported
读取方式|read mode
的价值区须为|value area must be
不平衡比例须为正数|Imbalance ratio must be positive
一个脚本只能读取一组|A script can read only one set of
数据超出数值范围|data out of numeric range
必须是有效整数|must be a valid integer
有状态|Stateful
函数位置不能超过|call sites cannot exceed
类型不支持|type does not support
不支持函数|Unsupported function
函数位置重复|Duplicate call site
渐变的|gradient
不能小于|cannot be less than
周期必须是|length must be
的整数|integer
不支持的枢轴点类型|Unsupported pivot type
只支持数值或颜色|Only numbers or colors allowed
必须是|must be
仅支持类型相同的数值|Only numbers of the same type
布尔值或颜色|booleans or colors
不支持该格式|Unsupported format
可使用|use
仅支持数值|Only numbers
布尔值或字符串|booleans or strings
品种最小变动价位无效|Invalid minimum tick size
行|Line
的值无效|invalid value
脚本长度不能超过|Script length limit
只能单独写在脚本顶层|must appear alone at the top level
库导入格式应为|Import syntax
作者|author
库名|library name
版本|version
库别名须为标识符|Library alias must be an identifier
库别名|Library alias
库循环依赖|Circular library dependency
单个脚本最多链接|Maximum links per script
此脚本依赖的|Required by this script
库源码总量超过限制|Total library source exceeds limit
未找到|Not found
导入所需版本源码后重试|Import the required version and retry
可先在|First open
导入该版本源码|to import this version
库源码须以|Library source must start with
声明开始|declaration
的名称须与导入路径中的库名一致|name must match the import path
须为布尔常量|must be a constant boolean
库至少需要一个|Library requires at least one
声明|declaration
库全局常量|Global library constant
不能重新赋值|cannot be reassigned
库函数只能访问|Library functions can only access
全局变量|global variables
未导出|not exported
库函数不能使用|Library functions cannot use
的函数不能执行|functions cannot execute
调用|calls
数字资产|Crypto
矩阵特征值分解未收敛|Eigenvalue decomposition failed to converge
矩阵特征值分解未得到共轭对|Eigenvalues missing conjugate pair
奇异矩阵没有逆矩阵|Singular matrix has no inverse
矩阵奇异值分解未收敛|SVD failed to converge
不支持的绘图对象函数|Unsupported drawing function
对象或|object or
应由独立的对象集合处理|requires a separate object collection
的字号无效|invalid font size
的标签样式无效|invalid label style
的对齐方式无效|invalid alignment
字体需要|Font requires
仅支持|only supports
未闭合|Unclosed
代码块每层须缩进四个空格或一个制表符|Indent each block by four spaces or one tab
多行表达式请使用括号|Use parentheses for multiline expressions
缩进层数超过限制|Indentation limit exceeded
代码块不能一次缩进多层|Indent only one level at a time
版本指令应写为|Version directive syntax
请先将旧版本脚本转换为|Convert older scripts to
标识符长度不能超过|Identifier length limit
数字的指数缺少数字|Missing exponent digits
无效的数字字面量|Invalid numeric literal
数字字面量长度不能超过|Numeric literal length limit
字符串未闭合|Unterminated string
请用|Use
表示换行|for a line break
颜色字面量须为|Color literal must be
不支持字符|Unsupported character
不支持块注释|Block comments unsupported
请使用|Use
注释|comment
逻辑取反请使用|For logical negation use
括号嵌套超过限制|Parenthesis nesting limit exceeded
没有匹配的开括号|No matching opening bracket
脚本记号数超过限制|Script token limit exceeded
意外的代码块结束|Unexpected end of block
只能写在|only allowed at
库顶层|library top level
导出函数与方法须声明参数类型|Exported functions and methods must declare parameter types
限定符|qualifier
只允许导出基本类型的|Only primitive types can be exported as
常量|constants
此声明不能导出|This declaration cannot be exported
这里不应缩进|Unexpected indentation
只有|Only
和|and
后可开启代码块|can start a block
后应结束语句|expected end of statement after
没有匹配的|No matching
类型限定符须用于带类型的变量声明|Type qualifiers require a typed declaration
语句没有可赋值的返回值|Statement has no assignable return value
对象名|Object name
字段名|Field name
变量名|Variable name
变量声明须用|Variable declarations require
初始化|initialization
暂不支持自定义函数定义|Custom function definitions unsupported here
赋值目标须为简单变量名|Assignment target must be a simple variable
单行函数不能包含缩进代码块|Single-line functions cannot contain indented blocks
预期语句结束|Expected end of statement
此处语法不受支持|Unsupported syntax here
逗号后须有同一行的语句|Expected a statement on the same line after the comma
数组元素类型|Array element type
不支持的数组元素类型|Unsupported array element type
类型需要键和值类型|type requires key and value types
映射值类型|Map value type
不支持的映射值类型|Unsupported map value type
集合类型缺少|Collection type missing
不支持类型标注|Unsupported type annotation
数组类型缺少|Array type missing
枚举只能在脚本顶层定义|Enums must be declared at the top level
枚举类型名|Enum name
枚举类型名称重复|Duplicate enum name
枚举成员须另起一行|Start each enum member on a new line
枚举须包含缩进成员|Indent enum members
枚举成员名|Enum member name
枚举成员标题须为字符串|Enum title must be a string
枚举成员后应结束语句|Expected end of statement after enum member
枚举成员重复|Duplicate enum member
枚举必须至少有一个成员|Enum must have at least one member
枚举定义未结束|Unterminated enum declaration
自定义类型只能在脚本顶层定义|Custom types must be declared at the top level
自定义类型名|Custom type name
类型名称重复|Duplicate type name
类型字段须另起一行|Start each field on a new line
类型定义须包含缩进字段|Indent type fields
字段定义后应结束语句|Expected end of statement after field
字段名称重复|Duplicate field name
自定义类型必须至少有一个字段|Custom type must have at least one field
类型定义未结束|Unterminated type definition
自定义函数与方法只能在脚本顶层定义|Custom functions and methods must be declared at the top level
函数名|Function name
函数缺少|Function missing
参数限定符须配合类型使用|Parameter qualifiers require a type
函数参数名|Parameter name
函数参数缺少|Parameter missing
必须声明第一个接收参数的类型|Declare the first receiver parameter type
函数定义缺少|Function definition missing
函数表达式后应结束语句|Expected end of statement after function expression
元组缺少|Tuple missing
元组变量名|Tuple variable name
元组声明须使用|Tuple declarations require
元组声明后应结束语句|Expected end of statement after tuple declaration
分支须另起一行并缩进|Start each branch on a new indented line
后缺少缩进分支|missing indented branch after
的默认分支必须放在最后|default branch must come last
分支缺少|Branch missing
至少需要一个分支|At least one branch required
缺少分支结束|Missing end of branch
循环索引名|Loop index name
索引和值之间缺少|Index and value need a separator
循环变量名|Loop variable name
循环变量缺少|Loop variable missing
索引和值元组仅可用于|Index and value tuples can only be used in
起点|start
终点|end
语句缺少|Statement missing
控制语句嵌套超过限制|Control flow nesting limit exceeded
代码块须另起一行并缩进|Start a block on a new indented line
后缺少缩进代码块|missing indented block after
预期代码块结束|Expected end of block
表达式树深度超过限制|Expression tree too deep
表达式递归嵌套超过限制|Expression nesting limit exceeded
三元表达式缺少|Ternary expression missing
同一值不能连续使用两次历史引用|Cannot chain history references on one value
历史引用缺少|History reference missing
字段或方法名|Field or method name
数字字面量超出范围|Numeric literal out of range
作为此处的表达式|as the expression here
暂不支持|Unsupported
语法|syntax
预期表达式|Expected an expression
不能在这里使用|cannot be used here
分组表达式缺少|Grouped expression missing
元组表达式缺少|Tuple expression missing
后须为名称|must be followed by a name
名称路径长度不能超过|Name path length limit
位置参数须位于命名参数之前|Positional arguments must precede named arguments
调用参数之间应有|Expected a separator between arguments
末尾应有|expected at end
预期|Expected
自定义对象数量超过限制|Custom object limit exceeded
自定义对象不存在|Custom object not found
坐标对象不存在|Point not found
坐标对象数量超过限制|Point limit exceeded
坐标对象的引用|point reference
对象的引用|object reference
需要有效的自定义对象|Valid custom object required
没有字段|has no field
的正则表达式超过|regular expression exceeds
的正则表达式无效|invalid regular expression
超出匹配计算限制|Match computation limit exceeded
脚本历史序列存储超过限制|Series history storage limit exceeded
运行时序列数量超过限制|Runtime series limit exceeded
函数和代码块实例数量超过限制|Function and block instance limit exceeded
单根|Per
线的脚本计算量超过限制|bar calculation limit exceeded
脚本总计算量超过限制|Script calculation limit exceeded
脚本计算超时|Script calculation timed out
数据来源|Data source
集合|Collection
的元素不可盘中保留|elements cannot persist intrabar
暂不支持这种对象类型|Unsupported object type
同一源数组的多个|Multiple references to the same source array
切片暂不支持独立修改长度|Slices cannot change length independently
请保留源数组引用|Keep the source array reference
数组引用|Array reference
数组切片的源数组|Source array of slice
未声明变量|Undeclared variable
未声明对象|Undeclared object
对象字段|Object field
为|is
需要自定义对象|Custom object required
元组声明需要多个返回值|Tuple declaration requires multiple return values
元组变量数量与返回值数量不一致|Tuple size differs from number of return values
条件|Condition
需要有效整数起止值与正步长|requires integer bounds and a positive step
终点必须是有效整数|end must be a valid integer
需要有效的数组|requires a valid array
矩阵或映射|matrix or map
不支持的运算符|Unsupported operator
历史偏移必须是|History offset must be
无效的交易时段周期|Invalid session interval
的自定义交易时段目前仅支持日内周期|custom sessions require intraday intervals
无效的交易时段|Invalid session
的周期无效|invalid interval
暂不支持此多日历周期|Multi-calendar interval unsupported
线时间不在常规交易时段内|bar outside regular trading hours
无法计算周期边界|Cannot calculate interval boundary
无法确定调用|Cannot determine call to
的参数类型|argument type
无效的周期|Invalid interval
当前行情源不提供财报|Feed does not provide earnings
分红或拆股数据|dividends or splits
无法使用此锚点|Anchor unavailable
函数调用实例数量超过限制|Function instance limit exceeded
缺少参数|Missing argument
需要字符串|String required
无法转换到|Cannot convert to
当前行情没有汇率数据|No exchange rates in this feed
的品种必须是字符串|symbol must be a string
的周期必须是字符串|interval must be a string
不支持的跨周期格式|Unsupported interval format
需要非负整数|Nonnegative integer required
当前券商品种目录中找不到|Symbol missing from broker catalog
参数无效|Invalid argument
跨周期请求嵌套层数超过限制|Cross-interval request nesting limit exceeded
的周期必须不高于图表周期|interval cannot exceed chart interval
跨周期表达式暂不支持引用可变或循环局部变量|Cross-interval expressions cannot reference mutable or loop-local variables
函数参数|Function argument
的默认交易时段无效|invalid default session
需要枚举默认值|Enum default required
需要有效的时间戳|Valid timestamp required
需要有限数值|Finite number required
需要整数默认值|Integer default required
输入默认值超出|Input default exceeds
默认值类型不支持|Unsupported default type
脚本必须以|Script must begin with
开始|start
或下单|or trading
指标名称不能为空|Indicator name cannot be blank
需要同时声明|must also declare
使用绘图对象的指标不能声明非空|Indicators with drawings cannot specify a nonempty
请在图表周期绘图并用|Draw on the chart interval and use
读取数据|to read data
主图暂不支持为同一窗格的指标增加独立价格轴|Independent price scales in the same pane are unsupported
或单独窗格|or a separate pane
不能重复或重新声明|cannot be duplicated or redeclared
变量与历史表达式合计最多|Combined variable and history expression limit
不能重新赋值常量|Cannot reassign a constant
函数参数或函数中的全局变量|function argument or global variable inside a function
枚举名称重复或与内置类型冲突|Duplicate enum name or built-in type conflict
自定义类型名称重复|Duplicate custom type
只能用于循环|Only valid inside a loop
函数|Function
重复或不在顶层|duplicated or outside the top level
函数参数最多|Maximum function arguments
函数默认参数须为常量或内置序列|Defaults must be constants or built-in series
必填参数须在默认参数之前|Required arguments must precede defaults
的必填参数类型重复|duplicate required parameter types
必须是常量列表|must be a constant list
的选项必须是|options must be
的默认值必须位于选项列表中|default must be one of the options
的默认值需要常量|default must be constant
的默认值无效|invalid default
必须是枚举常量|must be an enum constant
的选项必须是枚举值|options must be enum values
必须是枚举列表|must be a list of enum values
的默认值必须在同一枚举类型的选项内|default must be an option of the same enum type
的选项必须是文本|options must be text
默认值必须在有效选项中|Default must be a valid option
可配置输入不能超过|Configurable input limit
文本最多|Maximum text length
不支持或未声明的名称|Unsupported or undeclared name
类型字段默认值不能递归创建自身|A field default cannot recursively construct its own type
只能声明一个|Only one declaration allowed for
必须在脚本顶层调用|must be called at the top level
绘图调用最多|Drawing call limit
不支持的函数|Unsupported function
参数必须是常量|Argument must be constant
的可变参数只接受位置参数|variadic parameters accept only positional arguments
至少需要|requires at least
个参数|arguments
位置参数不能放在命名参数之后|Positional arguments must precede named ones
的参数过多|too many arguments
不支持参数|Unsupported argument
时需要|requires
位置参数|positional argument
需要文本|Text required
需要颜色|Color required
的选项无效|invalid option
的线型无效|invalid line style
需要数值|Number required
需要布尔值或数值|Boolean or number required
静态跨周期请求的依赖超过限制|Static request dependency limit exceeded
静态请求依赖可变的局部变量|Static request depends on a mutable local variable
每个指标最多同时读取|Maximum simultaneous requests per indicator
同周期与低周期合计最多读取|Maximum combined requests at the chart interval or lower
组品种周期数据|symbol and interval pairs
回放时间尚不可用|Replay time unavailable
无法安全读取跨周期数据|Cannot safely read other intervals
跨周期表达式上下文超过限制|Cross-interval context limit exceeded
跨周期盘中状态超过缓存预算或已淘汰|Intrabar state exceeded cache capacity or was evicted
后续更新会从可用历史重建|Future updates will rebuild from available history
状态|state
此跨周期请求使用完整重算|Recalculating this cross-interval request in full
嵌套|Nested
周月聚合|weekly or monthly aggregation
墙钟表达式或未缓存的数据源无法保留目标|wall-clock expressions or uncached data cannot preserve
的盘中连续性|intrabar continuity
已按交易日历忽略非交易日的额外日线|Extra daily bars on skipped trading dates were ignored according to the exchange calendar
跨周期历史数据不足|Insufficient cross-interval history
跨周期|Cross-interval
线时间顺序无效|bars out of order
跨周期表达式暂不支持足迹请求|Footprint requests unsupported in cross-interval expressions
嵌套行情请求需要|Nested data requests require
跨周期表达式暂不支持绘图对象|Drawing objects unsupported in cross-interval expressions
跨周期表达式暂不支持引用重新赋值的全局变量|Cross-interval expressions cannot reference reassigned globals
跨周期表达式返回的对象存在循环引用|Circular reference in cross-interval result
跨周期表达式返回的对象数据过大|Cross-interval result too large
跨周期表达式包含当前无法传输的对象或集合|Cross-interval expression contains an unsupported object or collection
的表格位置无效|invalid table position
每个脚本最多创建|Maximum per script
个表格|tables
每个脚本的表格总容量不能超过|Total cells per script cannot exceed
个单元格|cells
引用|reference
表格已删除|Table deleted
合并区域与已有合并区域重叠|Overlapping merged regions
暂只支持数值|Only numbers
布尔值|booleans
枚举和颜色|enums and colors
的数字格式无效|invalid number format
格式化时间戳超出可用范围|Timestamp outside supported range
不支持的时间格式符|Unsupported time format symbol
的参数索引无效|invalid argument index
不支持格式|Unsupported format
的花括号未配对|unmatched braces
时间格式中的引号未配对|Unmatched quote in time format
的占位符不能嵌套|nested placeholders are not supported
当前券商无法为|Broker cannot supply
提供指定延长时段|requested extended hours
没有可用的美国常规时段|No US regular session available
当前券商不支持交易时段|Unsupported broker session
当前行情源不提供所请求的分红或拆股调整序列|Feed lacks the requested split or dividend adjustment
当前行情源不提供可切换回溯调整的连续合约序列|Feed lacks continuous series with switchable back adjustment
当前行情源不提供独立的结算价与收盘价切换|Feed cannot switch between settlement and closing prices
无效的品种代码|Invalid symbol
无效的品种修饰符|Invalid symbol modifier
需要交易所前缀和独立的品种代码|Separate exchange prefix and symbol required
类型推断未收敛|Type inference failed to converge
请简化变量依赖|Simplify variable dependencies
实际为|got
或更弱限定符|or weaker qualifier
的键需要基本类型或枚举|key must be a primitive or enum
的集合元素不能使用|invalid element type for collection
不同分支的元组长度必须一致|Tuple sizes must match across branches
表达式的类型|Expression type
不兼容|incompatible
初始化时必须声明变量类型|Declare the variable type when initializing
无返回值的调用不能赋给变量|Cannot assign a void call to a variable
变量|Variable
字符串拼接|String concatenation
赋值运算|assignment
字段|field
字段拼接|field concatenation
字段运算|field operation
的默认值需要字面量或内置变量|default must be a literal or built-in variable
映射时需要写出|map requires explicit
键|key
值|value
一元运算|Unary operator
不能直接比较|Cannot directly compare
判断缺失值|to check for missing values
三元条件|Ternary condition
不允许直接引用字面量的历史|Cannot reference a literal's history directly
不允许直接引用自定义对象字段的历史|Cannot reference a custom field's history directly
历史偏移|History offset
的集合元素或对象字段包含不允许盘中保留的类型|element or field cannot persist intrabar
不允许递归函数或方法|Recursive functions and methods unsupported
函数与方法的调用嵌套超过限制|Call nesting limit exceeded
库须先导出类型|Export the library type first
才能将其公开|before exposing it
的参数|argument
存在多个匹配的重载|multiple matching overloads
没有匹配的方法|No matching method
没有匹配的参数签名|No matching signature
时|when
条件和循环作用域不能调用行情请求|Data requests cannot run in a conditional or loop scope
库导出函数的跨周期表达式不能依赖它的参数|Exported library requests cannot depend on function arguments
函数调用类型推断超过限制|Call type inference limit exceeded
对象复制|Object copy
数组初值|Initial array value
矩阵初值|Initial matrix value
需要映射|Map required
映射键|Map key
映射值|Map value
矩阵操作需要|Matrix operation requires
矩阵元素|Matrix element
矩阵新增行或列|New matrix row or column
文本或自定义对象矩阵|Matrix of strings or custom objects
需要自定义对象矩阵|Matrix of custom objects required
需要数值矩阵|Numeric matrix required
矩阵运算的右操作数|Right operand of matrix operation
需要数组类型|Array type required
数组操作参数过多|Too many arguments for array operation
不接受|does not accept
数组元素|array element
待拼接数组|array to concatenate
需要数值数组|Numeric array required
文本或自定义对象数组|Array of strings or custom objects
需要数值或自定义对象数组|Array of numbers or custom objects required
需要自定义对象数组|Array of custom objects required
需要枚举类型的默认值|Enum default required
输入默认值|Input default
需要数值或颜色|Number or color required
需要序列变量|Series variable required
的格式参数需要数值|format requires numeric arguments
布尔|boolean
字符串或对应的数组|strings or their arrays
需要数值或布尔值|Number or boolean required
类型转换|Type conversion
颜色参数|Color parameter
复制的坐标|Copied point
多点线的|Polyline
不支持的绘图函数|Unsupported plot function
返回的引用|returned reference
的两个引用必须同类型且位于同一窗格|both references must have the same type and pane
必须大于或等于|must be at least
图形标记超过|Marker count exceeds
或减少标记|or reduce the number of markers
需要显示选项|Display option required
""")
    // More
    addLabels("""
成交均价／委托价|Average fill / order price
在 Hyperprop 创建个人 API 密钥。需要下单时请选择“读写”权限；行情来自另行选择的 Tradovate 或 Rithmic。|Create a personal API key in Hyperprop. Choose Read/Write to enable trading. Select Tradovate or Rithmic separately for quotes.
打开导航栏的「行情」。|Open Watchlist in the navigation bar.
从右侧打开「行情」。|Open Watchlist on the right.
钥匙串项|Keychain item
检查并买入|Review buy order
检查并卖出|Review sell order
检查并模拟买入|Review simulated buy
检查并模拟卖出|Review simulated sell
模拟买入|Simulate buy
模拟卖出|Simulate sell
最后报价|Last quote
实时报价|Live quote
拖动调整交易区高度|Drag to resize the trading area
拖动调整下单栏宽度|Drag to resize order entry
拖动调整行情栏宽度|Drag to resize the watchlist
成交均价|Average fill
委托价|Order price
页面启动脚本|document start scripts
受限消息通道|restricted messaging
当前系统|System
缺少登录需要的|lacks the following sign-in features:
请更新|Please update
或改用文件名以|or install the app with a built-in browser (filename ending in
结尾的内置浏览器版安装包|)
版本未知|Version unknown
不支持独立配置|does not support separate profiles
共用网站登录状态|share a browser session
证书校验失败|certificate validation failed
已停止登录|Sign-in stopped
登录页面加载失败|Unable to load the sign-in page
内置浏览器的页面进程已退出|The built-in browser has stopped
请取消后重新登录|Cancel and sign in again
正在启动内置浏览器|Starting the built-in browser
内置浏览器无法加载登录组件|The built-in browser could not load the sign-in component
请取消后重试|Cancel and try again
请检查网络后重试|Check your connection and try again
""")
}
