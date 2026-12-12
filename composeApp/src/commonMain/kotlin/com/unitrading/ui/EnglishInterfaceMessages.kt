package com.unitrading.ui

// Chinese source labels and their English display text. Numbered placeholders are presentation values.
internal fun englishInterfaceMessages(): Sequence<String> = sequenceOf(coreMessages, chartsMessages, ordersMessages, replayMessages, accountMessages, drawingMessages, indicatorsMessages, platformMessages, noticesMessages, remainderMessages, additionalMessages).flatMap { it.lineSequence() }

private val coreMessages = """
本地连续缓存	Local continuous history cache
官方连续参考历史 · 混合 B-ADJ	Official reference history · Hybrid B-ADJ
官方连续参考历史 · 券商返回价	Official reference history · Broker prices
已核实实际月份	Verified dated contracts
最早已加载	Earliest loaded
当前主力已核实	Current contract verified
当前主力待核实	Current contract awaiting verification
下一候选月份	Next candidate
官方连续参考历史暂不可用	Official continuous reference history is temporarily unavailable
已到达券商当前可用历史起点。	Reached the start of available broker history.
官方历史重叠区间不一致，已保留原缓存	Official histories disagree on their overlap. The saved history has been kept.
当前产品的近期实际月份无法核实，请检查目录及行情权限	Could not verify nearby deliveries. Check catalog and market data access.
近期主力候选月份身份待核实	Nearby candidate contract identities are awaiting verification
DOM 盘口	Market depth (DOM)
下单	Place order
交易	Trading
图表	Chart
行情	Market watch
订单流	Order flow
面板尺寸超出范围	Panel size is out of range
订单流面板比例超出范围	Order flow panel ratio is out of range
窗口位置超出范围	Window position is out of range
桌面布局无法读取，已使用默认尺寸。	Could not load the desktop layout. Default sizes are in use.
桌面布局保存失败，当前尺寸仍有效。	Could not save the desktop layout. The current sizes still apply.
上滑面板	Bottom sheet
从底部上滑，可拖动收起	Slide up from the bottom. Drag down to collapse.
停在图表下方或右侧，不遮挡 K 线	Dock below or beside the chart to keep the candles visible
停靠下单栏	Docked order panel
在对话框中下单	Place orders in a dialog
独立弹窗	Separate dialog
交易设置无法读取，已恢复交易确认、关闭键盘下单并打开成交音效。	Could not read trading settings. Order confirmation and fill sounds were enabled, and keyboard trading was disabled.
交易设置保存失败，设置未变更。	Could not save trading settings. Your previous settings still apply.
本地模拟	Local simulation
Live 实盘	Live
远程 Demo	Remote Demo
返回	Back
关闭	Close
重试保存	Retry save
订单流宽度	Order flow width
交易区高度	Trading area height
下单栏宽度	Order panel width
DOM 栏宽度	DOM width
分析栏宽度	Analytics width
行情栏宽度	Watchlist width
面板	Panels
持仓	Positions
分析	Analytics
设置	Settings
重置布局	Reset layout
在独立窗口中显示	Open in a separate window
收回	Dock
窗口	Windows
{0} 个面板在独立窗口中	{0} detached panels
没有独立窗口	No detached windows
已在独立窗口中	Detached
主窗口	Main window
独立窗口	Separate window
展开交易面板	Expand trading panel
收起交易面板	Collapse trading panel
已展开	Expanded
已收起	Collapsed
拖动调整{0}，双击恢复默认	Drag to adjust {0}. Double-click to reset.
恢复默认尺寸	Restore default size
授权未保存	OK
知道了	OK
输错次数过多，请在 {0}后重试。	Too many attempts. Try again in {0}.
正在检查授权	Checking license
输入授权码	Enter license key
验证通过后本机保持授权，重启应用无需再次输入。	Activation is saved on this device for future launches.
授权码	License key
显示授权码	Show license key
隐藏授权码	Hide license key
正在验证…	Verifying…
验证并进入	Verify and continue
{0} 分 {1} 秒	{0} min {1} sec
{0} 秒	{0} sec
正在恢复已保存的登录	Restoring saved sign-ins
登录交易账户	Sign in to a trading account
连接 Tradovate 后查看账户、行情和图表。	Connect Tradovate to view accounts, market data and charts.
连接 Tradovate 或 Rithmic 后查看账户、行情和图表。	Connect Tradovate or Rithmic to view accounts, market data and charts.
登录 Tradovate	Sign in to Tradovate
登录 Rithmic	Sign in to Rithmic
外观与主题	Appearance and theme
账户	Account
UniTrading · 交易终端	UniTrading · Trading Terminal
添加或重新连接 Tradovate、Rithmic，查看当前登录与子账户状态。	Add or reconnect Tradovate or Rithmic and view login and subaccount status.
账户与连接	Accounts and connections
管理交易确认、键盘快捷键与成交音效。	Manage trade confirmations, keyboard shortcuts and fill sounds.
管理交易确认与成交音效。	Manage trade confirmations and fill sounds.
子账户风控	Subaccount risk controls
查看并管理所选子账户的风控规则。	View and manage risk rules for the selected subaccount.
外观与图表	Appearance and charts
更改主题、图表时区、水印和交易日分割线。可管理 Tradovate 图表 K 线缓存。	Change theme, chart time zone, watermark and trading-day dividers. Manage the Tradovate chart cache.
回放 K 线缓存有独立的保留和清理设置。	Replay candles have separate retention and clearing settings.
保存布局	Save layout
选择退出时是否保存窗口与图表布局。	Choose whether to save the window and chart layout on exit.
管理持仓盈亏通知。	Manage position P&L notifications.
通知	Notifications
已保存的登录	Saved sign-ins
查看和管理本机保存的账户登录。	View and manage broker sign-ins saved on this device.
暂停或继续模拟行情，或按需重置本地模拟账户。	Pause or resume simulated data, or reset local simulation accounts.
关于与更新	About and updates
查看当前版本、检查更新和管理启动时自动检查。	View the installed version, check for updates and manage startup checks.
其他	Other
查看活动记录，也可在这里重看主界面、设置和回放导览。	View activity or revisit the workspace, settings and replay guides.
关闭设置	Close settings
认识设置	Explore settings
查看账户连接、交易偏好、图表与缓存等设置在哪。	Find account connections, trading preferences, charts and cache controls.
跳过	Skip
开始引导	Start tour
模拟已暂停	Simulation paused
模拟运行中	Simulation running
交易未就绪	Trading unavailable
已断开	Disconnected
已连接	Connected
已展开账户列表	Account list expanded
已收起账户列表	Account list collapsed
刷新服务器账户状态	Refresh account status from the server
同步账户	Sync account
正在同步…	Syncing…
添加或重新登录 Demo / Live 账户	Add or sign in again to a Demo or Live account
连接 Tradovate	Connect Tradovate
登录 Test / Paper / Live 系统	Sign in to a Test, Paper or Live system
连接 Rithmic	Connect Rithmic
使用个人 API 密钥连接 Traders Launch 等账户	Connect Traders Launch and other accounts with a personal API key
连接 Hyperprop	Connect Hyperprop
切换行情数据源	Switch market data source
选择已登录的 Tradovate 或 Rithmic	Select a signed-in Tradovate or Rithmic connection
断开 {0}	Disconnect {0}
断开当前连接，保留本机登录	Disconnect and keep the saved sign-in
断开当前连接；这个登录未保存，本机分析缓存一并清除	Disconnect and clear local analytics for this unsaved sign-in
下单界面	Order entry
图表交易时段	Chart session
跳过交易确认	Skip trade confirmation
键盘下单	Keyboard trading
{0} 买入 / {1} 卖出	{0} Buy / {1} Sell
成交音效	Fill sounds
搞笑功能：入场、止盈、止损成交时各播放一段搞笑音效，不想听可以关闭。	Play a sound after entry, take-profit and stop-loss fills.
图表时区	Chart time zone
Tradovate 图表 K 线缓存	Tradovate chart cache
每个品种、周期和时段最多 {0} 根 · 查看占用与清理	Up to {0} candles per symbol, interval and session · View usage and clear
自建连续合约	Native continuous futures
启用自建连续合约 Demo 下单	Enable Demo orders from native continuous charts
订单使用已复核的实际月份合约	Orders route to the verified dated contract
商品代码与周期水印	Symbol and interval watermark
在图表背景显示当前品种和周期	Show the current symbol and interval behind the chart
交易日分割线	Trading day dividers
已关闭	Off
自定义配色	Custom colors
默认配色	Default colors
退出时保存布局	Save layout on exit
退出时自动保存图表和窗口布局，不再询问。	Save the chart and window layout on exit without prompting.
退出时放弃本次图表和窗口布局修改，不再询问。	Discard this session's chart and window layout changes on exit without prompting.
暂停模拟行情	Pause simulated data
模拟时间每秒推进 15 秒	Simulated time advances 15 seconds per second
继续模拟行情	Resume simulated data
清空本地模拟交易并恢复初始资金	Clear local simulated trades and restore initial balances
重置所有模拟账户	Reset all simulation accounts
启动时自动检查更新	Check for updates on startup
发现新版本时弹窗提醒，可在这里关闭。	Show a prompt when an update is available.
新手引导	Getting started
重看主界面、设置和回放说明	Revisit the workspace, settings and replay guides
查看当前账户的交易与操作记录	View trades and actions for the current account
活动记录	Activity log
主界面导览	Workspace tour
自选、图表工具、标签和面板	Watchlist, chart tools, tabs and panels
设置界面导览	Settings tour
账户连接、交易偏好、图表和更新	Account connections, trading preferences, charts and updates
回放导览	Replay tour
选择历史日期和使用回放控件	Choose a historical date and use replay controls
常规时段对所有品种统一采用芝加哥时间每天 08:30–15:15，并自动适配夏令时。秒线由 1 秒数据合成，分钟至日线由 1 分钟数据合成；历史深度取决于券商提供的数据。此设置不限制下单。	Regular hours use 08:30–15:15 Chicago time for all symbols and follow daylight saving time. Second bars use 1-second data. Minute through daily bars use 1-minute data. History depth depends on the broker. Orders can still be placed outside these chart hours.
每个品种、周期和时段后台先缓存约 {0} 根。向左拖动请求更多历史时，按需增加到设置的上限。可设置 {1} 至 {2} 根，更改后重新连接行情生效。	The app caches about {0} candles per symbol, interval and session. Scrolling left grows the cache to the selected limit. Set a limit from {1} to {2} candles, then reconnect for the change to take effect.
缓存根数	Candle limit
保存	Save
本机 Tradovate K 线缓存	Local Tradovate candles
当前没有可清理的图表缓存。	There is no chart cache to clear.
全部品种	All symbols
仅清理连续缓存	Clear continuous cache only
清理所选	Clear selected
确认清理缓存？	Clear the cache?
将清理 {0}	Clear cache for {0}
将清理所有品种	Clear cache for all symbols
的 Tradovate 连续合约派生缓存。实际月份行情保存在原缓存中。	derived Tradovate continuous caches. Dated-contract candles stay in the source cache.
的 Tradovate 本机 K 线缓存及所有标签页中的 Tradovate 图表，包含各周期、时段和 Range。已关联的连续合约与当前月份也会一并清理，已打开的图表将重新加载。	local Tradovate candles and charts across all tabs, intervals, sessions and Range charts. Linked continuous and current-month contracts will also be cleared. Open charts will reload.
正在清理…	Clearing…
确认清理	Clear cache
取消	Cancel
显示交易日分割线	Show trading day dividers
颜色	Color
交易日分割线颜色	Trading day divider color
所有账户：下单、平仓、撤单直接提交；图表拖动改单松手生效；	Orders, position closes and cancellations are sent immediately for all accounts. Dragging an order line applies the change when released.
开启键盘下单时按键即成交。	With keyboard trading enabled, the key sends the order immediately.
当前子账户按风险计算手数，开启键盘下单时按键只打开下单栏，不会直接下单。	This subaccount uses risk-based sizing. The shortcut opens the order panel for a stop price.
点一下图表后，按 {0} 或 {1} 打开下单栏并选好买入或卖出，不会直接下单：	Click the chart, then press {0} or {1} to open the order panel with Buy or Sell selected.
当前子账户按风险计算手数，要先填写止损价。在输入框里打字不会触发。	This subaccount uses risk-based sizing. Enter a stop-loss price first. Shortcuts are disabled while typing in fields.
点一下图表后，按 {0} 市价买入、按 {1} 市价卖出；在输入框里打字不会下单。数量取下单面板，	Click the chart, then press {0} to buy at market or {1} to sell at market. Typing in a field never sends orders. Quantity comes from the order panel.
不带止损止盈。	No stop-loss or take-profit is attached.
开仓单按当前子账户的金额设置自动附加止损止盈。	Entry orders attach a stop-loss and take-profit using the subaccount's configured amounts.
已开启“跳过交易确认”，按键即成交。	Skip trade confirmation is on. A shortcut sends the order immediately.
按键后先弹确认框，Enter 确认，Esc 取消。	The shortcut opens a confirmation dialog. Press Enter to submit or Esc to cancel.
按券商可用范围保留	Keep all history the broker makes available
每品种、周期最多 {0} 根	Up to {0} candles per symbol and interval
{0} · 查看占用与清理	{0} · View usage and clear
回放 K 线缓存	Replay candle cache
券商补齐的数据按登录、品种和周期写入 KXZ 回放缓存。根数上限和清理操作只应用于这部分数据。	History from the broker is stored in the KXZ replay cache by sign-in, symbol and interval. The limit and clear controls apply to this data.
默认	Default
请输入大于 0 的有效根数。	Enter a candle limit greater than zero.
本机回放缓存	Local replay cache
当前没有回放缓存。	There is no replay cache.
清理	Clear
清理 {0} 的回放缓存	Clear the replay cache for {0}
清理该品种在本机保存的全部回放周期。下次回放将重新向券商请求。	Clear all replay intervals stored for this symbol. The next replay will request data from the broker.
界面	Interface
盈亏数字	P&L values
预览配色，保存后应用到所有页面。	Preview changes and save to apply them across the app.
恢复此主题默认颜色	Restore theme colors
选择{0}	Select {0}
选择{0}颜色	Choose a color for {0}
红	Red
绿	Green
蓝	Blue
使用颜色	Use color
正在读取常规时段历史 K 线。	Loading regular-session candles.
正在重建常规时段行情	Rebuilding regular-session data
自动平仓未完成	automatic flatten did not complete
自动平仓被中断，结果待核对	automatic flatten was interrupted and needs verification
，请检查券商持仓和挂单。	. Check positions and working orders at the broker.
选择行情来源失败	Could not switch the market data source
操作提示	Trade notice
账户和合约由交易商提供。列表为空时，应用不会用本地数据填充。	Accounts and contracts come from the broker. A blank list means the broker has supplied no entries.
搜索服务器合约，如 MES	Search broker contracts, e.g. MES
合约搜索失败，请检查连接和权限	Contract search failed. Check your connection and permissions.
查询合约	Find contract
连接	Connection
连接 / 重新登录 Tradovate	Connect or sign in again to Tradovate
连接 / 重新登录 Rithmic	Connect or sign in again to Rithmic
断开连接	Disconnect
行情：{0}{1} · {2}\n交易：{3}	Data: {0}{1} · {2}\nTrading: {3}
行情：{0}{1} · 交易：Hyperprop{2}	Data: {0}{1} · Trading: Hyperprop{2}
（未就绪）	(unavailable)
状态以服务器为准 · {0}	Status comes from the server · {0}
账户状态已同步	Account synced
同步失败，请检查连接后重试；未重发交易指令	Sync failed. Check your connection and try again. No order was resent.
无法保存图表交易时段，请重试	Could not save the chart session. Try again.
请输入有效的减仓数量	Enter a valid quantity to reduce
减仓数量不能超过持仓的 {0} {1}；反手请先平仓	You can reduce this position by up to {0} {1}. Close it before reversing direction.
请输入有效止损价 SL	Enter a valid stop-loss price (SL)
无法保存图表周期，请重试	Could not save the chart interval. Try again.
最多同时打开 {0} 个图表窗口	Up to {0} chart windows can be open at a time
新布局的绘图设置无法保存	Could not save drawings for the new layout
指标设置无法保存	Could not save indicator settings
图表周期无法保存	Could not save the chart interval
新建窗口失败：{0}	Could not open a new window: {0}
请重试	Try again
请先新建一个布局，再拖出当前布局	Create another layout before detaching this one
账户已切换，请重新检查后操作	The account changed. Check the account and try again.
操作失败：{0}	Action failed: {0}
品种或账户已切换，请重新选择仓位	Symbol or account changed. Select the position again.
仓位或止损/止盈已更新，请重新选择	The position or its SL/TP has changed. Select it again.
订单状态或保护关联已变化，请重新选择	Order status or its protective link changed. Select it again.
价格须大于零并符合最小变动单位	The price must be positive and match the tick size
订单状态已变化，请重新选择	Order status changed. Select it again.
改单价格无效	Invalid replacement price
保护单尚未唯一关联到当前仓位	The protective order cannot be uniquely matched to this position
新手引导进度保存失败	Could not save guide progress
展开账户栏	Expand account panel
当前图表品种已变更或尚未加载，请重新检查订单	The chart symbol changed or is still loading. Review the order again.
无法计算金额止损止盈	Could not calculate the amount-based stop loss and take profit
订单参数无效	Invalid order parameters
仓位已关闭或已更新，请重新选择	The position closed or changed. Select it again.
挂单已成交、已撤销或已更新，请重新选择	The order filled, was cancelled, or changed. Select it again.
已重置全部本地模拟数据	All local simulation data has been reset
订单参数无效，请检查数量与报价	Invalid order parameters. Check quantity and quote.
{0}，暂不可下单	{0} · Trading unavailable
请先在下单面板输入有效数量	Enter a valid quantity in the order panel first
当前子账户已启用订单风控或风控无法读取，不能从多头或空头仓位绘图创建挂单。	Order risk controls are enabled or unreadable on this subaccount. Entry orders from long or short position drawings are unavailable.
合约与子账户币种不同，无法按绘图风险计算手数。	The contract and subaccount use different currencies. Risk-based sizing from the drawing is unavailable.
当前报价不可用，请等待有效行情	No valid quote. Wait for market data.
自建连续图表的月份或 Demo 订单尚未就绪	The native continuous chart's dated contract or Demo orders are still unavailable
无法从绘图创建挂单	Could not create an order from the drawing
当前交易商不支持此类型的挂单	The broker does not support this order type
绘图订单参数无效	Invalid order parameters from the drawing
{0} 不在当前交易商已加载的合约里。点一下这里，再在图表上另选品种。	{0} is unavailable in the current broker catalog. Click here and choose another chart symbol.
品种未加载	Symbol unavailable
等待连续合约匹配实际月份	Waiting for the dated contract to be verified
Range 行情连接中断，等待重连	Range data connection lost. Waiting to reconnect.
正在获取券商 Range 行情	Loading Range bars from the broker
当前合约暂未返回 Range K 线	The broker has returned no Range bars for this contract yet
无法计算订单预览	Could not preview the order
请选择当前月份的未调整价格，或在下单面板确认实际合约后输入价格。	Use the current contract's unadjusted price, or verify the actual contract in the order panel before entering a price.
订单流分析	Order flow analysis
仓位	Position
挂单	Working orders
历史	History
数据表	Data table
指标	Indicators
指标 {0}	Indicators {0}
回放	Replay
图表全屏	Fullscreen chart
退出全屏	Exit fullscreen
券商月份时间线已修订，请重新开始回放	The broker revised the contract timeline. Restart replay.
保存失败	Save failed
子窗口账户设置	Detached window account
登录状态	Sign-in status
确认 {0} 下单	Confirm {0} order
确认平仓	Confirm position close
确认撤单	Confirm cancellation
确认模拟下单	Confirm simulated order
重置全部模拟数据？	Reset all simulation data?
平仓	Close position
撤单	Cancel order
重置	Reset
图表 / 指标 {0} → 下单 {1}	Chart / Indicator {0} → Order {1}
当前预估入场	Estimated entry
（预估）	(estimated)
未设置	Not set
止损价{0}	Stop-loss price{0}
止盈价{0}	Take-profit price{0}
未知 / 服务器校验	Awaiting server validation
预计保证金 USD	Estimated margin (USD)
键盘下单：按 Enter 确认，按 Esc 取消。	Keyboard trading: press Enter to submit or Esc to cancel.
平掉 {0} 的 #{1} 全部 {2} {3}，按当前可成交报价执行。	Close all {2} {3} of {0} position #{1} at the available market price.
撤销{0} #{1}。	Cancel {0} #{1}.
撤单后将移除这项保护，服务器也可能调整关联订单。	Cancelling removes this protection. The server may also adjust linked orders.
若已被触发，交易商将拒绝撤单。	The broker will reject cancellation if the order has already triggered.
将覆盖两个交易商的全部本地模拟余额、仓位、挂单和历史，并重新生成演示交易。此操作不能撤销。	This permanently replaces both brokers' local simulation balances, positions, working orders and history, then generates demo trades again.
正在撤单和平仓	Cancelling orders and closing positions
等待券商逐项确认。	Waiting for the broker to confirm each action.
修改挂单入场价	Edit entry price
原入场价 {0}	Original entry: {0}
新入场价	New entry price
预计保证金	Estimated margin
止损净盈亏	Net P&L at stop
止损毛盈亏	Gross P&L at stop
止盈净盈亏	Net P&L at target
止盈毛盈亏	Gross P&L at target
本次只改入场价，订单类型、数量和 SL/TP 不变。确认后会按最新报价重新校验。	Only the entry price changes. Order type, quantity and SL/TP are kept. The new price is checked against the latest quote when submitted.
挂单已成交、已撤销或版本已更新，请取消后重新选择。	The order filled, was cancelled or changed. Cancel this edit and select it again.
请输入符合品种精度的有效价格。	Enter a valid price for this symbol's precision.
应用改价	Apply price change
确认改价	Confirm price change
{0}（留空不设置）	{0} (leave blank to omit)
新{0}（留空移除）	New {0} (leave blank to remove)
新{0}（保留原价或修改）	New {0} (keep or edit the original price)
超出范围	Out of range
修改止损 / 止盈	Edit stop-loss / take-profit
添加止损 / 止盈	Add stop-loss / take-profit
原 SL {0} / TP {1}	Original SL {0} / TP {1}
止损 SL	Stop loss (SL)
止盈 TP	Take profit (TP)
每次只能修改一条保护线。请等服务器确认后再修改另一条。	Edit one protective order at a time. Wait for the server to confirm before editing the next.
当前显示预估结果。确认后由交易商校验并更新，跳空可能使实际结果与预估不同。	These results are estimates. The broker validates and updates them on submission. Price gaps may affect execution.
仓位已关闭或止损/止盈已更新，请取消后重新选择。	The position closed or its SL/TP changed. Cancel this edit and select it again.
价格须大于零，并符合该品种的最小变动单位。	The price must be positive and match the symbol's tick size.
应用修改	Apply changes
确认修改	Confirm changes
总览	Overview
持仓与订单	Positions and orders
平仓此子账户	Flatten this subaccount
平仓全部子账户	Flatten all subaccounts
{0} · 报价 {1} UTC · 无真实资金	{0} · Quote {1} UTC · Simulated funds
模拟行情 ×15	Simulated data ×15
平仓全部账户	Flatten all accounts
平台	Platform
账户总览	Account overview
暂停行情	Pause market data
继续行情	Resume market data
收起账户栏	Collapse account panel
请先完成当前交易操作	Complete the current trading action first
正在切换窗口，请检查账户与合约后重试	Switching windows. Check the account and contract, then try again.
订单参数尚未准备好，请检查后重试	The order parameters are not ready. Review them and try again.
下单 · {0}	Order · {0}
子账户不可用，请在此窗口重新选择子账户	Subaccount unavailable. Select one in this window.
切换到此窗口后显示对应合约的下单面板	Activate this window to open the order panel for its contract
正在加载当前图表合约	Loading the chart contract
激活此窗口	Activate window
收起下单面板	Collapse order panel
持仓 {0}	Positions {0}
挂单 {0}	Working orders {0}
成交 {0}	Fills {0}
平仓记录 {0}	Closed trades {0}
TL 账户与订单	TL accounts and orders
持仓 {0} · 挂单 {1}	Positions {0} · Working orders {1}
交易分析	Trade analytics
关闭分析	Close analytics
UniTrading · 图表 · {0} · {1}	UniTrading · Chart · {0} · {1}
收回标签	Dock tab
盘口随当前活动窗口切换	Market depth follows the active window
将恢复面板的位置和尺寸。图表内容、指标和绘图会保留。	Reset panel positions and sizes. Chart contents, indicators and drawings are kept.
重置布局？	Reset the layout?
确定重置	Reset layout
模拟存档无法读取	Could not read the simulation snapshot
\n请先备份原文件。继续重置会覆盖所有模拟账户。	\nBack up the existing file first. Resetting replaces all simulation accounts.
检查重置操作	Review reset
向左移动 {0}	Move {0} left
向右移动 {0}	Move {0} right
拖出图表布局	Detach chart layout
关闭图表布局	Close chart layout
新建窗口	New window
界面语言	Language
"""

private val chartsMessages = """
常规交易时间	Regular trading hours
电子交易时间	Electronic trading hours
交易日分割线颜色无效	Invalid trading day divider color
K线图	Candles
成交量蜡烛	Volume candles
空心K线图	Hollow candles
美国线	OHLC bars
带标记线	Line with markers
线形图	Line
阶梯线	Step line
面积图	Area
HLC区域	HLC area
基准线	Baseline
平均K线图	Heikin Ashi
柱状图	Columns
高-低	High–low
国际日期变更线西	International Date Line West
帕果帕果	Pago Pago
檀香山	Honolulu
亚当斯敦	Adamstown
甘比尔群岛	Gambier Islands
危地马拉城	Guatemala City
菲尼克斯	Phoenix
利马	Lima
加拉加斯	Caracas
南乔治亚岛	South Georgia
布宜诺斯艾利斯	Buenos Aires
UTC / 雷克雅未克	UTC / Reykjavík
普拉亚	Praia
拉各斯	Lagos
约翰内斯堡	Johannesburg
莫斯科	Moscow
迪拜	Dubai
卡拉奇	Karachi
达卡	Dhaka
上海	Shanghai
东京	Tokyo
曼谷	Bangkok
努美阿	Nouméa
布里斯班	Brisbane
塔拉瓦	Tarawa
阿皮亚	Apia
基里蒂马蒂	Kiritimati
伦敦	London
纽约	New York
芝加哥	Chicago
{0}（等待行情时间）	{0} (awaiting market time)
绘图布局标识无效	Invalid drawing layout ID
图表时段设置无效	Invalid chart session
图表类型设置无效	Invalid chart style
Range 设置无效	Invalid Range setting
周期超出范围	Interval is out of range
周期重复	Duplicate interval
收藏周期最多 {0} 个	Up to {0} favorite intervals
指标窗口比例超出范围	Indicator pane ratio is out of range
上次图表品种无效	Invalid last chart symbol
图表窗口顺序无效	Invalid chart window order
图表同步设置无效	Invalid chart synchronization settings
图表布局比例无效	Invalid chart layout ratio
图表选择无效	Invalid chart selection
图表布局设置无效	Invalid chart layout settings
图表窗口设置无效	Invalid chart window settings
图表设置无法读取，已使用默认周期和图例。	Could not read chart settings. Default intervals and legend settings are in use.
绘图布局标识已用尽	No drawing layout IDs are available
图表设置保存失败，请检查存储后重试。	Could not save chart settings. Check storage and try again.
Range K 暂不支持 RTH，请先切换时间周期。	Range charts use electronic hours. Switch to a time interval to select RTH.
层级	Layer
置于底层	Send to back
置于顶层	Bring to front
对象树	Object tree
绘图 · {0}	Drawings · {0}
当前品种没有绘图	No drawings for this symbol
显示	Show
隐藏	Hide
解锁	Unlock
锁定	Lock
删除	Delete
指标 · {0}	Indicators · {0}
图表模板	Chart templates
保存指标和价格轴设置，不包含订单、账户或绘图。	Save indicators and price axis settings. Orders, accounts and drawings are excluded.
模板名称	Template name
保存或覆盖同名模板	Save or replace a template with this name
应用	Apply
图表设置	Chart settings
反转价格轴	Invert price scale
价格轴在左侧	Price scale on left
仅缩放价格图表	Scale price chart only
显示历史交易	Show historical trades
自动适应屏幕	Auto-fit
指标设置	Indicator settings
展开指标列表	Expand indicator list
收起指标列表	Collapse indicator list
收起 {0} 操作	Collapse {0} actions
显示 {0} 操作	Show {0} actions
周期限制	Interval restricted
操作可见	Actions visible
操作已收起	Actions collapsed
显示 {0}	Show {0}
隐藏 {0}	Hide {0}
{0} 设置	{0} settings
删除 {0}	Remove {0}
回放 ·	Replay ·
图层	Layers
已显示	Visible
选择品种	Select symbol
筛选自选品种	Filter watchlist
自选中没有该品种，请在行情页添加	This symbol is missing from your watchlist. Add it in Market Watch.
当前品种	Current symbol
选择图表周期	Select chart interval
时间	Time
秒	Seconds
分钟	Minutes
小时	Hours
天	Days
取消收藏 {0}	Remove {0} from favorites
收藏 {0}	Favorite {0}
添加自定义周期	Add custom interval
数量	Quantity
添加	Add
放大图表	Zoom in
缩小图表	Zoom out
较早	Older
较新	Newer
重置视图	Reset view
已锁定：滚轮前后移动图表，点按解锁	Chart locked. Scroll to pan. Click to unlock.
锁定图表：滚轮改为前后移动	Lock chart. Scroll to pan.
已锁定	Locked
未锁定	Unlocked
北京时间	Beijing time
行情已连接	Market data connected
行情未连接	Market data disconnected
展开图例	Expand legend
收起图例	Collapse legend
低	L
开	O
收	C
高	H
量	Vol
交易日	Trading day
多日周期暂不支持常规时段，请切换电子交易时间或日线。	Multi-day intervals are unavailable in regular hours. Use electronic hours or a daily interval.
该品种暂无常规时段模板，请切换电子交易时间。	There is no regular-session schedule for this symbol. Use electronic hours.
该周期暂不支持常规时段，请切换电子交易时间。	This interval is unavailable in regular hours. Switch to electronic hours.
常规时段历史尚未完整加载，请稍候或切换电子交易时间。	Regular-session history is still loading. Wait or switch to electronic hours.
图表类型：{0}	Chart style: {0}
已选择	Selected
{0}年{1}月	{0}-{1}
合约换月	Contract rollover
日期	Date
来自合约	From contract
到达合约	To contract
合约换月 {0}，{1}至{2}	Contract rollover {0}, {1} to {2}
· 打开下单栏填写 SL	· Opens order panel for SL
· 开仓自动附加 {0}	· Entry attaches {0}
一键推保本	Move to breakeven
重置图表视图	Reset chart view
在 {0} 画水平线	Draw horizontal line at {0}
止损限价单（当前接口不支持）	Stop-limit order unavailable from this broker
以 {0} 打开下单面板	Open order panel at {0}
移除 {0} 个指标	Remove {0} indicators
移除 {0} 个绘图	Remove {0} drawings
锁定价格与 K 线比例	Lock price-to-bar ratio
对数	Logarithmic
常规	Regular
指数化为 100	Indexed to 100
百分比	Percent
价格轴移到右侧	Move scale to right
价格轴移到左侧	Move scale to left
标签与线条  ›	Labels and lines  ›
+ 价格操作按钮	Price action button
‹  返回	‹  Back
最新价格标签	Last price label
K 线倒计时	Bar countdown
最新价格线	Last price line
卖价线	Ask line
Range 行情诊断	Range data diagnostics
添加自定义 Range	Add custom Range
Range · 最小价格跳动	Range · Ticks
请先在图表周期菜单选择一个 Range 参数。	Select a Range interval in the chart menu first.
{0} → {1} · {2}r · 标签数 {3}	{0} → {1} · {2}r · {3} tabs
待匹配	Awaiting match
等待订阅	Awaiting subscription
已确认	Confirmed
未确认	Unconfirmed
订阅 {0} · 历史 {1} · 实时更新 {2} · 未识别包 {3}	Subscription {0} · History {1} · Live updates {2} · Unknown packets {3}
读取中	Loading
请求 UTC {0}	Requested UTC {0}
最近更新 UTC {0}	Last updated UTC {0}
复制结果	Copy results
重试	Retry
收盘 {0}	Close {0}
收盘	Close
（另有 {0} 个 Pine 脚本错误）	({0} more Pine errors)
点击图表设置 {0}	Click chart to set {0}
Pine 日志	Pine logs
部分 K 线没有成交量，按默认宽度显示	Candles without volume use the default width
平均 K 线为合成价格 · 指标和交易使用原始行情	Heikin Ashi uses synthetic prices. Indicators and trading use source prices.
此图表的 Pine 指标需要时间周期	Pine indicators on this chart require a time interval
开 {0}    高 {1}\n低 {2}    收 {3}	O {0}    H {1}\nL {2}    C {3}
量 {0}	Vol {0}
等待交易商提供历史 K 线。	Waiting for historical candles from the broker.
{0} 距离收线 {1}	{0} · Bar closes in {1}
暂无行情	No market data
{0}K线。双指张合缩放，双指移动平移；拖动图表平移；	{0} candles. Pinch to zoom and drag to pan.
上下滑动右侧价格轴缩放价格，左右滑动底部时间轴缩放时间。拖动指标窗口上沿调整高度。订单线可拖动预览，线上按钮可平仓或撤单，右键或长按打开同样的操作，从 TP、SL 按钮拖动到目标价设置止盈止损。在空白处点右键或长按可选择订单并打开下单栏。	Swipe the right price scale to zoom prices and the time axis to zoom time. Drag the top of an indicator pane to resize it. Drag order lines to preview changes. Use line buttons, right-click or long-press to close positions or cancel orders. Drag TP or SL to a price to set protection. Right-click or long-press the plot to open the order panel.
图表已锁定，滚轮前后移动图表；	The chart is locked. Scroll to pan.
滚轮缩放时间，在右侧价格轴上滚动缩放价格；	Scroll to zoom time. Scroll on the right scale to zoom prices.
图表获得焦点后按 {0} 或 {1} 打开下单栏填写止损价。	Focus the chart and press {0} or {1} to open the order panel for a stop price.
已开启键盘下单：图表获得焦点后按 {0} 市价买入，按 {1} 市价卖出。	Keyboard trading is enabled. Focus the chart and press {0} to buy at market or {1} to sell at market.
实时报价	Live quote
最后报价	Last quote
暂无 Bid/Ask 报价。	No bid or ask quote.
水印 {0}。	Watermark {0}.
双击主图或副图放大，再次双击还原。	Double-click the main chart or an indicator pane to maximize or restore it.
订单大小	Order size
关闭数量编辑	Close quantity editor
数量（{0}）	Quantity ({0})
请输入大于零且符合合约步长的数量	Enter a positive quantity that matches the contract's increment
价格轴设置	Price scale settings
还原图表面板	Restore chart panes
买卖配对	Buy/sell pair
毛	Gross
选中历史  #{0} · {1} {2} {3} · {4} USD · {5}	Selected trade #{0} · {1} {2} {3} · {4} USD · {5}
（费用未知）	(fees unknown)
选中成交 #{0} · {1} {2} · {3} {4} {5} · {6}	Selected fill #{0} · {1} {2} · {3} {4} {5} · {6}
当前时段	Current session
Range K 交易时段	Range chart session
确定	OK
单图	Single chart
双图 · 左右	Two charts · Side by side
双图 · 上下	Two charts · Stacked
三图 · 三列	Three charts · Columns
三图 · 三行	Three charts · Rows
三图 · 左大右二	Three charts · Large left
三图 · 左二右大	Three charts · Large right
三图 · 上二下大	Three charts · Large bottom
三图 · 上大下二	Three charts · Large top
四图 · 两列两行	Four charts · Grid
四图 · 四行	Four charts · Rows
四图 · 四列	Four charts · Columns
四图 · 左大右三	Four charts · Large left
四图 · 左三右大	Four charts · Large right
四图 · 上大下三	Four charts · Large top
四图 · 上三下大	Four charts · Large bottom
四图 · 末列两图	Four charts · Two in last column
四图 · 首列两图	Four charts · Two in first column
四图 · 首行两图	Four charts · Two in first row
五图 · 上大下四	Five charts · Large top
五图 · 五列	Five charts · Columns
五图 · 五行	Five charts · Rows
五图 · 左大右四	Five charts · Large left
五图 · 左四右大	Five charts · Large right
五图 · 上二下三	Five charts · Two above three
五图 · 上三下二	Five charts · Three above two
五图 · 上四下大	Five charts · Large bottom
五图 · 末列三图	Five charts · Three in last column
五图 · 首列三图	Five charts · Three in first column
六图 · 三列两行	Six charts · Three columns
六图 · 六列	Six charts · Columns
六图 · 六行	Six charts · Rows
六图 · 两列三行	Six charts · Two columns
六图 · 上二下四	Six charts · Two above four
六图 · 上四下二	Six charts · Four above two
七图 · 上四下三	Seven charts · Four above three
七图 · 七列	Seven charts · Columns
七图 · 左大右六	Seven charts · Large left
八图 · 四列两行	Eight charts · Four columns
八图 · 两列四行	Eight charts · Two columns
八图 · 八列	Eight charts · Columns
八图 · 八行	Eight charts · Rows
拖动调整图表大小	Drag to resize charts
布局	Layout
同步到当前布局	Sync in this layout
商品代码	Symbol
周期	Interval
十字线	Crosshair
日期范围	Date range
地区时区（按当地规则）	Regional time zones
整数 UTC 时区	Fixed UTC offsets
时区保存失败，请重试。	Could not save time zone. Try again.
关盘	Market closed
开盘	Market open
未连接	Offline
等待行情	Awaiting market data
行情延迟	Delayed data
市场状态：{0}	Market status: {0}
搜索超时，请重试	Search timed out. Try again.
搜索失败，请检查连接与授权	Search failed. Check your connection and permissions.
连续合约	Continuous futures
收起行情面板	Collapse watchlist
添加交易品种	Add symbol
编辑自选	Edit watchlist
完成编辑	Done editing
更新连续合约	Update continuous contracts
更新连续合约失败，请检查行情连接	Could not update continuous contracts. Check market data connection.
搜索：ES / @ES / ES1!	Search: ES / @ES / ES1!
清空搜索	Clear search
连接已断开 · 仅显示已加载品种	Disconnected · Showing loaded symbols only
未找到品种	No symbols found
正在查找合约…	Finding contracts…
输入代码搜索服务器。	Enter a symbol to search the broker.
已添加 {0}	Added {0}
添加 {0}	Add {0}
暂无自选品种	Empty watchlist
添加品种后在这里查看实时买卖价。	Add symbols to see live bid and ask prices here.
{0} · 等待合约加载	{0} · Waiting for contract
品种	Symbol
Bid 卖出	Bid (Sell)
Ask 买入	Ask (Buy)
连续 · {0}	Continuous · {0}
· 手动绑定	· Manual mapping
手动绑定	Manual mapping
· 核实中	· Verifying
正在核实主力	Verifying active contract
收盘价匹配	Close price match
· 待确认	· Pending
多	Long
空	Short
挂	Working
待	Pending
打开 {0} 图表	Open {0} chart
手动绑定到期合约	Map to a dated contract
涨跌 {0}	Change {0}
当日涨跌幅 {0}，按最新成交与券商结算价计算	Daily change {0}, based on the last trade and broker settlement price
等待报价	Awaiting quotes
点差 {0} tick	Spread {0} ticks
暂无报价	No quote
自建连续原价	Native continuous · Unadjusted
自建连续 B-ADJ	Native continuous · B-ADJ
月份待确认	Contract unverified
日成交量换月 · Demo 已启用	Daily volume rollover · Demo enabled
日成交量换月 · 行情分析	Daily volume rollover · Chart data
下一月份待核实	Next contract unverified
正在核验	Verifying
重新核验参考价	Recheck reference prices
换月参考价暂不可用	Rollover reference prices are unavailable
{0} 已核验 · Δ {1}	{0} verified · Δ {1}
无法核实该换月的两条参考价，请检查历史行情权限	Could not verify both rollover reference prices. Check historical data permissions.
移除 {0}	Remove {0}
"""

private val ordersMessages = """
周期必须在 1 秒到 {0} 天之间	Interval must be between 1 second and {0} days
{0}天	{0}d
{0}小时	{0}h
{0}秒	{0}s
{0}分钟	{0}m
手	lots
主力待确认	Active contract unverified
期货	Futures
期货合约	Futures contract
Tradovate Live · 真实账户	Tradovate Live · Real account
Rithmic Live · 真实账户	Rithmic Live · Real account
Hyperprop · 账户	Hyperprop · Account
入场价	Entry price
{0}单	{0} order
当前 Ask	Current ask
当前 Bid	Current bid
当前 {0}	Current {0}
{0}仓位	{0} position
低于	below
止损价须{0}止盈价	The stop-loss price must be {0} the take-profit price
高于	above
买入	Buy
卖出	Sell
止损/止盈须大于零并符合最小变动单位	SL and TP prices must be positive and match the tick size
{0}的{1}须{2}{3} {4}	{1} for the {0} must be {2} the {3} of {4}
止损	Stop loss
止盈	Take profit
绘图手数按合约步长向下取整。提交时会重新校验报价、账户状态和订单风控。	Quantity from the drawing is rounded down to the contract's increment. The quote, account and risk limits are checked on submission.
提交时按最新报价复核风险，必要时减少手数。	Risk is rechecked at the latest quote and quantity may be reduced on submission.
提交时按最新报价重算自动止损止盈，实际成交价可能与预估不同。	Automatic SL and TP are recalculated at the latest quote. Actual fill prices may differ.
减仓单不附加子账户止损止盈。	Reduce-only orders omit subaccount SL and TP.
减仓单按输入的数量提交，不按风险计算手数。	Reduce-only orders use the entered quantity.
提交时会按最新报价和账户状态重新校验。	The latest quote and account status are checked on submission.
提交时会按最新报价和账户状态重新校验，实际成交价可能与预估不同。	The latest quote and account status are checked on submission. Actual fill prices may differ.
请核对订单信息	Review order details
关闭下单确认	Close order confirmation
交易账户	Trading account
委托价格	Order price
确认{0}	Confirm {0}
此连接未提供盘口	This connection provides no market depth
等待主力合约确认	Awaiting active contract verification
等待盘口订阅	Awaiting depth subscription
关闭 DOM	Close DOM
实时盘口 · 只读	Live market depth · Read-only
等待盘口数据	Awaiting market depth
我的买	My buys
买量	Bid size
价格	Price
卖量	Ask size
我的卖	My sells
暂无可用深度，请检查连接及 Level 2 行情权限	No depth data. Check connection and Level 2 permissions.
深度数量为张 · 仅供查看	Depth size in contracts · Read-only
关闭悬浮下单窗	Close floating order panel
持仓 {0} · 浮动{1}	Positions {0} · Open P&L {1}
（估算）	(estimated)
今日已实现盈亏 · 券商	Realized P&L today · Broker
今日盈亏 · 券商	P&L today · Broker
继续下单	Continue order
已最小化	Minimized
展开下单面板	Expand order panel
最小化下单面板	Minimize order panel
关闭并放弃本次下单	Close and discard this order
检查并下单	Review and place order
立即下单	Place order now
可下单数量未知	Order limit unavailable
当前最多 {0} {1}	Current limit: {0} {1}
刷新	Refresh
计算中…	Calculating…
下单数量滑动条	Order quantity slider
步长 {0}	Step {0}
正在切换订单流订阅…	Switching order flow subscription…
实时	Live
等待数据	Waiting for data
关闭订单流	Close order flow
滚动窗口 · 最近 {0} 笔（上限 20,000）	Rolling window · Last {0} trades (max. 20,000)
本次订阅 · {0} 笔（上限 20,000）	This subscription · {0} trades (max. 20,000)
分布	Profile
足迹	Footprint
逐笔	Time & sales
主力合约待确认	Active contract unverified
等待服务器解析可执行合约。	Waiting for the server to resolve the contract.
此连接未提供订单流	This connection provides no order flow
请切换至已连接的 Rithmic 合约。	Switch to a connected Rithmic contract.
订单流已断开，等待重新订阅	Order flow disconnected. Waiting to subscribe again.
每档 tick	Ticks per level
从打开订单流后开始采集；不使用 K 线还原逐笔。	Trade collection starts when order flow opens and uses live trades.
等待实时逐笔成交	Awaiting live trades
{0} {1}/20,000 笔 ·	{0} {1}/20,000 trades ·
本次订阅	This subscription
滚动窗口	Rolling window
{0}无历史回补 · 数量为张 · 未知方向不计入 Delta	{0}Live feed only · Size in contracts · Unknown aggressors excluded from Delta
起点 {0} UTC ·	From {0} UTC ·
总量	Total volume
主动买	Aggressive buys
主动卖	Aggressive sells
未知	Unknown
Bid 卖 × Ask 买 · 蓝底为 POC · 最近 12 根	Bid sells × Ask buys · POC in blue · Last 12 bars
价值区域 70%	70% value area
价档成交量 · 主动卖 / 主动买 / 未知	Volume by level · Sell / Buy / Unknown
卖 {0}，买 {1}，未知 {2}	Sell {0}, Buy {1}, Unknown {2}
CVD {0} · 从保留窗口起点累计	CVD {0} · Cumulative from the start of the retained window
累计 Delta {0}；各柱为对应时间段 Delta，曲线为 CVD。	Cumulative Delta {0}. Bars show interval Delta. The line shows CVD.
蓝线 CVD · 柱 Delta · UTC	Blue line: CVD · Bars: Delta · UTC
时间 UTC	Time (UTC)
最小成交量（张）	Minimum size (contracts)
恢复逐笔显示	Resume tape
暂停逐笔显示	Pause tape
显示已暂停，后台继续采集 · 筛选后最近 1,000 笔	Display paused. Collection continues · Last 1,000 filtered trades
筛选后最近 1,000 笔 · 新成交在上方	Last 1,000 filtered trades · Newest first
方向	Side
张	contracts
筛选后没有成交	No trades match the filter
调整最小成交量，或等待新的逐笔。	Change the minimum size or wait for new trades.
买	Buy
卖	Sell
DOM · 按价格汇总的挂单量 · 只读	DOM · Working size by price · Read-only
仅买一 / 卖一 · 尚无多档深度	Top of book only
等待服务器深度；多档数据需要相应 Level 2 权限。	Awaiting depth from the server. Full depth requires Level 2 permissions.
买方挂单	Working bids
卖方挂单	Working asks
深度为空时不补造价格或挂单量。	The depth panel displays only reported prices and sizes.
已关盘	Market closed
请输入有效数量与价格	Enter a valid quantity and price
图表 / 指标 {0} · 下单 / 报价 {1}	Chart / Indicator {0} · Order / Quote {1}
减仓数量	Quantity to reduce
突破触发价	Breakout trigger
限价	Limit
减仓单 · 最多 {0} {1}，按输入数量下单，不附加止损	Reduce only · Up to {0} {1}. Uses the entered quantity with no attached stop.
止损价 SL（可在图表拖动）	Stop-loss price (drag on chart)
· 受{0}限制	· Limited by {0}
自动手数 {0} · 风险 {1} {2}	Risk-based size {0} · Risk {1} {2}
减仓单 · 不附加子账户止损止盈	Reduce only · No attached subaccount SL or TP
子账户自动保护 · {0}	Subaccount protection · {0}
收起更多设置	Hide more settings
更多设置	More settings
设置参考 SL / TP	Set reference SL / TP
清除	Clear
预估与合约信息	Estimates and contract details
展开	Expand
收起	Collapse
可下单上限 / 步长	Order limit / increment
点差	Spread
收益 / 风险	Reward / risk
双边手续费	Round-trip fees
按当前报价估算，成交价可能变化。	Estimated at the current quote. Fill prices may vary.
限价是最高买入价或最低卖出价，不是突破触发价；若当前报价已满足限价，可能立即成交。	A limit sets the highest buy or lowest sell price. The order may execute immediately when the quote meets the limit.
按当前报价估算；挂单不预占保证金，触发时重新校验资金与止损/止盈。	Estimated at the current quote. Working orders do not reserve margin. Funds and SL/TP are rechecked when triggered.
处理中…	Processing…
检查并	Review
模拟	Simulation
减少数量	Decrease quantity
增加数量	Increase quantity
修改挂单止损 / 止盈	Edit order stop-loss / take-profit
入场 {0}	Entry {0}
新止损 SL（保留原价或修改）	New SL (keep or edit original price)
新止损 SL（留空移除）	New SL (leave blank to remove)
新止盈 TP（保留原价或修改）	New TP (keep or edit original price)
新止盈 TP（留空移除）	New TP (leave blank to remove)
盈亏按挂单入场价估算，新的止损/止盈在入场成交后生效。确认后由交易商校验并更新。	P&L is estimated at the working entry price. New SL and TP take effect after entry fills, subject to broker validation.
挂单已成交、已撤销或止损/止盈已更新，请取消后重新选择。	The order filled, was cancelled or its SL/TP changed. Cancel this edit and select it again.
单独修改订单	Edit this order
原价格 {0} · 原数量 {1} {2}	Original price {0} · Original quantity {1} {2}
· 已成交 {0}	· Filled {0}
新价格	New price
新数量（{0}）	New quantity ({0})
当前交易商在这里只能改价格，数量保持 {0} {1}。	This broker permits price changes only. Quantity stays at {0} {1}.
只改这一张单：同一仓位的其他止损、止盈和入场单不变，也不会因此重新配对。确认后按最新报价重新校验。	Only this order changes. Other entries and protection on the position are kept. The order is checked at the latest quote on submission.
订单已成交、已撤销或已更新，请取消后重新选择。	The order filled, was cancelled or changed. Cancel this edit and select it again.
请输入有效数量。	Enter a valid quantity.
反向	Reverse
交易商与账户	Broker and account
选择交易商	Select broker
返回图表	Back to chart
{0} 结算	{0} settlement
新建订单	New order
到图表调整	Adjust on chart
取消订单	Cancel order
{0} 交易日 ·	Trading day {0} ·
{0}快照 {1} UTC	{0}Snapshot {1} UTC
等待券商数据	Awaiting broker data
余额 USD	Balance (USD)
净值 USD	Equity (USD)
净值 USD（估算）	Estimated equity (USD)
浮动盈亏	Open P&L
浮动盈亏（估算）	Estimated open P&L
已用保证金	Margin used
可用保证金	Available margin
保证金比例	Margin ratio
今日已实现盈亏 USD（券商）	Realized P&L today (USD, broker)
今日盈亏 USD（券商）	P&L today (USD, broker)
净值 {0}	Equity ({0})
净值 {0}（估算）	Estimated equity ({0})
余额 {0}	Balance ({0})
今日已实现盈亏（券商）	Realized P&L today (broker)
今日盈亏（券商）	P&L today (broker)
回撤与风险	Drawdown and risk
合约规格暂不可用，目录恢复后才能操作。	Contract specifications are unavailable. Wait for the broker catalog.
暂无持仓	No open positions
选择品种，在订单面板检查当前环境和账户后提交。	Select a symbol and verify the environment and account before submitting.
止损/止盈	Stop-loss / Take-profit
入场 {0} · #{1}	Entry {0} · #{1}
暂无挂单	No working orders
选择限价或突破订单；资金会在触发时重新校验。	Choose a limit or breakout order. Funds are checked on trigger.
· 服务器委托	· Server order
· 未占用保证金	· No margin reserved
已成交 {0} {1}	Filled {0} {1}
单独改单	Edit this order
成交	Fills
券商同步的成交记录会显示在这里。	Fills synced by the broker appear here.
暂无成交	No fills
合约规格暂不可用	Contract specifications unavailable
平仓记录	Closed trades
完成配对后可在这里展开入场和出场明细。	Expand matched trades to view entries and exits.
暂无已配对交易	No matched trades
展开成交明细	Expand fill details
收起成交明细	Collapse fill details
毛 {0} USD	Gross {0} USD
费用未知，净盈亏待确认	Fees unknown. Net P&L pending.
同时间买卖配对	Same-time buy/sell pair
入场 · {0}	Entry · {0}
出场 · {0}	Exit · {0}
买卖成交时间相同，入场和出场顺序未知	The buy and sell filled at the same time, so their order is unknown
定位图表	Show on chart
单独修改{0} #{1}	Edit {0} #{1}
撤销{0} #{1}	Cancel {0} #{1}
"""

private val replayMessages = """
{0} {1} 第 {2}/{3} 段读取失败。	Could not load {0} {1}, segment {2}/{3}.
区间 {0} 至 {1}（结束时间不含）。	Range {0} to {1}, end excluded.
已完成 {0} 段。{1}	Completed {0} segments. {1}
无法读取回放缓存列表，请重试。	Could not read the replay cache list. Try again.
请输入大于 0 的根数，或留空使用券商可用范围。	Enter a positive candle limit or leave blank for broker coverage.
回放缓存上限未能完整应用，请重试。	The replay cache limit could not be applied in full. Try again.
无法完整删除该品种的回放缓存，请重试。	Could not clear this symbol's entire replay cache. Try again.
月份时间线已更新，请重新准备回放	Contract timeline updated. Prepare replay again.
月份行情来源已更新，请重新准备回放	Contract data source updated. Prepare replay again.
原始月份历史已修订，请重新准备回放	Dated history was revised. Prepare replay again.
历史数据日期范围无效	Invalid historical date range
自建连续合约的月份映射或原始数据不可用	Native continuous contract mapping or source data is unavailable
券商历史请求超时	Broker history request timed out
该品种的回放缓存已清理，请重新加载回放	This symbol's replay cache was cleared. Reload replay.
券商连续历史的拼接或复权规则未确认	The broker's continuous history or adjustment policy is unverified
正在准备历史数据…	Preparing historical data…
正在等待该品种的历史 K 线	Waiting for this symbol's historical candles
回放已换月，请重新确认实际月份	Replay rolled to a new contract. Verify the dated contract again.
该品种在当前回放时刻没有可成交的 K 线	No tradable candles for this symbol at the current replay time
请先播放或前进一步，再提交模拟订单	Play or step forward before submitting a simulated order
券商的 {0} 历史未覆盖当前回放时刻	Broker history for {0} does not cover the current replay time
自建连续回放以核实的原始分钟线作为撮合时钟	Native continuous replay matches orders on verified source minute bars
正在向券商获取 {0} 历史…	Loading {0} history from the broker…
下一批 1 分钟回放数据读取失败	Could not load the next batch of 1-minute replay data
正在读取更早的回放 K 线…	Loading older replay candles…
更早的回放 K 线读取失败	Could not load older replay candles
{0} 此时缺少该月份原始行情，无法计算模拟平仓价	Dated data for {0} is unavailable at this time. A simulated close price cannot be calculated.
每日软止损自动平仓	Daily soft-stop flatten
一致性自动平仓	Consistency-limit flatten
盈利目标自动平仓	Profit-target flatten
触及每日软止损：已自动平仓并撤销挂单，下一交易日前禁止开仓。	Daily soft stop reached. Positions were flattened and orders cancelled. Entries resume next trading day.
新交易日开始，已解除每日软止损限制。	New trading day. Daily soft-stop restrictions lifted.
达到今日一致性盈利上限：已自动平仓并撤销挂单，下一交易日恢复开仓。	Today's consistency limit was reached. Positions were flattened and orders cancelled. Entries resume next trading day.
新交易日开始，已解除一致性开仓限制。	New trading day. Consistency entry restrictions lifted.
触及最大总亏损，考核失败。	Maximum total loss exceeded. Evaluation failed.
触及最大日亏损，考核失败。	Maximum daily loss exceeded. Evaluation failed.
禁止过夜：没有可用的平仓 K 线	Overnight positions prohibited. No candle is available for a simulated close.
禁止过夜自动平仓	Flatten before overnight cutoff
禁止过夜：已按截止前最后一根可用 K 线收盘价平仓，并撤销挂单。	Overnight positions prohibited. Positions closed at the last available candle close before cutoff and orders were cancelled.
当前回放数据不支持所选图表周期的步长	Replay data does not support this chart interval's step
{0} 已停止交易，持仓及挂单保留，等待可核实的到期结算	{0} stopped trading. Positions and orders remain pending verified expiration settlement.
回放撮合失败	Replay matching failed
已触及模拟回撤限额，不能新开仓	Simulated drawdown limit reached. New positions are blocked.
已达到盈利目标，不能新开仓	Profit target reached. New positions are blocked.
已触及每日软止损，下一交易日前禁止开仓	Daily soft stop reached. Entries are blocked until the next trading day.
已达到今日一致性盈利上限，下一交易日前禁止开仓	Today's consistency limit was reached. Entries are blocked until the next trading day.
当前处于禁止过夜限制时段	Entries are blocked during the overnight restriction
请输入挂单价格	Enter a working order price
无法模拟下单	Could not place the simulated order
请输入有效数量	Enter a valid quantity
请输入有效止损价	Enter a valid stop-loss price
请输入有效止盈价	Enter a valid take-profit price
模拟挂单不存在	The simulated order was not found
模拟挂单修改无效	Invalid simulated order change
模拟订单无效	Invalid simulated order
请先播放到该品种有 K 线的时刻	Play until candles are available for this symbol
无法从绘图创建模拟挂单	Could not create a simulated order from the drawing
手动平仓	Manual close
挂单价格无效	Invalid working order price
模拟仓位或止损/止盈已更新，请重新选择	The simulated position or its SL/TP changed. Select it again.
失败	Failed
已达成	Passed
进行中	In progress
回放记录保存失败：{0}	Could not save replay session: {0}
请检查存储	Check storage
重新开始回放平仓	Close positions and restart replay
已结束	Ended
处理回放记录失败	Could not process replay history
{0}分	{0}m
拖动回放控制栏	Drag replay controls
重新开始	Restart
播放	Play
暂停	Pause
前进一步	Step forward
每1秒更新{0}次	{0} updates per second
约每{0}秒更新1次	One update every {0} sec
当前速度	Playback speed
· 不可用	· Unavailable
当前更新周期	Step interval
自动选择周期	Automatic interval
展开回放控制栏	Expand replay controls
收起回放控制栏	Collapse replay controls
停靠回放控制栏	Dock replay controls
浮动回放控制栏	Float replay controls
历史回放	Historical replay
历史回放 · 本地模拟	Historical replay · Local simulation
{0} · 图表 {1} · 推进 {2}	{0} · Chart {1} · Step {2}
回放时区	Replay time zone
回放时区保存失败，请重试	Could not save replay time zone. Try again.
关闭回放	Close replay
该品种的回放使用 1 分钟历史，请选择可用的图表周期	Replay for this symbol uses 1-minute history. Select a supported interval.
多日周期暂不支持常规时段	Regular hours are unavailable on multi-day intervals
历史订单	Historical orders
日线回放数据读取失败	Could not load daily replay data
跨品种回放需要已选品种及可由回放原始周期合成的日内周期	Cross-symbol replay needs a selected symbol and an intraday interval supported by the replay source.
回放日线读取失败	Could not load daily replay candles
所请求品种在当前回放时间没有可用 K 线	No candles for this symbol at the current replay time
低周期历史读取失败	Could not load lower-interval history
当前回放无法向券商读取更低周期历史	This replay cannot request lower-interval history from the broker
券商未返回该低周期历史数据	The broker returned no history for that lower interval
回放无法读取跨周期日线历史	Replay cannot load daily history for cross-interval requests
回放当前日线缺少开盘前数据，请先向左加载历史	Today's replay candle lacks data from the open. Scroll left to load history.
无法计算回放跨周期数据	Could not calculate cross-interval replay data
回放数据周期不能生成所请求的跨周期 K 线	The replay source cannot build candles at the requested interval
回放时点缺少复权依据，较早区段暂不可见	Adjustment data is missing at this replay time. Older sections are hidden.
回放 {0} {1}	Replay {0} {1}
正在读取 {0} 历史…	Loading {0} history…
当前回放时刻没有已完成的 {0} 历史	No completed {0} candles at this replay time
点击播放或前进一步显示首根 K 线	Play or step forward to display the first candle
日线历史 · 仅显示已完成 K 线	Daily history · Completed candles only
本次回放	Current replay
回放模拟账户	Replay simulation account
模拟挂单	Simulated working orders
旧月份持仓	Previous-contract positions
回放分析	Replay analytics
查看本次回放或选择已保存的记录。	View this replay or choose a saved session.
查看本次回放分析	Open current replay analytics
读取本地记录失败：{0}	Could not read saved sessions: {0}
选择回放记录	Choose replay session
关闭下单面板	Close order panel
正在加载下一批 1 分钟 K 线…	Loading the next batch of 1-minute candles…
本交易日盈亏 · 交易口径	Trading day P&L · Trades
当日净值变化 · 风控口径	Daily equity change · Risk
模拟余额 · {0}	Simulated balance · {0}
净值 · {0}	Equity · {0}
已实现盈亏	Realized P&L
回撤线 · {0}	Drawdown threshold · {0}
日终	End of day
浮动	Trailing
静态	Static
· 已触及	· Reached
最大日亏损 · {0}	Daily loss limit · {0}
无止损	No stop
硬止损	Hard stop
软止损	Soft stop
· 已达成	· Achieved
盈利目标	Profit target
一致性 · {0}%	Consistency · {0}%
每日 {0}{1}	Daily limit {0}{1}
允许	Allowed
持仓过夜	Overnight positions
禁止 · {0} 芝加哥	Prohibited · {0} Chicago
交易统计	Trade statistics
成交 {0} 笔 · 胜 {1} · 负 {2}	{0} trades · {1} wins · {2} losses
暂无已保存的回放记录	No saved replay sessions
临时记录将在关闭回放后清除	Temporary sessions are cleared when replay closes
{0} · {1} 笔	{0} · {1} trades
临时 ·	Temporary ·
删除回放记录	Delete replay session
删除回放记录？	Delete replay session?
将删除 {0} 的这条回放记录及其已平仓交易，删除后无法恢复。	This permanently deletes the {0} replay session and its closed trades.
这是当前回放的记录；删除后本次回放将不再自动保存，可在考核结束时选择保存。	This session will stop saving automatically. You can still save it at the end of the evaluation.
删除失败：{0}	Delete failed: {0}
保存备注失败：{0}	Could not save the note: {0}
按当前回放价格平仓？	Close the position at the current replay price?
撤销此模拟挂单？	Cancel this simulated working order?
确认	Confirm
确认模拟订单	Confirm simulated order
市价	Market
数量 {0} {1}	Quantity {0} {1}
价格 {0}	Price {0}
止损 {0} · 止盈 {1}	Stop {0} · Target {1}
切换回放品种？	Switch replay symbol?
切换品种会结束当前回放，模拟仓位和挂单将清除；已保存的平仓记录可用于分析。	Switching symbols ends the current replay and clears simulated positions and orders. Saved closed trades remain available for analysis.
切换品种	Switch symbol
重新开始回放？	Restart replay?
重新开始会回到原先选择的开始日期。本次模拟持仓将按回放价平仓，所有模拟挂单将撤销。	Replay returns to the original start date. Simulated positions close at replay prices and working orders are cancelled.
继续	Continue
是否保存本次回放？	Save this replay?
返回回放起点？	Return to replay start?
保存并重新开始	Save and restart
不保存并重新开始	Restart without saving
关闭回放？	Close replay?
本次模拟仓位和挂单将清除；临时回放记录将随回放界面关闭而删除，已保存的记录仍可用于分析。	Simulated positions and orders are cleared. Temporary sessions are removed when replay closes. Saved sessions remain available for analysis.
本次模拟仓位和挂单将清除；已保存的平仓记录可用于分析。	Simulated positions and orders are cleared. Saved closed trades remain available for analysis.
恭喜达成盈利目标！	Profit target reached!
本次回放已自动平仓并撤销挂单。	This replay automatically flattened positions and cancelled working orders.
盈利目标 {0} {1}	Profit target {0} {1}
失败：	Failed:
本次回放已保存，可查看分析或重新开始。	Replay saved. You can view analytics or restart.
保存本次回放	Save this replay
本次回放仅临时保留，可查看分析或重新开始；关闭回放后清除。	Replay is kept temporarily for analysis or restart. Closing replay clears the temporary session.
回放记录删除失败：{0}	Could not delete replay session: {0}
不保存本次回放	Discard this replay
回放考核失败	Replay evaluation failed
账户触及最大总亏损。	The account reached the maximum total loss.
账户触及最大日亏损。	The account reached the maximum daily loss.
重新开始前将平仓并撤销剩余挂单。	Restarting closes positions and cancels remaining working orders.
保存记录并重新开始	Save session and restart
{0} · {1} 笔已平仓交易	{0} · {1} closed trades
{0} — {1} · 芝加哥时间	{0} — {1} · Chicago time
账户净值 · {0}	Account equity · {0}
回放备注	Replay notes
编辑	Edit
策略或复盘备注	Strategy or review notes
暂无备注	No notes
净值曲线	Equity curve
月度表现	Monthly results
星期表现	Results by weekday
分时段表现	Results by time of day
按平仓时间汇总 · 芝加哥时间	Grouped by exit time · Chicago time
一	Mon
三	Wed
二	Tue
五	Fri
交易频率	Trading frequency
各星期的已平仓交易笔数	Closed trades by weekday
总盈亏	Total P&L
胜率	Win rate
平均盈亏比	Average win / loss
月均盈亏	Average monthly P&L
周均盈亏	Average weekly P&L
日均盈亏	Average daily P&L
平均盈亏比 = 平均盈利 / 平均亏损绝对值；日、周、月均值按有平仓交易的自然日、周和月计算。曲线为回放采样净值，可能包含浮动盈亏。	Average win / loss divides the average win by the absolute average loss. Daily, weekly and monthly averages use calendar periods with closed trades. Sampled replay equity can include unrealized P&L.
交易记录 · {0} 笔	Trade history · {0} trades
暂无已平仓交易	No closed trades
平仓 {0} · {1} → {2} · {3}	Closed {0} · {1} → {2} · {3}
暂无数据	No data
暂无平仓交易	No closed trades
按平仓日汇总 · 芝加哥时间	Grouped by exit date · Chicago time
各星期	Weekdays
· {0} 次请求 · 单次最多 {1} 根	· {0} requests · Largest response {1} candles
· 本地 KXZ {0} 根	· {0} local KXZ candles
{0} 1m · 本次载入 {1} 根{2} · 回放缓存 {3} 根 · 券商返回 {4} 根{5}	{0} 1m · Loaded {1} candles{2} · Cache {3} · Broker {4}{5}
请输入有效的初始资金	Enter a valid starting balance
请输入有效的最大总亏损	Enter a valid maximum total loss
请输入有效的盈利目标	Enter a valid profit target
请输入有效的平仓时间	Enter a valid closing time
请输入有效的最大日亏损	Enter a valid maximum daily loss
创建回放	Set up replay
设置模拟账户、连续合约和历史日期	Choose a simulated account, continuous contracts and historical dates
账户资金	Starting balance
自定义	Custom
自定义资金（美元）	Custom balance (USD)
已选 {0} 个：{1}	{0} selected: {1}
选择连续合约	Select continuous contracts
展开资产	Expand symbols
收起资产	Collapse symbols
搜索连续合约	Search continuous futures
合约搜索失败	Contract search failed
查询	Search
回放日期	Replay dates
随机开始	Random start
开始日期	Start date
结束日期（含当天）	End date (inclusive)
开始时间	Start time
{0} 缺少已验证的 1 分钟行情起始日期，请检查券商目录或本地回放数据。	No verified start for {0} 1-minute history. Check broker coverage or local data.
最早可选 {0}	Earliest available: {0}
正在读取历史起始日期…	Reading historical start date…
当前日期早于所选品种的 KXZ 历史。	This date is earlier than the selected symbols' KXZ history.
考核规则（美元）	Evaluation rules (USD)
一致性	Consistency
最大日亏损	Maximum daily loss
最大总亏损	Maximum total loss
日亏损规则	Daily loss rule
回撤类型	Drawdown type
日终追踪	End-of-day trailing
浮动追踪	Intraday trailing
允许持仓过夜	Allow overnight positions
可以跨交易日持仓	Positions can carry into the next trading day
截止时间自动平仓并撤单	Flatten and cancel working orders at cutoff
优先读取回放缓存	Prefer replay cache
本地历史包优先，缺失区间可复用券商补齐缓存	Use local history first and cached broker data for gaps
每日平仓时间（芝加哥）	Daily flatten time (Chicago)
取消加载	Cancel loading
开始日期或时间无效，请检查日期顺序和所选时区的夏令时切换	Invalid start date or time. Check the date order and daylight saving transition for the selected time zone.
请选择 {0} 至 {1} 的回放日期	Choose a replay date from {0} to {1}
所选开始时间之后没有已收线的 1 分钟数据	No completed 1-minute data after the selected start time
正在读取本地历史 {0} · 1m	Loading local {0} history · 1m
正在补充 {0} · 1m · {1}/{2} 段	Filling {0} history · 1m · Segment {1}/{2}
{0} 在所选时段内没有已收线的 1 分钟数据	No completed 1-minute data for {0} in the selected range
{0} 缺少经验证的月份时间线	Verified contract timeline is unavailable for {0}
历史数据读取失败	Could not load historical data
开始回放	Start replay
正在加载…	Loading…
选择日期	Select date
上个月	Previous month
下个月	Next month
"""

private val accountMessages = """
账户别名无法读取，已显示券商的原名。	Could not load account aliases. Broker names are shown.
别名最多 {0} 个字。	An alias can have up to {0} characters.
账户别名保存失败，别名未变更。	Could not save the alias. The previous name still applies.
金额止损止盈需要有效手数和合约每跳价值	Amount-based SL/TP needs a valid quantity and tick value
入场价不符合最小变动单位	Entry price must match the tick size
利润金额对应的价格低于最小止盈距离	The profit amount sets a price inside the minimum target distance
风险金额不足以覆盖该手数的最小止损距离	The risk amount cannot cover the minimum stop distance for this quantity
金额止损止盈超出有效价格范围	Amount-based SL/TP is outside the valid price range
需要有效入场价或报价	A valid entry price or quote is required
请先在设置中填写风险计算手数的单笔最大数量	Set a per-order maximum for risk-based sizing in Settings
合约每跳价值或手数步长无效	Invalid contract tick value or quantity increment
入场价和止损价须符合最小变动单位	Entry and stop prices must match the tick size
买入止损价须低于入场价	A buy stop-loss must be below the entry
卖出止损价须高于入场价	A sell stop-loss must be above the entry
止损距离小于合约允许的最小距离	The stop is closer than the contract's minimum distance
单笔最大数量	Per-order maximum
子账户最大持仓	Subaccount position limit
可下单上限	Order limit
合约最大手数	Contract quantity limit
受{0}限制，可下数量不足最小手数	{0} reduces the available quantity below the minimum
风险金额不足以下最小手数，请调整风险金额或止损价	Risk amount is too low for the minimum quantity. Adjust risk or stop price.
无法复核金额止损止盈的入场价	Could not verify the entry price for amount-based SL/TP
当前预估风险超过子账户设置，请重新检查订单	Estimated risk exceeds the subaccount limit. Review the order.
该子账户的订单必须带止损	This subaccount requires a stop loss on each order
当前预估亏损超出子账户风险设置，请重新检查订单	Estimated loss exceeds the subaccount risk setting. Review the order.
该子账户的订单必须带止盈	This subaccount requires a take profit on each order
当前预估利润低于子账户设置，请重新检查订单	Estimated profit is below the subaccount setting. Review the order.
无法复核子账户止损止盈	Could not verify the subaccount SL/TP
该子账户设有风险金额，止损不能移除	A stop loss is required by this subaccount's risk amount
修改后的预估亏损超出子账户风险设置；可以收紧止损或减少数量	Estimated loss would exceed the subaccount limit. Tighten the stop or reduce quantity.
该子账户设有利润金额，止盈不能移除	A take profit is required by this subaccount's profit amount
修改后的预估利润低于子账户设置；止盈只能设得更远	Estimated profit would fall below the subaccount setting. Move the target farther away.
合约与子账户币种不同，无法换算金额止损止盈	Amount-based SL/TP requires matching contract and subaccount currencies
等待执行撤单和平仓	Waiting to cancel orders and flatten positions
平仓结果待核对，请检查券商持仓和挂单	Flatten result is unverified. Check positions and working orders at the broker.
未确认全部撤单和平仓，请检查券商持仓和挂单	Some cancellations or closes are unconfirmed. Check positions and orders at the broker.
券商已确认无持仓、无挂单	The broker confirmed that positions and working orders are clear
锁定未能保存，请检查存储并手动核对持仓	Could not save the lock. Check storage and verify positions manually.
；仍可平仓、撤单、收紧止损或挂减仓单。	. You can still close positions, cancel orders, tighten stops or submit reduce-only orders.
；仍可平仓、撤单或收紧止损。	. You can still close positions, cancel orders or tighten stops.
当前交易商不提供当日盈亏和交易日，无法使用盈亏锁定	P&L locks require the broker to provide daily P&L and the trading date
无法读取风控设置，请检查本机存储。	Could not read risk settings. Check local storage.
风控设置已冻结，暂不能修改。	Risk settings are frozen.
请至少输入一项有效的盈亏额度。	Enter at least one valid P&L limit.
冻结设置前请先输入有效的亏损额度。	Enter a valid loss limit before freezing these settings.
等待券商交易日数据，暂不能冻结设置。	Waiting for the broker's trading date before freezing settings.
风控设置保存失败，请重试。	Could not save risk settings. Try again.
手数或品种代码不合法。	Invalid quantity or symbol.
交易限制保存失败，请重试。	Could not save trading limits. Try again.
请输入有效的金额；按风险计算手数还需要单笔最大数量。	Enter a valid amount. Risk-based sizing also needs a per-order maximum.
金额止损止盈保存失败，请重试。	Could not save amount-based SL/TP. Try again.
本机风控记录无法读取，已暂停开仓和改单。	Could not read local risk records. Entries and order changes are paused.
{0} 交易日已锁定 · {1}	Trading day {0} locked · {1}
达到亏损额度	Loss limit reached
达到盈利额度	Profit limit reached
等待券商当日盈亏数据，已暂停开仓和改单。	Waiting for broker daily P&L. Entries and order changes are paused.
合约规格尚未加载	Contract specifications are still loading
保护单加上其他已挂的减仓单会超过持仓：超出的部分是不带止损的开仓。请先撤销或减少其他减仓单。	This protective order and other reduce-only orders exceed the position. The excess would open an unprotected position. Cancel or reduce other orders first.
保护单数量不能超过持仓：超出的部分是不带止损的开仓。	Protection exceeds the position size. The excess would open an unprotected position.
无法读取订单风控设置，不能从仓位绘图创建挂单。	Could not read order risk settings. Orders from position drawings are unavailable.
当前子账户已启用订单风控，不能从多头或空头仓位绘图创建挂单。	Order risk controls are enabled. Orders from long or short position drawings are unavailable.
挂单已更新，请重新选择。	The working order changed. Select it again.
等待券商当日盈亏数据。	Waiting for broker daily P&L.
新交易日的解锁记录保存失败，请检查本机存储。	Could not save the new trading day's unlock record. Check local storage.
子账户已触发交易锁定。	This subaccount has triggered a trading lock.
该子账户正在批量撤单和平仓。	This subaccount is cancelling orders and flattening.
已有批量平仓正在处理，请核对账户。	A batch flatten is in progress. Check the account.
账户已断开、切换或为只读。	The account disconnected, changed, or is read-only.
别名未保存。	Alias was not saved.
原名：{0}	Original name: {0}
别名	Alias
只保存在本机，留空即恢复原名。	Saved on this device. Leave blank to restore the original name.
恢复原名	Restore original name
券商已同步记录 + 本机缓存（自 {0} 起，仅含本机运行并选中该子账户时同步到的记录）	Broker history plus this device's cache since {0}. The cache contains records synced while the app was running with this subaccount selected.
已加载平仓记录	Loaded closed trades
全部合约	All contracts
按所选时区的平仓自然日归类，非交易所结算日。分批平仓按券商返回的平仓记录计数。	Trades are grouped by calendar day at close in the selected time zone. Partial closes count as reported by the broker.
日历月份	Calendar month
全部已加载	All loaded
{0} 笔净盈亏待确认；以下盈亏、胜率和曲线仅包含 {1} 笔已知记录。	Net P&L is pending for {0} trades. The results and chart below use the remaining {1} known trades.
金额超出计算范围，未显示汇总。	Some amounts exceed calculation limits. Totals are unavailable.
净盈亏	Net P&L
已知部分净盈亏	Known net P&L
待确认	Pending
盈利因子	Profit factor
已实现最大回撤	Max realized drawdown
盈利 {0} · 亏损 {1} · 持平 {2} · 待确认 {3}	Wins {0} · Losses {1} · Breakeven {2} · Pending {3}
胜率 = 盈利笔数 / 已知盈亏笔数（含持平）；盈利因子 = 总盈利 / 总亏损绝对值。回撤仅按平仓净盈亏曲线计算，不含浮动盈亏。	Win rate includes breakeven trades in the denominator. Profit factor divides gross wins by absolute gross losses. Drawdown uses closed-trade net P&L.
已知部分盈亏表现	Known P&L performance
盈亏表现	P&L performance
累计	Cumulative
每日	Daily
每日盈亏日历	Daily P&L calendar
交易明细	Trade details
日历	Calendar
本月	This month
点击日期后，下方显示当日明细。周汇总仅包含当前月份。	Select a day to see its trades. Weekly summaries cover only the current month.
{0}，{1}，{2}笔	{0}, {1}, {2} trades
暂无已知盈亏	No known P&L
{0}笔	{0} trades
已知{0}笔	{0} known trades
· {0}笔待确认	· {0} pending
{0} {1} · {2}笔{3}	{0} {1} · {2} trades{3}
周已知部分	Known weekly P&L
周汇总	Weekly total
本月平仓记录	Closed trades this month
{0}{1} {2} · {3}笔 · 胜率 {4}	{0}{1} {2} · {3} trades · Win rate {4}
已知部分	Known
待确认（{0}/{1}笔已知）	Pending ({0}/{1} known)
暂无已加载平仓记录	No loaded closed trades
仅统计本地模拟平仓记录，不包含浮动盈亏。	Local simulation includes closed trades only.
数据范围受券商返回的历史记录限制；此处不推算缺失历史、不生成评分或交易建议。	Coverage depends on broker history. This page summarizes available trades.
暂无已知盈亏数据	No known P&L data
已知平仓累计盈亏曲线	Cumulative P&L for known closed trades
已知每日净盈亏柱状图	Daily net P&L for known trades
订单风控	Order risk controls
止损 {0} {1}	SL {0} {1}
止盈 {0} {1}	TP {0} {1}
本机风控记录无法读取	Could not read local risk records
自动计算手数 · 风险 {0} {1} ·	Risk-based sizing · Risk {0} {1} ·
单笔最多 {0} {1}	Up to {0} {1} per order
未填单笔最大数量，暂不能开仓	Set a per-order maximum to enable new positions
未启用	Disabled
下单时按金额设置止损止盈，或按风险金额计算手数。	Set amount-based SL/TP or size orders from a risk amount.
金额止损止盈	Amount-based SL/TP
风险计算手数	Risk-based sizing
单笔风险金额（{0}）	Risk per order ({0})
单笔最大数量（{0}）	Maximum order size ({0})
必填。止损离入场价越近，算出的手数越大；自动手数不会超过这个数量，也不会超过子账户最大持仓和服务器的可下单上限。	Required. A closer stop increases size. Size is capped by this limit, the subaccount position limit and the server's order limit.
下单时填写止损价 SL，手数按合约步长向下取整。风险金额留空可关闭此设置。	Enter a stop price when ordering. Size rounds down to the contract increment. Leave risk blank to disable.
减仓单按输入的数量下单，不按风险计算。	Reduce-only orders use the entered quantity.
风险按毛亏损估算，未计手续费与成交滑点。	Risk is estimated before fees and slippage.
按整笔订单的金额和手数计算止损止盈。止损向较小亏损取整，止盈向较大利润取整。	SL and TP use the amount and quantity for the whole order. Stops round toward smaller losses and targets toward larger profits.
风险金额（{0}）	Risk amount ({0})
利润金额（{0}）	Profit amount ({0})
减仓单不附加止损止盈。	Reduce-only orders omit SL and TP.
挂单提交后或市价单成交后可调整止损止盈，金额可超出初始设置。留空可关闭对应设置。	SL and TP can be edited after working-order submission or market fill, allowing amounts outside the initial settings. Leave a field blank to disable it.
金额按毛盈亏估算，未计手续费与成交滑点。	Amounts are estimated before fees and slippage.
阶梯 TDD	Step trailing drawdown (TDD)
阶梯 EOD	Step end-of-day drawdown (EOD)
固定	Fixed
其他规则	Other rules
追踪回撤	Trailing drawdown
{0} 已锁定	{0} locked
· 券商未上报爆号线	· Broker did not report a liquidation threshold
· 线 {0}	· Threshold {0}
行情中断	Data interrupted
行情实时	Live market data
券商实时	Live broker data
缓存快照	Cached snapshot
空仓 · 现金余额	Flat · Cash balance
券商快照	Broker snapshot
上限余额	Balance cap
亏损上限	Loss limit
最低余额	Minimum balance
阈值	Threshold
最大允许亏损 {0}%	Maximum permitted loss {0}%
。券商没有上报当前爆号线，可回撤额度和危险度未知	. The broker did not report the current liquidation threshold. Remaining drawdown and risk are unknown.
券商规则 {0}	Broker rule {0}
未取得券商的回撤规则	Could not obtain the broker's drawdown rule
券商当前值	Current broker value
券商最低余额	Broker minimum balance
上次收盘余额 {0}	Previous closing balance {0}
回撤额度 {0}	Drawdown allowance {0}
峰值余额 {0}	Peak balance {0}
爆号线 {0}：	Liquidation threshold {0}:
{0}。已锁定在上限	{0}. Locked at the cap.
{0}。券商没有给出回撤额度，无法计算危险度	{0}. Risk cannot be calculated without the broker's drawdown limit.
{0}。这条线由程序计算，亏损日后额度可能偏大	{0}. This is an app estimate and may overstate the allowance after a losing day.
{0}。EOD 的线在收盘后更新	{0}. The EOD threshold updates after the close.
爆号线 {0}：已锁定在上限（最高净值 {1}，追踪回撤 {2}）	Liquidation threshold {0}: Locked at the cap (peak equity {1}, trailing drawdown {2})
爆号线 {0}：最高净值 {1} − 追踪回撤 {2}	Liquidation threshold {0}: Peak equity {1} minus trailing drawdown {2}
危险度 {0}	Risk level {0}
可回撤额度	Remaining drawdown
可回撤额度（{0}）	Remaining drawdown ({0})
危险度	Risk level
危险度（{0}）	Risk level ({0})
未设置限制	No limits set
最大 {0} {1}	Max {0} {1}
禁用 {0} 个品种	{0} blocked symbols
手数与品种限制	Size and symbol limits
限制只在本应用生效。平仓、撤单和减仓单不受限制。	Limits apply within UniTrading. You can close positions, cancel orders or submit reduce-only orders.
限制只在本应用生效，仍可手动撤单和平仓。	Limits apply within UniTrading. You can manually cancel orders and flatten positions.
最大持仓（{0}，留空不限）	Maximum position ({0}, blank for no limit)
持仓、未成交开仓挂单和新单合计，多空不抵扣。	Includes positions, working entries and new orders. Long and short quantities are counted separately.
按每个品种的持仓加未成交开仓挂单可能形成的最大持仓合计。止损、止盈等减仓单不占额度。	Adds the largest possible position for each symbol, including open positions and working entries. Reduce-only orders such as SL/TP are excluded.
禁止交易品种（留空不限）	Blocked symbols (leave blank to allow all)
用逗号或换行分隔。MES 禁止 MES 连续合约及各月份合约，MESZ6 只禁该合约。	Separate symbols with commas or new lines. MES blocks the continuous and dated contracts. MESZ6 blocks only that contract.
平仓全部子账户？	Flatten all subaccounts?
平仓此子账户？	Flatten this subaccount?
没有可以处理的子账户。	No eligible subaccounts.
将处理以上 {0} 个子账户的全部持仓和未成交挂单，包括确认后在执行前进入券商快照的订单。	Includes all positions and working orders on these {0} subaccounts, including orders seen by the broker between confirmation and execution.
先撤会开仓、加仓或反手的挂单；止损、止盈等减仓单由应用保留到平仓确认后再撤。	The app cancels orders that open, add to or reverse positions first. It keeps protective and other reduce-only orders until flattening is confirmed.
Tradovate 的平仓请求本身也会撤掉该合约的挂单，平仓失败后请到券商核对止损。	Tradovate's flatten request also cancels working orders for the contract. Check stops at the broker if flattening fails.
以下 {0} 个子账户不处理：	{0} subaccounts will be skipped:
只读，跳过	Read-only · Skipped
未连接，跳过	Disconnected · Skipped
确认平仓全部子账户	Confirm flattening all subaccounts
确认平仓此子账户	Confirm flattening this subaccount
平仓结果	Flatten results
已确认空仓且无挂单 {0} / {1} 个子账户	Confirmed flat and with no working orders: {0} / {1} subaccounts
登录	Sign in
登录账户	Broker login
主账户由主窗口切换	Switch the main account from the main window
当前登录	Current sign-in
修改 {0} 的别名	Edit alias for {0}
登录账户别名	Broker login alias
子账户	Subaccount
选择子账户	Select subaccount
交易子账户	Trading subaccount
只读	Read-only
当前交易子账户	Trading subaccount
交易子账户别名	Trading subaccount alias
已连接 · 显示当前快照	Connected · Current snapshot
连接已断开 · 显示最后快照	Disconnected · Last snapshot
已加载历史净盈亏	Loaded net P&L history
{0}{1} 笔净盈亏待确认，未计入。	{0}{1} trades with unconfirmed net P&L were excluded.
另有	Also
持仓 {0} · 挂单 {1} · {2}	Positions {0} · Working orders {1} · {2}
查看交易	View trades
；已保存的规则不生效，可在此停用	. Saved rules are inactive and can be disabled here.
规则已冻结，券商交易日 {0} 起可修改	Rules are frozen until broker trading day {0}
亏损上限 {0} {1}	Loss limit {0} {1}
交易锁定	Trading lock
使用券商当日总盈亏。触发后本应用暂停开仓、加仓和放宽止损；仍可平仓、撤单、收紧止损或挂减仓单。	Based on the broker's daily total P&L. Once triggered, the app blocks new or larger positions and wider stops. It permits closing, cancelling, tightening stops and submitting reduce-only orders.
{0}。已保存的规则不生效，可以停用。	{0}. Saved rules are inactive and can be disabled.
亏损上限（{0}）	Loss limit ({0})
盈利目标（{0}）	Profit target ({0})
触发后	On trigger
只锁定	Lock only
平仓并锁定	Flatten and lock
保留券商已有挂单和持仓。	Keep existing broker positions and working orders.
先撤会开仓、加仓或反手的挂单，再请求平仓并核对结果；止损等减仓单由应用保留到平仓确认后再撤。	The app cancels orders that open, add to or reverse positions, then requests and checks flattening. It keeps stops and other reduce-only orders until flattening is confirmed.
冻结	Freeze
当周	This week
当日	Today
已冻结：券商交易日到 {0} 之前无法修改或停用。	Frozen. These rules can be changed or disabled from broker trading day {0}.
冻结到下一交易日	Freeze until next trading day
冻结到下周一	Freeze until next Monday
正在向券商获取交易日…	Getting the trading date from the broker…
按券商交易日计算。冻结前必须设置亏损上限，并且已收到券商的交易日数据。	Uses the broker's trading date. Set a loss limit and wait for the trading date before freezing.
仅在应用运行且连接有效时监控。其他客户端仍可下单。	Monitoring requires the app to be open and connected. Other clients can still trade.
停用规则	Disable rule
冻结交易锁定规则？	Freeze trading lock rules?
启用自动平仓？	Enable automatic flattening?
下一个交易日	the next trading day
下周一的交易日	next Monday's trading day
规则在券商进入{0}之前无法修改或关闭，调整本机时间不会提前解除。	Rules stay locked until the broker reaches {0}. Changing the device clock will not unlock them early.
一旦券商当日总盈亏达到任一额度，应用会锁定开仓、撤销挂单并提交平仓，可能立即触发。	When broker daily P&L reaches either limit, the app blocks entries, cancels orders and requests flattening. This can happen immediately.
启用自动平仓	Enable automatic flattening
本机风控记录无法读取，已暂停开仓和改单	Could not read local risk records. Entries and order changes are paused.
重置失败，请检查本机存储后重试	Reset failed. Check local storage and try again.
重置风控设置	Reset risk settings
重置风控设置？	Reset risk settings?
本机风控记录无法读取。重置会清除这台设备上所有子账户的交易锁定、手数与品种限制、金额止损止盈规则，之后需要重新设置。应用会尽量把读不出的原记录另存一份备查。	Could not read local risk records. Reset clears trading locks, size and symbol limits, and amount-based SL/TP for all subaccounts on this device. Set the rules again afterward. The app attempts to back up the original records.
清除并重置	Clear and reset
触发盈亏 {0} {1}	Trigger P&L {0} {1}
暂无活动	No activity yet
这里记录交易指令、触发情况和拒绝原因。	Order actions, triggers and rejection reasons appear here.
Traders Launch 账户	Traders Launch account
券商未提供	Not reported by broker
账户方案：{0}	Account plan: {0}
交易规则：{0}	Trading rules: {0}
时区未提供	Time zone unavailable
账户交易时段：{0}–{1} {2}	Trading hours: {0}–{1} {2}
美盘账户：接口未明确标识	The API does not explicitly identify the US-session account
美盘账户：方案名称含 NYC，请与 TL 核对	The plan name contains NYC. Confirm the session with TL.
合约上限等待券商数据	Contract limit awaiting broker data
EOD 爆仓线：个人接口未提供，需到 Hyperprop 核对	The personal API does not report the EOD threshold. Check Hyperprop.
券商爆仓线：{0} USD	Broker liquidation threshold: {0} USD
浮动盈亏使用所选行情源估算；费用和风控判断以 Hyperprop 为准。	Open P&L uses the selected data source. Hyperprop determines fees and risk limits.
查看订单记录	View order history
TL 订单记录	TL order history
{0} · 按订单更新时间筛选 · 显示北京时间	{0} · Filtered by order update time · Beijing time
换日方式可切换；TL 实际结算时间以账户规则为准。	You can change the display rollover. TL settlement follows the account's rules.
等待读取	Awaiting data
所选时间内没有订单	No orders in the selected period
所选时间范围未加载。	The selected date range has not loaded.
已成交	Filled
已拒绝	Rejected
已撤销	Cancelled
挂单中	Working
部分成交	Partially filled
止损／突破	Stop / Breakout
数量 {0} · 已成交 {1} · 成交均价／委托价 {2}	Quantity {0} · Filled {1} · Average fill / order price {2}
时间未提供	Time unavailable
"""

private val drawingMessages = """
低 {0}	L {0}
开 {0}	O {0}
收 {0}	C {0}
高 {0}	H {0}
趋势线	Trend line
射线	Ray
信息线	Info line
延长线	Extended line
趋势角度	Trend angle
水平线	Horizontal line
水平射线	Horizontal ray
垂直线	Vertical line
横线	Cross line
平行通道	Parallel channel
回归趋势	Regression trend
平顶/平底	Flat top / bottom
不相交通道	Disjoint channel
分叉线	Pitchfork
希夫干草叉	Schiff pitchfork
改良希夫干草叉	Modified Schiff pitchfork
内部分叉线	Inside pitchfork
斐波那契回撤	Fibonacci retracement
斐波那契趋势扩展	Trend-based Fibonacci extension
斐波那契通道	Fibonacci channel
斐波那契时区	Fibonacci time zones
斐波那契速度阻力扇	Fibonacci speed resistance fan
斐波那契趋势时间	Trend-based Fibonacci time
斐波那契圈	Fibonacci circles
斐波那契螺旋	Fibonacci spiral
斐波那契速度阻力弧	Fibonacci speed resistance arcs
斐波那契楔形	Fibonacci wedge
倾斜扇形	Pitchfan
江恩箱	Gann box
固定江恩正方	Gann square fixed
江恩正方	Gann square
江恩扇	Gann fan
XABCD形态	XABCD pattern
赛福形态	Cypher pattern
头肩形态	Head and shoulders
ABCD形态	ABCD pattern
三角形态	Triangle pattern
三驱形态	Three drives pattern
艾略特脉冲波（1·2·3·4·5）	Elliott impulse wave (1·2·3·4·5)
艾略特修正浪（A·B·C）	Elliott correction wave (A·B·C)
艾略特三角波（A·B·C·D·E）	Elliott triangle wave (A·B·C·D·E)
艾略特双重组合浪（W·X·Y）	Elliott double combo (W·X·Y)
艾略特三重组合浪（W·X·Y·X·Z）	Elliott triple combo (W·X·Y·X·Z)
循环线	Cyclic lines
时间循环	Time cycles
正弦线	Sine line
多头仓位	Long position
空头仓位	Short position
仓位预测	Projection
K线形态	Bars pattern
模拟K线	Ghost feed
扇形	Forecast fan
锚定VWAP	Anchored VWAP
固定范围成交量分布图	Fixed range volume profile
锚定成交量分布图	Anchored volume profile
价格范围	Price range
日期和价格范围	Date and price range
笔刷	Brush
荧光笔	Highlighter
箭头标记	Arrow marker
箭头	Arrow
向上箭头	Up arrow
向下箭头	Down arrow
矩形	Rectangle
旋转矩形	Rotated rectangle
路径	Path
圆	Circle
椭圆	Ellipse
折线	Polyline
三角形	Triangle
弧形	Arc
曲线	Curve
双曲线	Double curve
文字	Text
笔记	Note
价格笔记	Price note
置顶	Pin
表格	Table
标注	Callout
评论	Comment
价格标签	Price label
指示牌	Signpost
旗标	Flag
图片	Image
帖子	Post
观点	Idea
图标	Icon
测量	Measure
趋势工具	Trend tools
线条	Lines
通道	Channels
干草叉	Pitchforks
江恩和斐波那契工具	Gann and Fibonacci tools
斐波那契	Fibonacci
江恩	Gann
形态	Patterns
图表形态	Chart patterns
艾略特波浪	Elliott waves
预测和测量工具	Forecast and measurement
预测	Forecast
成交量	Volume
几何形状	Geometric shapes
画笔	Brushes
形状	Shapes
注释工具	Annotation tools
文本和注释	Text and annotations
内容	Content
圆点	Dot
橡皮擦	Eraser
弱磁铁	Weak magnet
强磁铁	Strong magnet
仅此图表	This chart only
新绘图在布局中同步	Sync new drawings in this layout
新绘图在本机全局同步	Sync new drawings across this device
实线	Solid
点线	Dotted
虚线	Dashed
日线及以上	Daily and higher
中级浪	Intermediate
基本浪	Primary
大循环	Supercycle
循环	Cycle
超级大循环	Grand supercycle
亚微浪	Subminuette
微浪	Minuette
次级浪	Minor
细浪	Minute
自定义颜色	Custom color
不透明度 {0}%	Opacity {0}%
不填充	No fill
拖动工具条	Drag toolbar
线条颜色	Line color
填充颜色	Fill color
文字颜色	Text color
线宽	Line width
线型	Line style
编辑文字	Edit text
克隆	Clone
移除	Remove
视觉顺序	Visual order
上移一层	Move forward
下移一层	Move backward
时间周期可见性	Interval visibility
当前及以上时间周期	Current and higher intervals
当前及以下时间周期	Current and lower intervals
仅当前时间周期	Current interval only
所有时间周期	All intervals
当前可见性	Current visibility
复制	Copy
创建挂单…	Create working order…
没有同步	Sync off
同步到当前布局图表	Sync to charts in this layout
本机全局同步	Sync across this device
当前同步范围	Current sync scope
设置…	Settings…
编辑文字…	Edit text…
链接	Link
打开链接	Open link
添加行	Add row
添加列	Add column
删除行	Delete row
删除列	Delete column
上偏差	Upper deviation
下偏差	Lower deviation
账户规模	Account size
风险 %	Risk %
平均振幅（跳）	Average range (ticks)
波动	Volatility
价值区 %	Value area %
宽度 %	Width %
行数	Rows
波段倍数 1	Band multiplier 1
波段倍数 2	Band multiplier 2
波段倍数 3	Band multiplier 3
上下翻转	Flip vertically
水平镜像	Mirror horizontally
完整圆	Full circle
逆时针	Counterclockwise
显示角度线	Show angle lines
闭合	Close shape
K线	Candles
中间价	Midprice
开盘价	Open price
收盘价	Close price
最低价	Low price
最高价	High price
层级颜色	Level color
移除层级	Remove level
添加层级	Add level
可见性	Visibility
坐标	Coordinates
样式	Style
填充	Fill
不透明度	Opacity
向左延伸	Extend left
向右延伸	Extend right
显示统计信息	Show statistics
显示中点	Show midpoint
显示价格标签	Show price label
起点箭头	Start arrow
终点箭头	End arrow
中线	Center line
显示层级比例	Show ratios
显示价格	Show price
反转	Reverse
网格	Grid
时间层级	Time levels
角度线	Angle lines
弧线	Arcs
浪级	Wave degree
粗体	Bold
斜体	Italic
表情	Emoji
点 {0} 时间 {1}	Point {0} time {1}
请检查时间和价格；夏令时切换产生的不存在或重复时间不可输入。	Check the time and price. Local times missing or repeated during daylight saving changes are unavailable.
共 {0} 个点，这里显示前 24 个。	Showing the first 24 of {0} points.
在这些周期上显示	Show on these intervals
新画的{0} 使用保存的默认设置	New {0} drawings use the saved defaults
新画的{0} 使用初始设置	New {0} drawings use the original defaults
已恢复初始默认：新画的{0} 使用初始设置，点“确定”后这个图形也改用	Original defaults restored for new {0} drawings. Confirm to apply them to this drawing.
恢复初始默认	Restore original defaults
已保存为默认：之后新画的{0} 都使用这些设置	Saved as default for new {0} drawings
保存为默认	Save as default
画图工具	Drawing tools
展开绘图工具	Expand drawing tools
收起绘图工具	Collapse drawing tools
{0} 选项	{0} options
已启用	Enabled
新绘图同步范围：{0}	New drawing sync: {0}
仅影响新绘图；全局同步仅在本机生效	Applies to new drawings. Global sync stays on this device.
符号	Symbols
贴纸	Stickers
长按时显示数值工具提示	Show numeric tooltip on long press
放大	Zoom in
磁铁模式会将放置在价格K线附近的绘图吸附到最近的OHLC值。	Magnet mode snaps drawings near price candles to the nearest OHLC value.
吸附到指标	Snap to indicator
继续绘图	Keep drawing
锁定绘图和指标	Lock drawings and indicators
锁定绘图	Lock drawings
锁定指标	Lock indicators
锁定所有	Lock all
隐藏所有图形	Hide all objects
隐藏绘图	Hide drawings
隐藏指标	Hide indicators
隐藏仓位和订单	Hide positions and orders
隐藏所有	Hide all
显示 {0} 个已隐藏的绘图	Show {0} hidden drawings
移除对象	Remove objects
移除 {0} 个绘图和 {1} 个指标	Remove {0} drawings and {1} indicators
始终删除锁定的绘图	Include locked drawings
撤销	Undo
重做	Redo
拖动收藏栏	Drag favorites toolbar
"""

private val indicatorsMessages = """
请输入作者/库名/版本，例如 MyName/Signals/1。	Enter author/library/version, for example MyName/Signals/1.
请输入 Pine 库源码。	Enter Pine library source.
Pine 源码最多 {0} 个字符。	Pine source can contain up to {0} characters.
库 {0} 已随应用提供。	Library {0} is bundled with the app.
库 {0} 已保存。请为修改后的源码使用新的版本号。	Library {0} was saved. Use a new version number for revised source.
Pine 库保存失败，请重试。	Could not save the Pine library. Try again.
请输入 Pine 源码。	Enter Pine source.
Pine 编译失败。	Pine compilation failed.
Pine 源码保存失败，请重试。	Could not save Pine source. Try again.
本地 Pine 库源码总量超过限制	Local Pine library source exceeds the storage limit
简单移动平均	Simple Moving Average
指数移动平均	Exponential Moving Average
布林带	Bollinger Bands
带宽倍数	Band multiplier
上轨	Upper band
下轨	Lower band
中轨	Middle band
相对强弱指标	Relative Strength Index
信号	Signal
快线	Fast
慢线	Slow
指数平滑异同平均	Moving Average Convergence Divergence
D 平滑	D smoothing
K 平滑	K smoothing
RSV 周期	RSV length
随机指标	Stochastic
平均真实波幅	Average True Range
当日成交量加权均价	Session VWAP
自定义 Pine 指标	Custom Pine indicator
线宽须在 1–5 之间	Line width must be between 1 and 5
指标缺少 ID	Indicator ID is missing
Pine 源码须为 1–{0} 个字符	Pine source must contain 1–{0} characters
仅带源码的 Pine 指标支持脚本参数	Pine inputs require script source
Pine 参数数量或长度超出限制	Too many Pine inputs or values are too long
Pine 源码和参数合计超过 {0} 个字符	Pine source and inputs exceed {0} characters
{0} 没有参数 {1}	{0} has no input named {1}
{0} {1} 须在 {2}–{3}	{1} for {0} must be within {2}–{3}
{0} {1} 须为整数	{1} for {0} must be an integer
{0} 没有可配色的线 {1}	{0} has no color setting for {1}
颜色须为 #RRGGBB	Use a #RRGGBB color
{0} 没有可设置的线 {1}	{0} has no line setting for {1}
仅 RSI 支持自定义水平参考线	Custom horizontal levels are available only for RSI
RSI 水平参考值须在 0–100	RSI levels must be between 0 and 100
RSI 水平参考值不能重复	RSI levels must be unique
仅 RSI 支持自定义水平参考线颜色	RSI level colors are available only for RSI
RSI 没有水平参考值 {0}	There is no RSI level at {0}
MACD 快线周期须小于慢线	MACD fast length must be shorter than slow length
Pine 库	Pine libraries
Pine 指标	Pine indicators
内置指标	Built-in indicators
收藏指标	Favorite indicators
无法读取该文件。	Could not read the file.
调整指标顺序	Reorder indicators
关闭指标	Close indicators
搜索指标	Search indicators
当前图表已添加 {0} 个指标。	{0} indicators on this chart.
成交量 (VOL)	Volume (VOL)
收藏保存失败，请重试。	Could not save favorites. Try again.
已显示成交量。	Volume is already on the chart.
添加成交量失败，请重试。	Could not add Volume. Try again.
作者/库名/版本	Author/library/version
Pine 库源码	Pine library source
Pine 源码	Pine source
粘贴 Pine Script 源码	Paste Pine Script source
粘贴带 library() 的源码	Paste source containing library()
剪贴板中没有文本。	There is no text on the clipboard.
粘贴	Paste
导入 .pine / .txt	Import .pine / .txt
Pine 库已编译并保存。	Pine library compiled and saved.
编译中…	Compiling…
编译并保存	Compile and save
已添加到图表并保存源码。	Added to the chart and saved the source.
检查依赖并编译…	Checking dependencies and compiling…
添加到图表	Add to chart
正在加载指标…	Loading indicators…
没有匹配的指标	No matching indicators
尚未收藏指标	No favorite indicators yet
暂无内置指标	No built-in indicators
已保存的 Pine 指标	Saved Pine indicators
已添加 {0}。	Added {0}.
已删除保存的 {0}。	Deleted saved {0}.
删除指标失败，请重试。	Could not delete the indicator. Try again.
随附指标	Bundled indicators
指标顺序	Indicator order
可见范围	Visibility
输入	Inputs
校验中	Validating
{0}颜色	{0} color
参考线 {0} 颜色	Level {0} color
此指标没有可调输入。	This indicator has no adjustable inputs.
水平参考线	Horizontal levels
0–100，最多两位小数，不可重复；移除全部参考线即可关闭。	Use unique values from 0 to 100 with up to two decimal places. Remove all levels to hide them.
参考值 {0}	Level {0}
选择参考线 {0} 颜色	Choose level {0} color
移除参考线 {0}	Remove level {0}
参考线已关闭。	Horizontal levels are hidden.
添加参考线	Add level
仅显示最新交易时段：北京时间冬令时 07:00 至次日 05:59，夏令时 06:00 至次日 04:59，自动切换；休市一小时不计入。按已加载的日内 K 线及成交量近似计算，日线及以上不显示。	Shows the latest trading session only: Beijing 07:00–05:59 in winter and 06:00–04:59 in summer. The daily break is excluded. VWAP is approximated from loaded intraday candles and is hidden on daily or higher intervals.
柱体颜色跟随 K 线涨跌；无成交量数据时留空。	Bars follow candle direction. Bars without volume are blank.
柱值为差离线与信号线之差的两倍，按涨跌颜色绘制。	Bars show twice the difference between the MACD line and signal line, colored by direction.
线宽 {0}	Line width {0}
{0} 最小值	Minimum {0}
{0} 最大值	Maximum {0}
不限	Any
范围图	Range chart
恢复全部周期	Restore all intervals
请输入有效的起止范围。	Enter a valid start and end.
在图表选取 {0}	Pick {0} on chart
此脚本的绘图样式由源码定义。	This script defines its drawing style in the source.
恢复默认参数	Restore default inputs
最多 {0} 字符，超长输入未应用。	Up to {0} characters. Longer input was ignored.
{0} / {1} 字符	{0} / {1} characters
"""

private val platformMessages = """
TLS 证书校验失败，已停止登录	TLS certificate validation failed. Sign-in was stopped.
登录页面加载失败，请检查网络后重试	Could not load the sign-in page. Check your connection and try again.
内置浏览器的页面进程已退出，请取消后重新登录	The embedded browser process exited. Close the window and sign in again.
Tradovate {0} · 正在启动内置浏览器…	Tradovate {0} · Starting embedded browser…
内置浏览器无法加载登录组件，请取消后重试	The embedded browser could not load the sign-in component. Cancel and try again.
实时盈亏	Live P&L
当前账户浮动盈亏的常驻通知	Persistent notification for the active account's open P&L
无法创建数据目录	Could not create the data folder
已有登录窗口	A sign-in window is already open
请在官方网页中登录，成功后将自动返回	Sign in on the official website. This window returns automatically when complete.
Tradovate {0} · 官方网页登录\n{1}	Tradovate {0} · Official web sign-in\n{1}
立即返回	Return now
系统密码服务负责保存和自动填充。登录后可选择保存密码。	Your system password manager handles saving and autofill. You can choose to save the password after signing in.
系统自动填充尚未启用，请到系统设置选择密码或自动填充服务。	System autofill is disabled. Select a password or autofill service in system settings.
系统自动填充设置	Autofill settings
官方登录	Official sign-in
已阻止离开官方登录域名。请在 Tradovate 官方页面完成登录。	Navigation outside the official sign-in domains was blocked. Finish on the Tradovate website.
网页登录已成功，正在自动返回交易终端…	Web sign-in complete. Returning to UniTrading…
登录成功，等待系统提示保存密码，最多再等 {0} 秒	Signed in. Waiting up to {0} sec for the system password prompt.
已收到登录信息，正在自动返回…	Sign-in received. Returning automatically…
登录会话不完整或已过期，请重新登录	The session is incomplete or expired. Sign in again.
已取消登录	Sign-in cancelled
页面启动脚本	Document-start scripting
受限消息通道	Restricted message channel
当前系统 WebView（{0}）缺少登录需要的{1}。请更新 Android System WebView，或改用文件名以 -webview.apk 结尾的内置浏览器版安装包。	System WebView ({0}) lacks {1} required for sign-in. Update Android System WebView or install the embedded browser build ending in -webview.apk.
版本未知	Unknown version
当前系统 WebView（{0}）不支持独立配置，Demo 和 Live 共用网站登录状态。	System WebView ({0}) cannot separate profiles. Demo and Live share the website sign-in session.
连接状态：{0}，点击查看详情	Connection: {0}. Click for details.
读取合约超时，请重试	Contract lookup timed out. Try again.
无法读取未到期合约，请检查行情连接	Could not load unexpired contracts. Check market data connection.
绑定 {0} 的到期合约	Map {0} to a dated contract
绑定后，从 {0} 发起的新订单将使用所选合约。	New orders from {0} will use the selected contract.
重新加载	Reload
正在读取未到期合约…	Loading unexpired contracts…
当前没有可绑定的未到期合约	No unexpired contracts available for mapping
· 当前绑定	· Currently mapped
到期日 {0} UTC	Expires {0} UTC
绑定失败，请检查连接与合约是否到期	Mapping failed. Check the connection and contract expiry.
正在绑定…	Mapping…
确认绑定	Confirm mapping
在 Hyperprop 创建个人 API 密钥。需要下单时请选择“读写”权限；行情来自另行选择的 Tradovate 或 Rithmic。	Create a personal API key in Hyperprop. Grant read/write access to place orders. Choose a Tradovate or Rithmic account for market data.
个人 API 密钥	Personal API key
更换密钥（留空使用已保存密钥）	Replacement key (leave blank to keep saved key)
加密保存在本机	Encrypt and save on this device
本设备的安全存储不可用，密钥本次不会保存。	Secure storage is unavailable on this device. The key will be used for this session only.
密钥保存失败，请检查设备安全存储后重试。	Could not save the key. Check secure storage and try again.
连接失败，请检查网络或账户权限后重试。	Connection failed. Check the network or account permissions and try again.
选择行情数据源	Choose market data source
Hyperprop 用于交易；行情、图表和回放历史由所选账户提供。	Hyperprop handles trading. The selected source supplies quotes, charts and replay history.
请先在设置中连接 Tradovate 或 Rithmic。	Connect Tradovate or Rithmic in Settings first.
· 已断开	· Disconnected
· 已连接	· Connected
使用此数据源	Use this source
实时盈亏通知	Live P&L notifications
在系统通知栏 / 灵动岛显示当前账户的浮动盈亏	Show open P&L for the active account in system notifications or the Dynamic Island
自营公司名称	Prop firm
搜索公司或系统	Search firms or systems
使用：{0}	Using: {0}
网关地区	Gateway region
用户名（Rithmic 登录 ID）	Username (Rithmic login ID)
密码	Password
显示密码	Show password
隐藏密码	Hide password
在本机加密保存密码，下次启动自动恢复登录	Encrypt and keep the password on this device to restore sign-in next time
凭据只发送到 Rithmic。连接后不会自动下单；账户是否为实盘由服务端决定。	Credentials are sent only to Rithmic. Connecting sends no orders. The server determines whether the account is live.
暂时无法读取系统列表，已显示常用系统；登录时将由服务器验证。	The system list is unavailable. Common systems are shown and the server will validate the selection at sign-in.
Rithmic Test 是开发系统：行情可能缺失或延迟，账户为测试账户。	Rithmic Test is a development system. Market data can be missing or delayed, and accounts are for testing.
应用未通过 Rithmic conformance 时登录可能被拒绝。	Rithmic may reject sign-in until the app passes conformance.
Live：后续确认的订单会发送到真实账户。	Live: Confirmed orders go to a real account.
请检查输入	Check your input
正在连接 Rithmic（{0}）…	Connecting to Rithmic ({0})…
连接超时：{0}。未发送交易指令。	Connection timed out: {0}. No trade instruction was sent.
登录失败，请检查网关、系统名称和凭据	Sign-in failed. Check the gateway, system name and credentials.
取消连接	Cancel connection
恢复已保存登录	Restore saved sign-ins
本机已保存 {0} 个登录	{0} sign-ins saved on this device
正在处理…	Processing…
删除本机登录状态并断开连接	Remove the saved sign-ins on this device and disconnect
清除已保存登录	Clear saved sign-ins
重试恢复登录	Retry sign-in restore
清除已保存登录？	Clear saved sign-ins?
清除后将断开本机已保存的 Tradovate、Rithmic 和 Hyperprop 连接，并删除保存的登录状态、API 密钥和本机缓存的交易分析平仓记录。浏览器密码、服务器订单和仓位不受影响。	Disconnects saved Tradovate, Rithmic and Hyperprop logins and clears saved sessions, API keys and local closed-trade analytics. Browser passwords and broker orders and positions are kept.
确认清除	Confirm clear
此运行方式请从发布页手动下载。	Download and install from the release page for this build.
这个版本没有可核实的安装包，请从发布页下载。	A verified installer is unavailable. Download from the release page.
请先完成当前交易操作。	Complete the current trading action first.
发现新版本 {0}	Version {0} is available
当前版本 {0}	Current version {0}
立即更新	Update now
稍后	Later
查看更新说明	View release notes
应用更新	Install update
选择账户	Select account
向左展开	Expand to the left
请打开官方登录页	Open the official sign-in page
在官方网页登录后自动返回。首次登录最多等待 60 秒，供浏览器保存密码；已保存过登录信息时会更快返回。	Sign in on the official website. The first sign-in can wait up to 60 seconds for the browser password prompt.
登录由 Tradovate 认证服务处理。账户和行情使用你选择的 Demo/Live 环境，连接后不会自动下单。	Tradovate handles authentication. Accounts and data use the Demo or Live environment you choose. Connecting sends no orders.
应用会在本机加密保存登录状态，下次启动时恢复仍有效的登录。可在设置页清除。	Sessions are encrypted on this device. Valid sessions are restored on startup and can be cleared in Settings.
当前平台尚未配置官方网页登录组件。	Official web sign-in is unavailable on this platform.
正在打开官方登录窗口…	Opening the official sign-in window…
网页登录已完成，正在连接服务器账户…	Web sign-in complete. Connecting to the account…
{0}\n登录信息未能传回应用，请关闭旧登录窗口后重试。	{0}\nSign-in could not be passed back to the app. Close the old login window and try again.
打开官方登录页	Open official sign-in
当前版本 {0} · {1}	Current version {0} · {1}
检查更新	Check for updates
检查时间 {0} UTC	Checked {0} UTC
正在下载 {0}	Downloading {0}
正在校验 {0}	Verifying {0}
正在重启并更新到 {0}	Restarting and updating to {0}
安装 {0}	Install {0}
重启并更新到 {0}	Restart and update to {0}
已下载并校验	Downloaded and verified
已下载并校验，点击打开系统安装界面	Downloaded and verified. Open the system installer.
下载 {0}，校验后{1}	Download {0}, then {1} after verification
更新到 {0}	Update to {0}
替换程序并重启	replace the app and restart
由系统安装	install with the system installer
这种运行方式不能在应用内更新，请到发布页下载新版本。	Download updates from the release page for this build.
这个版本没有可核实的安装包，请到发布页手动下载。	A verified installer is unavailable. Download manually from the release page.
更新到 {0} 未完成：{1}	Update to {0} did not complete: {1}
已更新到 {0}。	Updated to {0}.
前往下载 {0}	Download {0}
发布页	Release page
查看 {0} 更新说明或手动下载	View {0} release notes or download manually
在 GitHub 查看各版本的更新内容	View version history on GitHub
更新日志	Release notes
自动检查只读取 GitHub 公开发布信息，不发送账户数据；下载和安装需手动操作。	Automatic checks read public GitHub releases. Download and install an update manually.
尚未检查	Not checked yet
正在检查…	Checking…
已是最新版本	Up to date
没有更高的正式版本	No newer stable version
高于最新正式版 {0}	Newer than the latest stable version {0}
GitHub 暂时限流，请稍后再试	GitHub rate limit reached. Try again later.
未找到已发布的版本	No releases found
更新信息无法核实，未使用返回内容	Update details could not be verified. The response was discarded.
暂时无法检查，请确认网络后重试	Could not check for updates. Check your connection and try again.
账户有持仓或挂单时不能更新，请先平仓、撤单。	Close open positions and cancel working orders before updating.
账户未连接或未同步完成，无法确认没有持仓和挂单，暂时不能更新。	Connect and sync the account to confirm that all positions and working orders are clear before updating.
下载失败，请检查网络和磁盘空间后重试。	Download failed. Check your connection and available space, then try again.
下载的文件大小或 SHA-256 与发布信息不符，已丢弃。	The download was discarded because its size or SHA-256 did not match the release.
新版本校验未通过，当前版本没有改动。	Update verification failed. The installed version is intact.
安装包的签名与当前应用不同，系统不允许覆盖安装，需要卸载后手动安装。	The APK uses a different signing certificate, so Android blocks an in-place update.
程序所在文件夹无法写入，或磁盘空间不足。	The app folder is not writable or disk space is low.
更新程序没有启动，当前版本没有改动。	The updater did not start. The installed version is intact.
无法打开系统安装界面。	Could not open the system installer.
程序文件被占用，当前版本没有改动。关闭占用的程序后重试。	App files are in use. Close the program using them and try again.
旧版本没有及时退出，当前版本没有改动。	The app did not exit in time. The installed version is intact.
账户有持仓或挂单，或状态无法确认，没有开始更新。	Update blocked by positions, working orders or unverified account status.
请稍后重试。	Try again later.
历史数据文件处理失败	Could not process the historical data file
尚无历史诊断，请先打开自建连续图表并加载历史	No diagnostic data yet. Open a native continuous chart and load history.
UniTrading · 本地模拟 · 不连接真实账户	UniTrading · Local simulation
无法退出	Could not exit
无法创建回放缓存目录	Could not create the replay cache directory
无法写入回放缓存	Could not write the replay cache
无法删除回放缓存	Could not delete the replay cache
"""

private val noticesMessages = """
请重新确认自建连续合约订单	Review the native continuous order again
当前月份尚未核实	The current contract is unverified
自建连续合约订单仅在已启用的 Demo 环境可用	Native continuous orders are available only in an enabled Demo environment
换月映射已失效，请重新确认	The rollover mapping expired. Verify the order again.
账户、券商或连续图表已变化	Account, broker or continuous chart changed
实际月份或合约 ID 已改变	The dated contract or contract ID changed
实际月份合约的实时 Bid/Ask 不可用	The dated contract has no live bid or ask
已达到图表可保留的历史 K 线数量上限。	The chart's history candle limit has been reached.
正在读取更早的历史 K 线…	Loading older candles…
已到达券商可提供的历史范围。	The broker's history limit has been reached.
数据源无法确认更早历史，请稍后重新拖动重试。	The source could not verify older history. Scroll left again later.
更早的历史缺少已核实的换月参考价。	Verified rollover reference prices are missing for earlier history.
更早的历史仅部分可用，请稍后重试。	Older history is partly available. Try again later.
已查询的区间未返回 K 线，继续向左拖动可查询更早日期。	No candles in this interval. Scroll left to request earlier dates.
已查询至可用日期范围起点，未返回更多 K 线。	No more candles at the start of available history.
更早历史加载失败，请稍后重新拖动重试。	Could not load older history. Scroll left again later.
该区间暂时没有可核实的历史 K 线。	No verified historical candles in this interval yet.
正在同步历史页与图表价格基准…	Aligning older pages with the chart's price basis…
等待行情版本稳定，稍后继续加载早期历史。	Waiting for market data to stabilize before loading older history.
止损和止盈是两张互不关联的订单，成交一条不会撤销另一条	SL and TP are independent orders. Filling one leaves the other working.
这里不能移除止损/止盈；要去掉一条，请撤销它的挂单	Cancel the associated working order to remove SL or TP.
R | Protocol 行情与净额期货账户	R | Protocol market data and net futures accounts
尚未连接	Not connected
正在连接 Rithmic	Connecting to Rithmic
正在连接 {0}	Connecting to {0}
连接已重置，等待重新订阅	Connection reset. Waiting to subscribe again.
系统名称“{0}”不在该网关提供的列表中：{1}	System “{0}” is unavailable through this gateway: {1}
正在登录 Rithmic 订单服务…	Signing in to Rithmic order service…
服务器已返回 {0} 个账户，正在读取交易路由、订单和成交…	{0} accounts returned. Loading routes, orders and fills…
正在登录盈亏服务…	Signing in to P&L service…
正在登录行情服务…	Signing in to market data service…
正在登录历史数据服务…	Signing in to historical data service…
正在加载合约规格…	Loading contract specifications…
连接期间服务中断，请重试	Connection interrupted during setup. Try again.
已连接 · {0} · 净额持仓	Connected · {0} · Net positions
当前登录没有可访问的交易账户	This sign-in has no accessible trading accounts
连接失败	Connection failed
正在加载默认合约…	Loading default contracts…
{0}，正在等待重新连接	{0}. Waiting to reconnect.
连接中断，逐笔窗口已清空	Connection lost. Recent trades cleared.
连接恢复失败（第 {0} 次）；未重放任何交易指令	Reconnect attempt {0} failed. No trade instructions were resent.
连接恢复失败，请重新登录；未重放任何交易指令	Reconnect failed. Sign in again. No trade instructions were resent.
重新同步失败，未重发交易指令；请重试同步或在 R | Trader 核对	Sync failed. No trade instructions were resent. Retry sync or check R | Trader.
账户连接已断开，请先恢复连接	The account is disconnected. Reconnect first.
正在重新读取账户状态；不会重发交易指令	Refreshing account state. No trade instructions will be resent.
账户状态已重新同步	Account synced again
已断开，逐笔窗口已清空	Disconnected. Recent trades cleared.
服务器拒绝	Server rejected the request
订单 {0}（{1}）被拒绝：{2}	Order {0} ({1}) rejected: {2}
Rithmic 服务器强制登出了订单连接	Rithmic signed out the order connection
Rithmic 拒绝了一个请求：{0}	Rithmic rejected a request: {0}
Rithmic 服务器强制登出了盈亏连接	Rithmic signed out the P&L connection
Rithmic 服务器强制登出了行情连接	Rithmic signed out the market data connection
行情连接已断开，逐笔窗口已清空	Market data disconnected. Recent trades cleared.
主力无法确认	Active contract unverified
主力无法确认：{0}	Active contract unverified: {0}
{0} 主力无法确认：{1}；连续合约下单已暂停	{0} active contract unverified: {1}. Continuous orders are paused.
{0} 主力已确认：{1}	{0} active contract verified: {1}
{0} 主力无法确认	{0} active contract unverified
{0} 连续合约	{0} continuous futures
连续合约 · {0}	Continuous futures · {0}
请检查行情权限	Check market data permissions
部分行情订阅失败：{0}	Some market data subscriptions failed: {0}
等待连接或主力合约确认	Awaiting connection or active contract verification
L2 深度不可用：{0}；逐笔仍可使用	Level 2 depth unavailable: {0}. Time and sales remains available.
券商行情尚未连接	Broker market data is disconnected
券商历史行情尚未连接	Broker history is disconnected
行情连接已变化，历史数据需要重新补取	Market data connection changed. Request history again.
券商未提供连续合约路由，历史只包含当前合约	No broker continuous route. History shows the current contract only.
Range 历史格式不完整	Incomplete Range history format
历史范围未确认	History interval unverified
合约规格尚未加载，暂无法订阅 {0}	Contract specifications are still loading. Cannot subscribe to {0}.
实时成交订阅尚未就绪	The live trade subscription is unavailable
历史数据请求超时，可重新选择品种或周期重试	History request timed out. Reselect the symbol or interval to retry.
历史数据加载失败：{0}	Could not load history: {0}
服务器没有 {0} 的连续历史，图表只显示 {1}	The server has no continuous history for {0}. Showing {1}.
历史缺口超过当前缓存容量，请增大缓存后重试	The history gap exceeds cache capacity. Increase capacity and try again.
历史未与已有缓存接续，请稍后重试	History did not join existing cache coverage. Try again later.
券商返回不完整的历史 K 线，请稍后重试	The broker returned incomplete candles. Try again later.
该合约有多个保护单，请在 R | Trader 核对后再修改	Multiple protective orders exist. Verify them in R | Trader before editing.
订单已部分成交，暂不可改价	The order is partially filled. Price changes are unavailable.
订单状态为“{0}”，暂不可改价	Price changes are unavailable while order status is “{0}”
止损和止盈互不关联，仅显示	SL and TP are independent and shown for reference
止损和止盈互不关联，只能单独修改这张单的价格	SL and TP are independent. Edit this order's price separately.
保护单尚未唯一关联到当前净仓，仅显示	Protection is not uniquely linked to the net position. Read-only.
保护单尚未唯一关联到当前净仓，只能单独修改这张单的价格	Protection is not uniquely linked to the net position. Edit this price separately.
无法识别的括号订单类型	Unknown bracket order type
有交易指令尚待核对，已暂停发送后续指令。请同步账户或在 R | Trader 核对	A trade instruction is unverified. Further instructions are paused. Sync the account or check R | Trader.
指令已受理，等待服务器订单/仓位更新	Instruction accepted. Waiting for server orders and positions to update.
{0} · 当前K线正在补齐	{0} · Filling the current candle
当前登录中没有该账户	This sign-in does not include the account
账户或行情尚未就绪，无法确认可下单数量	The account or quotes are unavailable, so order size cannot be verified
服务器未提供数量上限，以下单校验为准	The server has not specified a maximum. Order size is validated on submission.
服务器风控的单笔最大数量	Server maximum order size
挂单已结束或不属于当前账户	The order ended or belongs to another account
该单不是可编辑入场单；括号保护单请通过仓位止损/止盈修改	This is not an editable entry. Edit protective brackets from the position's SL/TP controls.
该挂单的括号保护尚未确认或正在处理，暂不可修改	Bracket protection is unconfirmed or in progress. Editing is unavailable.
挂单已成交、撤销或不属于当前账户	The order filled, was cancelled or belongs to another account
挂单版本已变化，请重新选择	Order version changed. Select it again.
订单正在处理，暂不可修改	The order is being processed. Editing is unavailable.
主力合约已换月，请重新确认订单	The active contract rolled. Verify the order again.
{0} 没有可用的交易路由，请在 R | Trader 核对账户权限	No trading route for {0}. Check permissions in R | Trader.
交易日数量无效	Invalid trading day count
交易时段无效	Invalid trading session
交易日时段不唯一	Duplicate trading sessions for this trading day
交易日时段重叠	Overlapping trading sessions
缺少上一完整交易日	Previous completed trading day unavailable
交易日历末尾已超过72小时，等待更新	Trading calendar is over 72 hours old. Waiting for an update.
合约月份品种不匹配	Delivery month does not match product
缺少到期时间	Expiration time unavailable
候选月份为空或超出完整查询上限	Candidate delivery months are missing or exceed the lookup limit
候选月份重复	Duplicate candidate delivery months
候选合约不完整或品种不匹配	Candidate contract data is incomplete or mismatches the product
候选合约不唯一	Candidate contract is not unique
部分候选月份缺少合约，无法完整比较成交量	Some candidate delivery months are missing contracts. Volume comparison is incomplete.
候选合约的完整交易日不一致	Candidate contracts have different completed trading days
日成交量无效	Invalid daily volume
上一完整交易日没有有效成交量	No valid volume for the previous completed trading day
上一完整交易日成交量并列，无法唯一确定主力	A volume tie on the previous completed trading day prevents verification
日线交易日期无效	Invalid trading date on daily bar
日线交易日期不匹配	Daily bar trading date mismatch
日线缺少明确的交易日期	The daily bar lacks a trading date
日线数据格式无效	Invalid daily bar format
日成交量缺失或无效	Missing or invalid daily volume
日线收盘价缺失	Daily close is unavailable
已完成日线发生更新	A completed daily bar changed
已完成日线收盘价发生更新	A completed daily close changed
完整交易日日线缺失或不唯一	The completed trading day has missing or duplicate daily bars
完整交易日收盘价缺失或不唯一	The completed trading day has missing or duplicate closes
{0} 历史读取失败 · {1}	Could not read {0} history · {1}
原始月份行情未能写入磁盘缓存	Could not write dated-contract history to cache
行情来源已变化，已丢弃迟到数据	Market data source changed. Late data was discarded.
隔离旧月份缓存，待重新获取	The older dated cache was isolated and will be fetched again
旧月份缓存未通过数值合约 ID 重叠验证，待重新获取	The old dated cache failed numeric contract ID overlap validation and will be fetched again
已验证月份身份和原始 OHLCV 重叠，迁移 {0} 根已确认柱	Verified contract identity and source OHLCV overlap. Migrated {0} confirmed bars.
旧月份缓存迁移写入失败，保留旧文件	Dated cache migration failed. The original file is intact.
后第二个交割月成交量最高，仍按相邻月份逐月核实	The second next delivery month has the highest volume. Verifying adjacent months in order.
下一交割月在常规15日窗口外反超，待按既有换月规则复核	Next delivery month crossed outside the normal 15-day window. Checking existing rollover rules.
每日主力检查缺少部分成交量	Some volume data is unavailable for the daily active contract check
换月核实时行情服务器已变化	Market data server changed during rollover verification
保存的主力身份与当前券商目录冲突	The saved active contract conflicts with the current broker catalog
没有已核实的未到期合约	No verified unexpired contracts
保存主力时行情服务器已变化	The market data server changed while saving the active contract
保存历史月份时行情服务器已变化	The market data server changed while saving earlier contracts
日线证据不足，保留已核实换月	Daily evidence is insufficient. Verified rolls are retained.
复核不能改变当前订单月份	Verification cannot change the current order contract
服务器已返回 {0} 个授权账户，正在连接账户流…	{0} authorized accounts returned. Connecting to the account stream…
正在验证账户访问令牌…	Verifying account access…
账户授权成功，正在读取完整账户快照…	Account authorized. Reading the full account snapshot…
已同步 {0} 个账户，正在并行加载合约规格、资金快照和行情…	{0} accounts synced. Loading contract specs, balances and market data…
账户已连接，部分合约规格加载超时；缺失规格的品种不可交易	Some contract specifications timed out. Symbols without specs cannot be traded.
当前会话没有可访问的交易账户	This session has no accessible trading accounts
盘口数据已过期，等待更新	Depth data is stale. Waiting for updates.
重新同步失败，未重发交易指令；请重试同步或在官网核对	Sync failed. No instructions were resent. Retry sync or check Tradovate.
登录会话已失效，请重新打开官方登录页	The session expired. Open the official sign-in page again.
账户快照不完整，未将缺失的订单或仓位当作空账户；请重新同步	The account snapshot is incomplete. Sync before relying on positions and orders.
已发现授权账户，但账户流未返回对应记录；未将缺失状态当作空仓	Authorized accounts were found but the stream has no corresponding records. Position status is unverified.
成交配对暂时无法读取，可重试同步	Trade pairing is unavailable. Try syncing again.
行情重连，等待深度订阅	Market data reconnected. Awaiting depth subscription.
行情已断开，交易已暂停	Market data disconnected. Trading paused.
行情已断开，深度已清空	Market data disconnected. Depth cleared.
已连接 · 服务器行情 · 净额持仓	Connected · Broker data · Net positions
账户已连接；行情授权超时，账户登录状态仍保留	Account connected. Market data authorization timed out. Sign-in is still active.
请检查行情订阅	Check your market data subscription
账户已连接；行情授权/连接失败：{0}	Account connected. Market data authorization or connection failed: {0}
行情已重连	Market data reconnected
合约搜索返回无效	Invalid contract lookup response
行情断开，等待重新核实	Market data disconnected. Waiting to reverify.
正在切换月份，等待验证	Switching contract. Waiting for verification.
正在核实月份和交易时段	Verifying contract and session
更早月份或换月证据待核实 · {0}	Earlier contract or rollover evidence is unverified · {0}
请稍后重新拖动重试	Scroll left again later
正在确认历史修订	Verifying historical revisions
正在读取实际月份行情	Loading dated-contract history
较早的月份缺少已核实的日收盘价	Earlier contracts lack verified daily closes
券商尚未提供该产品目录	The broker has not provided the product catalog
券商月份目录不完整或超出核实范围	The broker's contract catalog is incomplete or outside the verification range
月份核实失败	Contract verification failed
持久化行情缓存不可用	Persistent market data cache is unavailable
已到交易限制或有效主力月份尚未核实	Trading limit reached or no verified active contract
最新成交量待核实，暂用上次确认的月份行情	Latest volume is unverified. Showing the last confirmed contract.
实际月份已达到交易限制或缺少交割限制日期	The dated contract has reached its trading cutoff or lacks a delivery cutoff
较早月份缺少已核实的日收盘价	Earlier contracts lack verified daily closes
本机历史缓存 · 截至 {0} · 正在核实主力及补齐行情	Local history through {0} · Verifying active contract and filling gaps
正在重建月份行情	Rebuilding dated-contract history
部分自选行情订阅失败，请检查行情权限	Some watchlist subscriptions failed. Check market data permissions.
行情模式 {0}，不允许使用延迟报价下单	Data mode {0}. Orders cannot use delayed quotes.
月份列表不可用	Delivery month list unavailable
可用月份超出查询上限	The number of delivery months exceeds the lookup limit
月份合约不可用	Dated contract unavailable
月份合约不完整或品种不一致	Dated contract data is incomplete or mismatches the product
候选合约规格不完整	Candidate contract specifications are incomplete
行情连接不可用	Market data connection unavailable
连续合约尚未加载	Continuous contract is still loading
请选择同品种的到期合约	Choose a dated contract of the same product
合约已不可用，请重新选择	The contract is unavailable. Select it again.
合约月份信息缺失	Contract delivery month is missing
合约到期时间缺失	Contract expiration is missing
合约已到期，请重新选择	The contract expired. Select another contract.
行情连接已变化，请重新选择	Market data connection changed. Select the contract again.
合约月份信息已变化，请重新选择	The delivery month changed. Select the contract again.
合约规格不可用	Contract specifications are unavailable
正在比较上一交易日收盘价与成交量	Comparing previous trading day's close and volume
交易时段不可用	Trading sessions unavailable
候选月份的完整交易日不一致	Candidate contracts have different completed trading days
无法用前一交易日区分候选月份	The previous trading day cannot distinguish the candidate months
上一交易日收盘价和成交量没有唯一候选	No unique candidate matched prior-day close and volume
多个月份数据相同，无法唯一确定	Multiple months have identical evidence
核对期间交易时段或行情连接已变化	Trading session or market data connection changed during verification
上一交易日日线查询超时	Previous-day daily bar lookup timed out
换月复核需要最近五根已收盘的 5 分钟 K 线中至少三根吻合	Verification needs at least three matching bars among the last five closed 5-minute candles
匹配月份的合约规格已变化	Specifications for the matched contract changed
核对期间交易时段已变化	Trading session changed during verification
匹配月份已到期	Matched contract expired
昨日收盘价与成交量匹配（非券商确认）	Matched prior close and volume (unverified by broker)
历史补取未接上缓存，已保留原缓存；可重新选择品种或周期重试	Downloaded history did not join the existing cache, so the cache was kept. Reselect the symbol or interval to retry.
订单正在处理或已部分成交，暂不可改价	The order is processing or partly filled. Price changes are unavailable.
保护关联尚未匹配当前净仓，仅显示	Protection is not matched to the net position. Read-only.
保护关联尚未匹配当前净仓，只能单独修改这张单	Protection is not matched to the net position. Edit this order separately.
本机历史缓存 · 主力待核实	Local history · Active contract unverified
有交易指令尚待核对，已暂停发送后续指令。请同步账户或到 Tradovate 官网核对	A trade instruction is unverified. Further instructions are paused. Sync the account or check Tradovate.
指令已受理，等待服务端订单/仓位更新	Instruction accepted. Waiting for server orders and positions to update.
当前授权中没有该账户	The current authorization does not include this account
请先输入有效的订单价格	Enter a valid order price first
数量校验频率受限	Quantity check rate limit reached
账户状态已变化	Account state changed
账户状态已变化，请刷新数量上限	Account state changed. Refresh the quantity limit.
该单不是可编辑入场单；保护单请使用仓位止损/止盈入口，关联待确认的订单不可改价	This order is not an editable entry. Use position SL/TP for protection. Orders with unverified links cannot be repriced.
券商合约身份已变化，请重新确认	Broker contract identity changed. Verify the order again.
已有净仓时不能再添加括号单，请先在官网核对保护关系	An existing net position blocks new brackets. Check protection on the broker website.
保护单或关联待确认订单不能按入场单改价	Protective orders and orders with unverified links cannot be edited as entries.
这里只能修改已有止损/止盈，添加或删除保护请到官网操作	Only existing SL/TP can be edited here. Use the broker website to add or remove protection.
保护订单已被替换	The protective order was replaced
仓位或保护订单关系已变化，请在官网核对	The position or protective link changed. Verify on the broker website.
保护订单关联或版本已变化，请重新选择	Protective link or order version changed. Select it again.
数量须大于已成交的 {0} 张	Quantity must exceed the {0} contracts already filled
数量大于当前净仓 {0} 张，全部成交后会反向持仓	Quantity exceeds the net position of {0} contracts. A full fill would reverse it.
该账户只有读取权限	This account is read-only
该账户仍有未加载规格或均价的净仓，暂不允许新订单	Unloaded specs or average prices on net positions block new orders
盈亏按合约价值估算，未扣手续费。手续费、保证金和最终成交以 Tradovate 为准	P&L is a before-fee estimate based on contract value. Tradovate determines fees, margin and fills.
账户为只读	Account is read-only
Tradovate 拒绝：{0}	Tradovate rejected the request: {0}
缺少 OCO 另一条订单的回执 ID，无法确认结果	No receipt ID for the other OCO order. The result is unverified.
Tradovate 已受理，最终结果以服务器订单/成交更新为准	Tradovate accepted the instruction. Final status follows the server order and fill feed.
换月映射已失效	Rollover mapping expired
交易结果未知，未自动重试。请到 Tradovate 官网核对，当前会话已暂停发送交易指令。	Trade result is unknown and was not retried. Check Tradovate. The session has paused further trade instructions.
实际月份身份与已核实目录冲突	Dated contract identity conflicts with the verified catalog
合约月份不属于当前产品	Delivery month does not belong to this product
交易时段不属于已核实的月份	The trading session does not belong to the verified contract
券商未返回可核实的交易时段	The broker returned no verifiable trading sessions
未能核实指定换月的同日收盘价	Could not verify same-day closes for the selected rollover
换月账本写入时原始行情来源已变化	The source changed while saving rollover evidence
所选区间缺少已核实的主力月份或对应交易时段	The interval lacks a verified active contract or its session
原始月份缓存或行情来源已变化	Dated-contract cache or data source changed
部分月份的历史区间缺失	History is missing for some dated contracts
旧月份重叠行情缺失，受影响仓位不会用新月份价格撮合	Older overlapping data is missing. Affected positions will not match against the new contract's prices.
"""

private val remainderMessages = """
该子账户禁止交易品种 {0}。	This subaccount blocks trading in {0}.
手数必须大于零。	Quantity must be greater than zero.
超过子账户最大持仓 {0} {1}（按持仓和全部挂单成交后的最大持仓计）。	Exceeds the subaccount limit of {0} {1} if positions and working entries are all filled.
请输入 {0} 至 {1} 之间的数量。	Enter a quantity from {0} to {1}.
缓存设置保存失败，请重试。	Could not save cache settings. Try again.
无法读取缓存列表，请重试。	Could not load the cache list. Try again.
部分缓存无法删除，请重试。	Some cache entries could not be deleted. Try again.
连续合约缓存清理失败，请重试。	Could not clear the continuous cache. Try again.
模板名称须为 1–48 个字符	Template name must have 1–48 characters
图表模板无法读取	Could not load chart templates
最多保存 20 个模板	Up to 20 chart templates can be saved
图表模板保存失败	Could not save chart template
券商未提供合约上限	The broker has provided no contract limit
券商基础规则未设置固定合约上限	The base rules contain no fixed contract limit
账户读取失败	Could not load the account
账户列表不可用	Account list unavailable
账户不存在或不唯一	Account missing or not unique
个人 API 的账户数据；行情来自 {0}。交易权限由个人密钥及 Hyperprop 账户授权决定。	Account data from the personal API. Market data comes from {0}. Trading depends on API key and Hyperprop account permissions.
账户类型未提供	Account type unavailable
正在同步 Hyperprop 账户	Syncing Hyperprop account
{0} · 行情 {1}	{0} · Data {1}
Hyperprop 同步失败，持仓或订单状态未确认	Hyperprop sync failed. Positions and orders are unconfirmed.
Hyperprop 账户已同步 · 交易权限以密钥和账户授权为准	Hyperprop account synced. Trading depends on key and account permissions.
交易结果待核对，请到 Hyperprop 核对后重新连接	Trade result unverified. Check Hyperprop and reconnect.
账户未授权	Account unauthorized
订单日志读取失败，请刷新或在 Hyperprop 核对。	Could not load order history. Refresh or check Hyperprop.
Hyperprop 连接已关闭	Hyperprop connection closed
请核对 Hyperprop 到期合约；报价来自 {0}，成交以 Hyperprop 为准	Verify the dated contract in Hyperprop. Quotes come from {0}. Hyperprop handles execution.
本单将作为仅减仓单提交；持仓减少后可能被缩量或取消	This is a reduce-only order. It may shrink or cancel when the position decreases.
挂单修改正在验证	Order change is being verified
Hyperprop 账户状态未确认	Hyperprop account state unconfirmed
持仓已结束或未同步	Position closed or unsynced
持仓数量无效	Invalid position quantity
订单已结束或未同步	Order ended or unsynced
持仓或保护单关系已变化	Position or protective link changed
每次只能修改一条止盈或止损	Change one stop-loss or take-profit at a time
合约规格未确认	Contract specifications unverified
该保护由多张订单组成，请在 Hyperprop 中逐项移除	Protection uses multiple orders. Remove them individually in Hyperprop.
Hyperprop 主界面交易正在验证，当前只读	Hyperprop trading is being verified. Read-only for now.
当前密钥没有交易权限	The API key lacks trading permissions
账户状态未确认，请在 Hyperprop 核对	Account status unconfirmed. Check Hyperprop.
交易请求标识无效	Invalid request ID
服务器状态同步失败，本次未发送交易请求	Sync failed. No trade request was sent.
交易参数无效	Invalid trade parameters
保护操作已发送，但最终状态未确认；请到 Hyperprop 核对后重新连接	The protective action was sent but final status is unknown. Check Hyperprop and reconnect.
未配置原生登录窗口	No native sign-in window is configured
请在官方网页中登录	Sign in on the official website
无法打开官方登录窗口	Could not open the official sign-in window
官方登录尚未完成或会话无效	Official sign-in was incomplete or the session is invalid
系统凭据存储操作失败	System credential storage operation failed
登录状态保存失败，当前连接仍可使用。请检查设备存储后重试。	Could not save sign-in. The current connection is still active. Check storage and try again.
无法读取保存的登录信息，请重新登录或清除已保存登录。	Could not read saved sign-ins. Sign in again or clear the saved entries.
保存的登录信息已损坏，原文件未覆盖。请重新登录或清除已保存登录。	Saved sign-in data is damaged. Sign in again or clear the saved entries.
登录已过期，请重新登录	Sign-in expired. Sign in again.
正在恢复 {0} 已保存登录…	Restoring saved {0} sign-in…
{0} 连接超时，已保留登录，可重试恢复	{0} timed out. The sign-in was retained and can be restored again.
{0} 授权已失效，请重新登录	{0} authorization expired. Sign in again.
{0} 服务器地址已变更，请重新登录	{0} server address changed. Sign in again.
{0} 登录被拒绝：{1}	{0} sign-in rejected: {1}
{0} 暂时无法连接，已保留登录，可重试恢复	{0} is unavailable. The sign-in was retained for another attempt.
清除已保存登录失败，请重试。	Could not clear saved sign-ins. Try again.
浅色	Light
深色	Dark
跟随系统	System
图表网格	Chart grid
图表背景	Chart background
面板背景	Panel background
页面背景	Page background
上涨K线主体	Up candle body
上涨颜色	Up color
下跌K线主体	Down candle body
下跌颜色	Down color
上涨K线影线	Up candle wick
上涨K线边框	Up candle border
下跌K线影线	Down candle wick
下跌K线边框	Down candle border
亏损数字	Loss values
盈利数字	Profit values
主要文字	Primary text
主题强调色	Accent color
次要文字	Secondary text
止损线	Stop-loss line
止盈线	Take-profit line
主题设置无法读取，已使用默认主题。	Could not read theme settings. Default theme is in use.
主题保存失败，请检查存储后重试。	Could not save the theme. Check storage and try again.
右肩	Right shoulder
头部	Head
左肩	Left shoulder
该绘图不是多头或空头仓位	The drawing is neither a long nor a short position
绘图或合约数据不完整	Missing drawing or contract data
绘图价格无效	Invalid drawing price
绘图价格不符合合约最小变动单位，请先调整绘图	The drawing price does not match tick size. Adjust the drawing first.
止盈止损须位于入场价的正确两侧	SL and TP must be on the correct sides of entry
绘图风险金额或每跳价值无效	Invalid drawing risk amount or tick value
绘图计算手数超出合约允许范围，请调整风险或止损距离	Calculated size exceeds the contract range. Adjust risk or stop distance.
合约尚未解析，暂不能创建挂单	The contract is unresolved. Working orders are unavailable.
关闭{0}	Close {0}
切换交易账户	Switch trading account
点右上方账户栏。「选择账户」切换已连接的平台登录，「子账户」选择该登录下的交易子账户。	Use the account bar to select a connected broker sign-in and one of its subaccounts.
用上方账户栏切换已连接的平台登录和交易子账户。	Use the account bar above to switch broker sign-ins and trading subaccounts.
顶部「平台」切换已连接的登录，「子账户」选择该登录下的交易子账户。两处显示当前选择。	Platform selects a connected sign-in, and Subaccount selects the trading account for it.
行情与自选	Market watch and watchlist
从右侧打开「行情」。	Open Market Watch from the right side.
打开导航栏的「行情」。	Open Market Watch from navigation.
点 + 搜索并添加品种，点铅笔编辑自选。刷新按钮会重新核对自选中连续合约的报价月份。	Use + to find and add symbols and the pencil to edit the watchlist. Refresh checks the dated contracts for continuous quotes.
周期与 Range K	Intervals and Range charts
点 1m、5m 等切换时间周期，周期菜单可管理收藏。	Select a time interval such as 1m or 5m. Manage favorites in the interval menu.
Range 按价格范围成柱，10r 表示 10 个最小价格跳动。可选预设值，也可自定义。	Range bars use price movement. 10r is 10 ticks. Choose a preset or enter a custom range.
支持 Range 的行情源可按价格范围成柱，10r 表示 10 个最小价格跳动。	Range data sources build bars from price movement. 10r is 10 ticks.
图表工具	Chart tools
顶部可切换图表样式、管理指标和图层。「布局」设置同一标签页显示几张图，也可设置实时分屏同步。回放与图表全屏也在这一栏。	The top bar controls chart style, indicators and layers. Layout sets the number of charts and their synchronization. Replay and fullscreen are also here.
绘图工具	Drawing tools
在图表左侧打开绘图工具。展开分类可选择工具，点工具旁的星标可加入收藏。	Open drawing tools on the left. Expand a category and use the star next to a tool to favorite it.
收藏工具栏	Favorites toolbar
点绘图工具旁的星标后，可在图上的收藏栏快速使用。拖动收藏栏的手柄可换位置。	Star drawing tools to use them from the chart's favorites toolbar. Drag the handle to move it.
图表标签页	Chart tabs
点顶部 + 新建标签，点标签切换整套图表，左右拖动可排序。每个标签可保留自己的品种、周期和分屏。	Use + to add a tab. Click a tab to switch layouts and drag to reorder. Tabs keep their symbols, intervals and split layouts.
弹出与收回标签	Detach and dock tabs
新建第二个标签后，点弹出图标或拖离标签栏，把布局移到独立窗口。点独立窗口的「收回标签」可返回主窗口。	After adding a second tab, choose Detach or drag it away from the tab strip. Dock tab returns it to the main window.
展开与收起面板	Expand and collapse panels
紧凑窗口导航	Compact navigation
用导航栏切换账户、行情、图表和设置。	Use navigation to switch among Account, Market Watch, Chart and Settings.
最右侧图标用来展开或收起行情、下单、持仓、分析等面板。底部箭头展开或收起交易区，齿轮打开设置。	The icons on the right toggle panels. The bottom arrow toggles trading panels. The gear opens Settings.
展开列表，选择一个或多个支持回放的连续合约。多选时，最早日期以所选品种都可用的历史为准。	Choose one or more continuous symbols with replay data. The earliest date depends on coverage shared by all selected symbols.
选择回放日期	Choose replay dates
填写起止日期，或点「随机开始」生成日期。准备好后点「开始回放」。	Enter start and end dates or choose Random start. Select Start replay when ready.
回放时间	Replay time
时钟显示回放推进到的历史时间。分屏图表共用这个时间。	The clock shows historical replay time. Split charts share that time.
播放和单步	Play and step
点播放或暂停控制自动推进，点右侧箭头按当前步长推进一次。	Play or pause automatic replay. The right arrow advances one step.
速度和步长	Speed and step interval
倍速控制自动推进的快慢，步长控制每次推进多少历史时间。回放控制栏也可收起或浮动。	Speed controls how often replay advances. The step interval controls how far it advances each time. Replay controls can collapse or float.
回放布局	Replay layout
在「布局」选择分屏。各图可选择不同品种和周期，共用回放时间。将图表移到更早的时间可继续加载历史。	Use Layout for split charts. Each chart can have a different symbol and interval. Scroll left to load earlier history.
重新开始与保存	Restart and save
点「重新开始」可选择是否保存本次记录，再回到原选定的开始日期。	Restart lets you save this session and return to the original start date.
认识主界面	Explore the workspace
快速查看图表、自选、绘图和工作区常用入口。	Find quick access to charts, watchlists, drawings and workspaces.
上一步	Previous
下一步	Next
完成	Done
多头持仓 {0} 笔	{0} long positions
空头持仓 {0} 笔	{0} short positions
入场挂单 {0} 笔	{0} working entries
止损单 {0} 笔	{0} stops
止盈单 {0} 笔	{0} targets
关联待确认 {0} 笔	{0} links pending
无持仓或挂单	No positions or working orders
券商月份历史来源已改变，请重新开始回放	The broker changed the dated history source. Restart replay.
券商原始月份历史已修订，请重新开始回放	The broker revised source history. Restart replay.
"""

private val additionalMessages = """
(UTC{0}) {1}	(UTC{0}) {1}
检查并{0}	Review {0}
检查并模拟{0}	Review simulated {0}
模拟买入	Simulated buy
模拟卖出	Simulated sell
{0} 自动平仓未完成，请检查券商持仓和挂单。	Automatic flatten for {0} did not complete. Check positions and working orders at the broker.
{0} 自动平仓被中断，结果待核对，请检查券商持仓和挂单。	Automatic flatten for {0} was interrupted. Verify positions and working orders at the broker.
将清理 {0} 的 Tradovate 连续合约派生缓存。实际月份行情保存在原缓存中。	Clear the Tradovate continuous history cache for {0}. Dated-contract candles stay in their original cache.
将清理所有品种的 Tradovate 连续合约派生缓存。实际月份行情保存在原缓存中。	Clear the Tradovate continuous history cache for all symbols. Dated-contract candles stay in their original cache.
将清理 {0} 的 Tradovate 本机 K 线缓存及所有标签页中的 Tradovate 图表，包含各周期、时段和 Range。已关联的连续合约与当前月份也会一并清理，已打开的图表将重新加载。	Clear local Tradovate candles and charts for {0} across all tabs, including all intervals, sessions and Range. Linked continuous and dated data will also be cleared. Open charts will reload.
将清理所有品种的 Tradovate 本机 K 线缓存及所有标签页中的 Tradovate 图表，包含各周期、时段和 Range。已关联的连续合约与当前月份也会一并清理，已打开的图表将重新加载。	Clear local Tradovate candles and charts for all symbols, including all intervals, sessions and Range. Linked continuous and dated data will also be cleared. Open charts will reload.
止损价（预估）	Estimated stop-loss price
止盈价（预估）	Estimated take-profit price
已加载	Loaded
最小化	Minimize
最大化	Maximize
还原	Restore
本机历史缓存	Local history cache
当日盈亏	P&L today
查看详情	View details
常规时段	Regular hours
电子时段	Electronic hours
手续费	Fees
账户余额	Account balance
实时行情	Live market data
每日成交量换月	Daily volume rollover
突破	Breakout
模拟交易	Simulated trading
切换语言	Switch language
历史缓存	History cache
行情来源	Market data source
"""
