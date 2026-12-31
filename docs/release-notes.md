# Unreleased

## 简体中文

- 风控禁止开仓时，桌面下单面板保留手数、止盈止损和模板。下单按钮置灰并显示“风控已禁止下单”。符合原有规则的减仓和平仓仍可操作。
- 常用模板按账户和品种保存，可直接点击切换。模板不保存方向和具体价格。图表最高价、最低价沿虚线标在右侧价格轴。
- 桌面下单和撤单提示区分已受理、部分成交、已成交和已撤单等状态。TDV 和 Rithmic 未成交且未关联保护单的普通入场挂单可同时调整价格和数量。
- 启动复制时优先提示当前需要处理的一项。连接就绪后可选择合约、填写各账户的 Mini 与 Micro 换算比例。详细检查和规则默认收起，自动平仓和无止损风险在确认前显示。
- 复制组支持批量添加跟随账户。平仓确认显示处理范围、持仓和挂单数量，默认跳过已暂停的跟随账户。
- 桌面下单面板移除交易预览卡和按数量或比例减仓入口，保留整仓平仓。打开下单面板后，图表仅在当前账户的对应合约空仓时显示新单预览。拖动止盈止损时恢复原有简短提示。
- 复制组设置按基本信息、复制规则和跟随账户分区。底部显示整组上限及限制账户，打开额度明细可查看各账户变动。编辑时沿用已有试算结果。
- 桌面端正常退出时会等待最后一批复制日志写入。重新启动后先显示最新一页，再在后台加载历史记录，加载完成后即可导出 CSV。写入短暂失败时会保留待保存的记录并重试。
- Rithmic 分钟 K 线在收线后核对价格和成交量，断线或数据不全时只保留待核对时间。升级后自动复核旧缓存，分钟数据修正后同步更新受影响的大周期和常规时段图表。
- 同一 Rithmic 连接的分屏合并重叠复核请求，连续空回报时逐步延长重试间隔。导出 API 日志时，若有 K 线诊断事件，压缩包会包含脱敏的 `rithmic-candles.csv`。
- Rithmic 普通同向市价加仓后，UniTrading 会在成交记录和净仓一致时，按实际持仓量调整原先足额覆盖的止损和止盈，保留原价格。分批成交时按已成交数量调整。保护单只覆盖部分仓位或归属不清时不会自动扩大。
- 桌面复制交易在主账户平仓后会持续核对持仓与成交。跟随账户的保护单晚到时，会核对归属，将已确认超出净仓的保护单缩至实际剩余数量。平仓回执不明时不会重复提交。
- 同一登录下按账户核对复制指令。已受理的关联保护单改量不会单独阻塞该持仓的复制平仓。断线后短时间内原连接恢复时，只有主账户平仓成交明确、跟随仓位和成交记录未变化才自动平掉原复制残仓。主动暂停的账户不参与，恢复复制仍需手动确认。
- 桌面端可通过「复制」标签旁的弹出按钮或拖出标签，在独立窗口查看和管理复制组。再次点击右侧「复制」可找回窗口。关闭独立窗口或将标签拖回主窗口可收回页面，运行中的复制不中断。
- 交易和回放新设快捷键仅支持单键，不能包含 Shift、Alt、Win 或 Ctrl。已保存的组合键可在原动作上继续使用，改绑或删除并保存后无法重新添加。内置快捷键保持不变。
- 桌面复制页集中显示复制组、账户盈亏、持仓与保护覆盖。可筛选异常账户，在下方切换跟单订单、当前持仓、保护挂单和执行日志。盈亏按账户当日回报汇总，包含独立交易。缺少回报时显示「—」。
- 桌面指标库支持按名称、简称或作者搜索。可置顶自己的脚本、查看最近使用和当前图表，浏览内置指标、开源 Pine 和社区指标。预览使用模拟数据。
- 可批量导入本地 Pine 文件或粘贴源码，选择仅保存或同时添加到图表。复制页、指标库和导入窗口沿用主界面的主题配色。
- 「继续绘图」图标改为铅笔配回环箭头。连续绘制时不再反复弹出编辑栏，跨屏换工具也能保持连续模式。工具栏的测量尺可连续使用，Shift 临时测量仍只生效一次。插入图片可一次撤销，取消选图不留空白对象。

- 分屏绘图时，先从工具栏或收藏栏选择工具，直接在任意图格落笔即可。多点图形由第一笔确定所属图格。开启「继续绘图」后，可以在不同图格连续画图，沿用原有绘图同步设置。
- 切回标签页或重连时，订单流会保留同一合约、同一交易日已收到的逐笔数据。回补期间提示数据状态，已确认的区间会复用。TDV 历史分页超时后，额度允许时自动重试一次。可在订单流设置中选择「复制订单流诊断日志」。

- 在「设置 → 外观与图表 → 按布局设置」开启「高低点标记」，可在 K 线、气泡图和足迹图中查看可见范围的最高价和最低价。每个图格可单独设置，也可应用到全部已打开图格。
- 桌面分屏时按住 Alt 并单击图格，可临时放大该图格。再次按住 Alt 单击可恢复原布局。拖动价格轴缩放更快，拖动止盈止损时十字线跟随预览价格。
- 可关闭图表上的 Pine 日志提示，之后仍能从「Pine 性能」查看日志。
- 将分屏切换为订单流后，原 K 线图上的指标不再占用额外行情订阅。其他图格仍使用的行情会继续保留。
- 订单流中的 Pine 指标可通过 `request.security` 读取当前券商提供的其他品种，例如在 NQ 图上读取 `ES1!`。多个分屏共用行情订阅，只使用当前交易日内、截至订单流当前时间的 K 线。
- 优化 Pine 数值数组的高低点扫描，减少 SMT 指标在单根 K 线上的计算量。脚本计算上限保持不变。
- 首次分屏时，新图格复制第一屏的图表或订单流模式、指标参数、图例、副图高度和折叠状态。之后各屏可独立修改，重新打开已保存布局时按各屏的记录恢复。同一合约的订单流图格共用逐笔行情。
- 桌面「复制」改为独立标签页。可搜索复制组，按合约对照目标持仓、实际持仓和止损覆盖，查看额度、执行统计并导出筛选后的本组日志。关闭标签页后，运行中的组会继续复制。复制仍在测试中，请勿使用实盘账户。
- 从标签栏「＋」新建订单流时，直接在新图表中加载订单流，沿用图表工具栏、绘图栏、分屏、交易区和拆窗操作。右侧的「订单流」仍只切换当前图格。

- 修复桌面复制交易在 TDV（含 FundedNext）主账户撤单后仍提示有在途委托的问题。核对撤单、成交与仓位后自动清除对应提示。回报不全时显示待核对的委托编号，支持同步账户后重试。暂停的组仍需手动恢复。
- 桌面复制交易运行中按合约核对主从净仓。主账户空仓后，自动平掉跟随账户已确认的残仓，保留主账户入场挂单。子账户从第三方独立开仓也会自动平仓，包括复制范围外的合约。同合约同方向仅减掉超出复制目标的手数，核对后继续复制。请使用专用模拟账户。
- 复制倍数最低为 1，原有低倍数配置需要手动修改。批量平仓默认跳过已暂停账户，可勾选仅本次纳入。改量后的额度按回报核对，实盘余额变化后的可新增量与总额度分开显示。额度缓存损坏时保留复制组和风控互斥。
- 新增各账户成功率、跨通道耗时、按操作类型的统计、不利滑点和已匹配净盈亏差。支持按主成交查看跟随结果，CSV 记录合并成交编号和未跟原因。
- 桌面复制交易在减仓被明确拒绝后保留已有持仓的保护与平仓管理，不重复提交同一目标。平仓回执不明且无法确认成交归属时暂停核对。主动暂停的账户不跟随任何交易操作。
- 断线后可对照最近持仓与当前挂单、保护和新见成交，核对后手动恢复。不会自动补跟旧仓。复制组支持设置开仓延迟和报价偏离上限，默认为 2000 毫秒和 4 跳。同一账户内排队的平仓、撤单与止损操作优先。
- 刷新额度保留手动上限。可查看 Mini 和 Micro 的限制账户、券商与本地额度。拒单按原因处理，避免无关缓存失效。
- 复制标签页增加持仓偏差、止损覆盖、耗时统计和分级提醒。日志可按账户、合约、日期和成交编号筛选，默认在本机保留 30 天内最近 5000 条。可在设置中导出结构化 CSV。复制交易仍处于测试期，请仅使用模拟账户。

## English

- When risk controls block entry, the desktop ticket keeps its inputs and presets. The disabled submit button explains the restriction. Existing rules for reducing and closing positions still apply.
- Save and switch order presets per account and product. Presets exclude the side and absolute prices. Chart highs and lows now have dotted guides and labels on the right price axis.
- Desktop notices distinguish acceptance, partial fills, fills and cancellations. On TDV and Rithmic, eligible unfilled entry orders without linked exits can be edited for both price and quantity.
- Copy startup shows the next issue to resolve, then contract selection and per-account Mini to Micro ratios. Detailed checks are collapsed by default. Warnings about automatic closing and copying without a stop remain visible before confirmation.
- Add multiple followers at once. The Copy close dialog summarizes affected accounts, positions and orders. Paused followers are excluded by default.
- Removed the duplicate desktop order preview card and the quantity and percentage close controls. Full close remains available. With the ticket open, the chart shows the draft when the account is flat on the selected contract. The original compact stop and target drag readout is back.
- Copy group settings now separate account information, rules and followers. The footer highlights the group limit and the limiting account. Open the breakdown to compare individual limits using cached estimates.
- The desktop app waits for the last batch of Copy logs on normal exit. On restart, the newest page appears while older entries load in the background. CSV export becomes available once all pages have loaded. Pending entries survive transient write failures and are retried.
- Rithmic checks minute prices and volume after the close. Unconfirmed bars retain only a timestamp for recovery. Older caches are rechecked automatically, and minute corrections invalidate affected longer intervals and regular-session charts.
- Charts on the same Rithmic connection share overlapping review requests and back off after empty replies. API log exports include a redacted `rithmic-candles.csv` when candle diagnostics are available.
- After a regular Rithmic market order adds to a position, UniTrading resizes existing full-coverage stops and targets once the fills match the net position. Partial fills adjust coverage as they arrive. Prices stay unchanged. Partial or ambiguous protection is never scaled up.
- Desktop Copy keeps checking positions and fills after a leader exits. It rechecks late protective orders and reduces verified oversized legs to the remaining position. A close with an uncertain outcome cannot be sent again while unresolved.
- Copy checks pending commands by account within each login. An acknowledged resize of a linked protective order no longer holds up its position’s exit. After a brief disconnect, Copy can close an unchanged, verified follower position once the leader’s exit fills are confirmed. Paused followers are excluded. Resuming Copy still requires confirmation.
- Open Copy in its own desktop window using the pop-out button or by dragging its tab out. Click Copy on the rail to bring the window forward. Close the window or drag the tab back to dock it. Active groups continue copying.
- New trading and replay shortcuts use a single key without Shift, Alt, Win or Ctrl. Saved combinations still work on their original actions. Once a change or removal is saved, the old combination cannot be reassigned. Built-in shortcuts are unchanged.
- Desktop Copy shows group and account P&L, positions and protective coverage. Filter accounts with discrepancies and switch between copied orders, positions, working protection and logs. Daily totals include independent trades. Missing amounts appear as a dash.
- Search the desktop indicator library by name, abbreviation or author. Pin personal scripts, review recent and active indicators, and browse built-ins, open Pine scripts and community listings. Previews use simulated data.
- Import multiple Pine files or paste source code. Save scripts for later or add them to the chart during import. Copy, the indicator library and the import dialog follow the main window’s theme.
- Stay in drawing mode now shows a pencil with a repeat arrow. Repeated drawings leave the canvas clear of floating editors, even when switching tools across panes. The ruler can repeat, while Shift still measures once. Inserting an image takes a single undo step and cancelling the picker leaves no placeholder.

- Select a drawing tool from the toolbar or favorites and start drawing in any split pane. The first point anchors the drawing to that pane. Keep Drawing lets you move between panes for successive drawings without changing sync settings.
- Order flow retains available prints for the same contract and trading day across tab changes and reconnects. Recovery reuses confirmed intervals and flags gaps. TDV retries a timed-out history page once when the request budget permits. Use Copy order flow diagnostics in order flow settings to share the recent event log.

- Turn on High and low markers under Layout settings to label the extremes of visible candles, bubbles and footprint bars. Change one pane or apply the setting to all open panes.
- Alt-click a desktop chart to fill the split workspace. Alt-click again to restore the layout. Dragging the price axis zooms faster, and the crosshair follows the preview price while dragging stops or targets.
- Dismiss the Pine log shortcut and reopen the logs from Pine performance.
- Switching a split pane to order flow releases the hidden chart’s indicator requests while retaining any feeds in use by other panes.
- Order flow Pine indicators can use `request.security` to read other symbols in the broker catalog, such as `ES1!` on an NQ chart. Panes share subscriptions and use bars from the current trading day up to the tape clock.
- Faster numeric array scans reduce per-bar work for SMT indicators. Existing script limits still apply.
- New split panes start with the first pane’s chart or order flow mode, indicator inputs, legend, study heights and collapsed studies. Edit each pane independently and reopen saved layouts with those edits intact. Order flow panes for the same contract share one trade feed.
- Desktop Copy opens in its own tab. Search groups, compare target positions, actual positions and stop coverage by contract, inspect limits and execution metrics, and export filtered group activity. Closing the tab keeps active groups running. Copy is in testing. Please use demo accounts only.
- The desktop tab bar’s + menu now opens order flow in a new chart workspace with the usual toolbar, drawing tools, split layouts, trade panel and window controls. The side rail still switches only the selected pane.

- Fixed a stale desktop Copy warning after a leader canceled a TDV order, including on FundedNext. The warning clears when the cancellation, fills and positions agree. Incomplete reports show the affected order ID so you can sync the account and retry. Paused groups still require manual resumption.
- While desktop Copy is running, verified residual follower positions are closed per contract after the leader is flat. Leader entry orders remain in place. Independent positions opened elsewhere also close automatically, including contracts outside the selected pairs. For same-direction additions only excess size above the copy target is reduced. Copying continues after verification. Use dedicated simulated accounts.
- Multipliers below 1 require manual revision. Bulk exits skip paused followers by default, with a one-time opt-in. Edited quantities are reconciled against broker reports. LIVE estimates distinguish additional size from total limits. A damaged limit cache no longer removes follower bindings or risk exclusions.
- Review completion rates, channel and action timing, adverse slippage and matched realized net differences. Inspect follower results per leader fill and export combined source IDs and skip categories.
- Desktop Copy keeps managing verified protection and exits after a definite reduction rejection without replaying that target. Ambiguous exits without verifiable fill ownership require review. Manually paused followers remain untouched.
- Compare positions, working orders, protection and newly observed fills after a disconnect. Resume manually without replaying old entries. Entry delay and quote drift limits default to 2,000 ms and four ticks. Queued exits, cancellations and stop updates have priority within each account.
- Refreshing a broker estimate preserves manual ceilings. Inspect broker and local limits, including which members constrain Mini and Micro orders. Rejections invalidate only relevant estimates when the cause is known.
- Review position differences, stop coverage, execution times and alert severity. Filter the local activity log by account, contract, date or fill ID. The default history holds up to 5,000 events from the last 30 days. Export structured CSV in Settings. Copy remains experimental. Use simulation accounts only.

# v2.2.0

## 简体中文

- macOS 分别提供 Apple 芯片（arm64）和 Intel（x64）版本。应用内更新按运行架构匹配安装包。两个版本均采用本地签名，未经 Apple 公证。
- iOS 提供包含小组件的未签名 IPA，安装前须为主应用和小组件分别签名。
- 五个发布包均内置 ES、NQ、GC、CL、MES、MNQ、MGC 和 MCL 的 1 分钟及日线回放档案，共 16 份。分钟线截至 2026 年 12 月 2 日，完整日线截至 12 月 1 日。
- 普通图表和订单流新增「文本框」与「锚定文字」。可拖出框宽或拖动右侧方块调整宽度，文字自动换行。锚定文字随窗口大小调整位置，平移、缩放 K 线时保持原位。
- 文字、文本框和锚定文字支持 Enter 换行、Ctrl+Enter 或单击框外保存、Esc 取消。绘图文字和模板可设置字体及段落对齐方式。
- 在「子账户风控 → 手数与品种限制」中，可将最大持仓硬冻结到下一交易日或下周一。到期前无法更改或清空上限，仍可减仓、平仓、撤单和修改禁用品种。此限制仅在本机生效。
- Pine 每个指标可同时读取最多 16 组品种与周期数据，其中同周期和低周期合计最多 8 组。引擎跳过结果全部闲置的纯行情元组请求，减少多周期指标的行情订阅。
- 普通 K 线和订单流之间的十字光标在首根 K 线之前、末根 K 线之后继续同步。时间超出另一屏的显示范围时，边缘标注时间和方向，不移动图表。留白处不生成 K 线或成交。
- 订单流气泡图、网格和足迹图的主绘图区沿用当前布局的水印开关，显示本图品种和周期。
- 同时打开多个云布局时，保存和重新加载只处理目标标签页及其分屏的图表视图、品种、价格轴和交易时段。切换标签页后，过期的加载结果不会覆盖当前布局。
- 普通图表和订单流共用文字模板。选中绘图，点击「文字模板」即可新建、编辑、排序、收藏和删除。收藏后可从浮动工具栏直接应用。可选择仅替换内容、同时应用文字格式或再应用线条样式。本机模板保存在设备上，登录社区后可复制到云端并跨设备使用。
- 水平线、射线、趋势线、垂直线和通道等支持九宫格文字定位与间距调节。选择「自动」沿用原来的定位方式。文字中可插入价格、日期、品种及周期，价格和日期取自首个锚点，品种和周期跟随当前图表。
- 改善桌面标签页切换，点击时轻微移动鼠标也能选中标签页。拖动排序和拆窗仍然可用。
- 缩放或平移订单流气泡图时，主图、CVD、Delta 和底部时间轴沿用同一组时间刻度，右侧留白不再导致网格错位。
- 新增分屏时，首次打开的窗格从第一屏复制品种和指标。各屏可以单独修改，重开时保留已保存的配置，包括主动清空的指标列表。已开启的品种和周期同步继续生效。
- 普通 K 线和订单流气泡图根据价格、买卖报价和字体宽度预留价格轴空间，避免分屏时标签末位被截断。相同到期月的 NQ 与 MNQ 等对应合约可以双向同步十字光标价格，其他品种仍按时间联动。
- 订单流气泡图和足迹图左上角采用普通图表的图例，显示品种、周期、市场状态、光标所在 K 线的价格与成交量、买卖报价和指标读数，支持折叠。足迹图为图例预留独立空间，气泡图的统计条会避开持仓和挂单标签。
- Rithmic 的 5 分钟 K 线收线后，只有原生数据与每分钟数据合成的开盘价、最高价、最低价、收盘价和成交量全部一致，才会写入可信缓存。升级后按时间自动复核旧记录，切换周期、重连及重启后继续补缺。
- 订单流气泡图的主图、CVD 和 Delta 副图沿用普通图表的分隔线和高度拖动方式。时间轴统一放在图表底部。
- 普通图和订单流分屏共用布局中的十字光标、时间和日期范围同步设置。左侧绘图工具跟随选中的窗格，收藏绘图栏可拖动并避开气泡统计栏。
- 限制品种的开仓面板变灰，仍可管理已有仓位和挂单。订单流副图折叠后保留分界线，气泡图自动价格轴在连续突破时预留空间。
- 普通图表和订单流气泡图默认用一条点线跟随最新 K 线的实时收盘价。打开「设置 → 外观与图表 → 按布局设置 → 显示 Bid / Ask」可切换为买一价和卖一价两条线。价格轴菜单也可切换。选中右屏后切换只影响右屏。点「应用到全部」可将当前模式一次性应用到所有已打开的窗格。下单和盈亏计算仍使用原有报价。
- 桌面普通图表和订单流的顶部工具栏随窗口宽度调整。标准和舒适模式都优先保留平仓与账户按钮。窗口较窄时，可从周期下拉菜单和「更多图表工具」使用收起的功能。
- 修复同一窗口内分屏图表的十字光标同步。光标移入时间图表两侧的留白后仍能联动，新 K 线到来或价格轴自动缩放时，其他分屏会跟随更新。平板切换分屏后拖动图表，不再残留上一次点按的光标。
- 桌面端的跨账户交易功能统一命名为「复制」，同步更新面板、设置、日志和帮助文档。复制规则与交易流程保持不变。
- 桌面和平板的订单流模板可以按品种自动加载，换月继续使用同一品种的设置。统一菜单层级、选中提示和触控样式。
- 登录后新增 Rithmic 品种时，若只收到最近的成交，订单流会自动重查早段。设置里可从开盘重新回补、管理本地模板和输入自定义手数。主图双击只切换窗格，持仓、止盈和止损价格跟随普通图表显示在价格轴上。
- 桌面和平板选中窗格后，点右侧「订单流」可在原位切换，再点一次恢复普通图表。分屏布局保持不变。点标签栏「＋」选择「打开订单流」可新建独立标签。支持足迹、成交量分布、Delta / CVD、逐笔成交和大单气泡。每个标签在本机记住周期、聚合间隔、各区气泡规则、透明度和副图布局。
- Tradovate 和 Rithmic 先显示实时与最近成交，再回补当前交易日的逐笔数据。桌面按合约、行情源和交易日复用缓存。
- 气泡支持跨价扫单和上针尖、下针尖、实体独立设置。悬停查看最高价、最低价、两端的末笔和同价合计张数、幅度、总量和笔数。气泡图可叠加左侧分布、价格标记和联动的 CVD 与 Delta 副图。
- 订单流沿用普通图表的时区、指标、绘图、右键菜单、草稿盈亏底色、价格轴标签和底部资金栏。可从图上编辑手数、提交草稿、调整保护价、撤单及平仓。点击盈亏即可切换金额和 ticks，与设置同步。
- 普通图表和订单流副图右上角的箭头可折叠或展开副图。鼠标悬停在箭头上或长按箭头可放大或删除副图。Delta 和 CVD 折叠后仍显示数值。折叠保留指标在主图上的绘制。隐藏会收起副图并隐藏该指标的全部绘制。

- 减少 Pine 绘图和读取矩阵行列时的临时内存分配。随附的 VA 成交量热力图只在最新柱重绘，修复历史加载超限、价值区遇到空档时循环卡住，以及成交量柱宽取整导致的 POC 标线偏移。
- 减少复杂 Pine 指标加载、盘中更新和收线时的历史页分配及状态复制。对于限制请求根数的指标，若目标行情和收线状态一致，开出新柱时可复用已核验的主图历史。
- 优化 Pine 指标历史加载。符合条件的跨周期数值结果可在本机重启后复用，切回近期品种或周期时会先校验历史再恢复计算。
- 对部分固定日内周期请求，历史修正、补柱和向前回放只重算受影响的尾段。安装无关的库或移动未被脚本读取的视口时减少重复计算。
- 扩充离线 Pine 库，支持导入 TradingView/ta 第 7 至 12 版及更多社区库的常用函数。指标与依赖库可分别使用 v5 或 v6 语义。缺少库时显示完整引用路径。
- 多张图表可按实际使用的库版本和源码共享编译结果。快速保存时保留源码行号变动后的输入设置。
- 加快多周期 Pine 指标的实时更新和收线计算，复用已确认的数据、周月线和部分函数计算结果。性能面板显示重算原因、请求耗时与缓存占用估算。
- 优化 Pine 低周期请求和自绘 K 线的实时更新，减少重复计算和内存分配。多图表可共享只读行情和预热历史。
- 优化密集标记和表格绘制。Pine 性能面板新增计算 P95、调度与准备时间、执行根数、缓存统计和受支持桌面环境下的内存分配量。
- 补充数组、填充、表格和周期函数的可选参数，修复跨周期收线及等待行情时盘中状态重复更新的问题。可按指标开启严格动态请求检查。
- 新增 Pine v5 指标导入检查、兼容模式和恢复原稿功能。开发者可分批导出 TA 对照脚本，定位到具体柱和结果列。
- Pine 指标新增公司资料、财报和分红字段，支持读取已提供的汇率、经济指标、财务数据、Quandl 和 Pine Seeds 数据。缺少数据时按脚本参数返回缺值或明确报错。
- 支持构造 Renko、Kagi、Line Break 和点数图标识。读取价格需要对应的非标准图行情。修复 VWAP 选择公司事件时在期货上中断的问题。

- Tradovate 和 Rithmic 图表新增周线。选择 1W 后，工具栏显示 W。电子时段按券商交易日期合并日线，常规时段单独汇总。日线修订会同步更新本周的价格和成交量。
- Rithmic 的 CME 电子盘日线改用各品种的交易日历和 12 小时图的行情合成。日线和周线可在原生日线接口不可用时加载。提前收市按实际时间收线，跨日暂停后继续同一交易日。日线收盘价取最后成交价，可能与结算价不同。
- 首次打开 Rithmic 1 分钟图时，订阅所在秒结束就回补开头的成交，优先合成后一次显示。回补较慢时先画出已收到的真实成交，补齐后整根替换。临时值仅用于显示。
- Rithmic 合成分钟线会记住已核对的收线，切换周期和重启后只复核未确认或有变化的部分。
- 修复 Rithmic 从 1 分钟切到 5 分钟等周期后，已收线的开盘价、最高价、最低价或成交量可能仍显示合成值的问题。图表先显示本地数据，再用对应周期的原生 K 线校准。迟到的分钟数据不会覆盖已校准的 K 线。
- Rithmic 图表在本机保存已确认的 K 线，重开时先显示历史，再补缺口。设置中的「图表 K 线缓存」同时显示 Tradovate 和 Rithmic 各自的根数上限。点选任一家即可调整上限、查看占用和清理缓存。桌面端导出的 API 日志增加 Rithmic 缓存命中与回补统计。
- 桌面和平板资金栏显示 Rithmic 当前登录近一小时的 API 请求次数。桌面端原有的「导出 API 日志」同时导出 Tradovate 和 Rithmic 的脱敏明细、接口和分钟统计，按券商区分。
- Rithmic 使用自选行情的实时成交在本地合成日内 K 线。多窗口共用行情，首次订阅时尝试通过秒线或逐笔历史补齐当前周期，收到官方收线后同步修正相关周期。

## English

- Separate macOS downloads are available for Apple silicon (arm64) and Intel (x64). In-app updates match the running architecture. Both builds are ad hoc signed and have not been notarized by Apple.
- The iOS IPA is unsigned. Sign both the app and its widget extension before installation.
- All five packages include 16 replay archives for ES, NQ, GC, CL, MES, MNQ, MGC and MCL. One-minute bars run through December 2, 2026 and completed daily bars through December 1.
- Charts and order flow now offer Text box and Anchored text. Drag to set the width or resize with the right handle. Text wraps automatically. Anchored text stays in place while you pan or zoom and adapts when the pane is resized.
- In Text, Text box and Anchored text, use Enter for a new line, Ctrl+Enter or a click outside to save, and Esc to cancel. Drawing labels and templates now support font and paragraph alignment choices.
- In subaccount risk settings, hard freeze the maximum position until the next trading day or Monday. The cap stays in place after it unlocks. You can still reduce or close positions, cancel orders and edit blocked symbols. The limit applies on this device only.
- Pine indicators can now request up to 16 symbol and interval pairs, including up to 8 at the chart interval or below. The engine skips unused tuples of raw market data to avoid unnecessary subscriptions.
- Linked crosshairs between candles and order flow now follow the pointer before the first bar and beyond the last. Off-screen times appear at the chart edge with a direction arrow. The view stays in place and empty slots contain no fabricated trades or bars.
- Bubble, grid and footprint price panes now use the current layout’s watermark setting to show their own symbol and interval.
- Saving or reloading an open cloud layout keeps chart views, symbols, price axes and trading sessions scoped to that tab and its panes. Stale responses cannot overwrite a different active layout.
- Charts and order flow now share text templates. Select a drawing and open Text templates to add, edit, reorder, favorite or delete entries. Favorites appear on the floating toolbar. Apply just the text, include its formatting or also apply the line style. Device templates stay local until you copy them to your community account.
- Position labels on horizontal lines, rays, trend lines, vertical lines and channels with nine alignment choices and adjustable spacing. Auto preserves the original placement. Insert dynamic price and date fields from the first anchor, or the symbol and interval of the current chart.
- Desktop tabs accept clicks with slight pointer movement while retaining drag-to-reorder and drag-to-detach.
- The order flow bubble chart, CVD, Delta and bottom time axis share time ticks when zooming or panning, including when there is empty space on the right.
- New panes copy the first chart’s symbol and indicators once. Each pane keeps its saved settings, even if you removed all indicators. Explicit symbol and interval synchronization still applies.
- Candlestick and order flow bubble charts reserve space for price and Bid/Ask labels based on text width. Matching mini and micro contracts such as NQ and MNQ now share crosshair prices in both directions for the same expiry. Unrelated instruments still share only the time.
- Bubble and footprint charts now use the standard collapsible legend in the upper left, with instrument, interval, session status, OHLC, volume, quotes and indicator values. The footprint legend has its own header. Bubble statistics move aside for position and pending order labels.
- Rithmic now saves a closed five-minute candle only when its prices and volume match the complete set of one-minute candles. Old entries are rechecked automatically.
- The order flow bubble chart uses the standard chart dividers and resize handles, with a shared time axis below the CVD and Delta panes.
- Order flow and regular charts share the layout’s crosshair, time and date range settings. The drawing toolbar follows the selected pane. Drag the favorites bar to reposition it clear of bubble statistics.
- Entry controls are greyed out for restricted symbols. Existing positions and orders remain manageable. Collapsed studies retain a divider, and the bubble chart leaves room for continuing breakouts.
- Regular charts and order flow bubble charts now follow the current candle’s close with a single dotted line by default. Turn on Show Bid / Ask in Layout settings or the price axis menu to show only the best bid and ask. Each pane keeps its own mode. Apply to all copies this choice once across open panes. Orders and P&L still use the original quotes.
- Desktop chart and order flow toolbars now adapt to the window width in both standard and comfortable modes. Account and flatten controls stay accessible. On narrow windows, use the interval picker and More chart tools to reach the remaining shortcuts.
- Fixed crosshair synchronization across split charts in the same window. Time-based charts stay linked in the margins and update when a new bar arrives or the price axis rescales. On tablets, panning after switching panes clears the previous tap.
- The Chinese desktop interface now labels copy trading as “复制” across panels, settings, logs and help. Copy rules and trade execution are unchanged.
- Desktop and tablet order flow templates follow the product across contract rolls. Improved menu hierarchy, selection feedback and touch controls.
- Order flow rechecks missing early trades when a newly added Rithmic symbol returns only recent prints. Reload from the open, save local templates and enter custom volume thresholds in settings. Double-clicking the price pane keeps the workspace visible. Positions and exits use the regular chart’s axis labels.
- On desktop and tablet, select a pane and click Order Flow on the right to switch it in place. Click again to restore the chart. The split layout stays intact. Choose Open order flow from the + menu for a separate tab. Each tab remembers its interval, aggregation, marker rules, transparency and pane layout locally. Footprints, volume profile, Delta / CVD, time and sales, and large trades share one workspace.
- Tradovate and Rithmic show live and recent prints while earlier trades in the current session load. Desktop caches are separated by feed, contract and trading day.
- Configure cross-price sweeps and wick and body markers. Hover to inspect traded highs and lows, last and total size at each extreme, range in ticks, volume and print count. Overlay a volume profile and view synchronized CVD and Delta panes below the candles.
- Order flow shares the chart time zone, indicators, drawing tools, context actions, draft shading, axis prices and account bar. Edit quantity, submit the ticket, adjust protection, cancel or close from the chart. Click P&L to change the shared money/ticks setting.
- Use the top-right arrow to collapse or expand a chart or order flow pane. Hover over the arrow or press and hold to maximize or remove the pane. Delta and CVD values remain visible when collapsed. Collapsing preserves the study’s price overlays. Hiding the indicator folds its pane and removes its plots from both areas.

- Reduced temporary allocations for Pine drawings and matrix rows and columns. The bundled VA heatmap now redraws on the latest bar, avoids hitting the historical work limit, advances across empty price rows and selects the POC by volume before rounding display widths.
- Reduced history allocations and state copying when loading, updating and closing bars for complex Pine indicators. Scripts with limited requests can reuse a verified chart prefix on append when target feeds and confirmation states match.
- Reduced work during Pine history loading. Eligible confirmed numeric requests can be reused after restart. Chart switches validate recent sessions against the current candles before reuse.
- Eligible fixed intraday requests now recalculate only the affected tail for recent corrections, gap fills and forward replay. Changes to unrelated libraries and unused viewport bounds trigger fewer recalculations.
- Added offline support for common functions from TradingView/ta releases 7 through 12 and more community libraries. Indicators and libraries can use different Pine v5 and v6 semantics. Missing dependencies now show their import chain.
- Charts reuse compiled scripts when the source and all imported libraries match. Quick saves retain Pine inputs after source lines move.
- Improved live updates and bar closes for multi-timeframe Pine indicators by reusing confirmed data, calendar bars and eligible function results. The performance panel now shows update reasons, request timing and estimated cache usage.
- Reduced repeated calculations and allocations for Pine lower-timeframe requests and custom candles. Charts on the same feed can share read-only market snapshots and warm-up history.
- Improved rendering of dense markers and tables. The Pine performance panel now shows P95 calculation time, scheduling and preparation time, bars evaluated, cache statistics and memory allocated in KiB on supported desktop runtimes.
- Added optional arguments for arrays, fills, tables and timeframes. Fixed cross-timeframe closes and duplicate intrabar state updates while waiting for data. Strict checks for dynamic requests are available per indicator.
- Added Pine v5 import checks, a compatibility mode and an option to restore the original draft. Developers can export TA reference scripts in batches and trace differences to a specific bar and output column.
- Pine indicators can read optional company metadata, corporate events, exchange rates, economic and financial series, Quandl and Pine Seeds snapshots. Missing data returns a missing value or raises a diagnostic according to the request options.
- Added Renko, Kagi, Line Break and Point & Figure ticker constructors. Reading prices requires the matching chart feed. A missing issuer event on a futures contract no longer interrupts VWAP.

- Tradovate and Rithmic now offer weekly charts. Select 1W to see W in the toolbar. Electronic hours use each provider's trading dates. Regular hours are aggregated separately. Revisions to daily prices and volume update the weekly candle.
- Rithmic CME electronic daily and weekly charts now share the hourly data behind the 12-hour chart and work without native daily bars. Each product’s trading calendar determines early closes and split sessions. The last traded price can differ from settlement.
- Rithmic 1-minute charts request the missing opening trades as soon as the subscription second ends. A fast replay produces one complete first candle. If replay lags, the chart previews actual trades until the complete candle replaces it. Preview values are for display only.
- Rithmic charts remember verified minute-based closes across interval changes and restarts. Only missing or changed bars need another check.
- Fixed Rithmic charts keeping incorrect prices or volume after switching from 1-minute to 5-minute or other locally aggregated intervals. Charts display local data first and reconcile closed bars with the requested interval. Late minute updates no longer overwrite a verified close.
- Rithmic charts restore confirmed candles locally and backfill gaps on demand. Chart candle cache settings now show the Tradovate and Rithmic limits together. Select either provider to change its limit, inspect storage or clear cached symbols. The desktop API log includes Rithmic cache hits and replay request counts.
- The desktop and tablet account strip shows the last hour of Rithmic requests for the current login. The existing desktop API log export now includes redacted Tradovate and Rithmic requests with separate endpoint and minute totals by broker.
- Rithmic now builds intraday candles from live watchlist trades and shares them across charts. When a subscription starts mid-bar, the client tries to recover earlier trades from second bars or tick history and applies official closing corrections across timeframes.

# v2.1.0

## 简体中文

本次更新增加了桌面本地COPY，优化整体UI，修复部分设备无法保存TDV账户密码BUG，新增帮助文档，新增交易日历服务端支持，优化交易分析，优化下单界面，新增子账户亏损冷静期。

### 桌面本地复制交易 · 测试功能

- 在右侧「复制」中建立复制组。TDV 和 Rithmic 支持同通道或跨通道跟随，可按相同手数或倍数跟随。**目前请仅使用模拟或测试账户。**
- 只跟随主账户确认后的新成交。主账户挂出、修改或撤销入场委托时不会复制该委托，也不会补跟历史成交。
- 可多选到期合约和已绑定的连续合约。连续合约按当前绑定月份执行，同一合约只跟一次。绑定发生变化时请重新核对选约。各合约共用组额度，面板会列出持仓、挂单、在途和剩余额度。
- 新组默认允许无止损成交，也可开启「必须设置止损才复制」。支持开仓后设置、修改或撤销止盈止损。加减仓后会核对保护单剩余数量与净仓是否一致。单项保护切换为双项保护时可能短暂无保护，请检查实际委托。
- 多组运行时可直接选择主账户。当前已是主账户时直接打开对应组。主从账户可以在「持仓对照」中切换，下方「订单详情」同时显示本组各合约的仓位、均价、止损、止盈和挂单。
- 主账户手动平仓遇到回执不明时，先核对持仓、成交和剩余委托。核实已平仓后继续跟随。结果仍不确定时暂停相关跟随，不重复发单。
- 跟随账户先触发止盈或止损时，该合约暂停跟随，不自动补开。「核对并恢复」按跟随账户和合约分别检查。空仓、无残留挂单、无未决委托且数据完整的合约可恢复。主账户尚有本轮持仓时，须等本轮结束后再跟随新开仓。手动暂停的组或账户保持暂停。
- 面板内可打开「交易指南」。从「设置 → 更多」可导出最近 250 条本机复制日志。

### 下单、持仓与风控

- 点击下单入口或订单编辑区即可在图表预览。可在图上拖动 SL，或在面板里拖动止损条。使用盈亏比止盈时，市价单拖动期间以开始拖动时的报价为参考，松手后按最新报价重算。拖动预览只修改草稿。
- 新开仓委托受理后立即显示下一笔默认预览，清除上一笔指定的止损止盈价格。拒单或回执不明时保留草稿，便于核对。
- 桌面交易面板分为持仓、挂单、成交和平仓记录。支持搜索合约、筛选方向、自选显示列和查看小计。资金栏精简为一行，点开详情可查看回撤、保证金和账户快照。本地模拟账户可按数量部分平仓。
- 子账户风控统一放在「设置 → 交易与风控」内。可选的「亏损后冷静期」默认关闭，按减仓或平仓后确认的余额降幅判断。冷静期间仍可撤单、平仓和收紧止损，已有挂单不会自动撤销。

### 图表、行情与工作区

- 时间周期和 Range K 改用网格选择。时间周期可以筛选收藏，Range K 按当前品种换算跳数与点数。图表开休市卡片显示交易时段和倒计时。
- 复制交易中的开平仓和拖动保护线不再自动改变价格轴范围。TDV 交易结果提示改为浮层，避免提示出现或消失时挤动图表。需要找回视野外的交易线时可重置图表。
- 软件激活后自动同步 24 个 CME Group 期货品种的电子交易日历，无需登录社区。支持提前收盘和分段交易。改进 Rithmic 休市时的历史行情读取，遇到历史服务不可用时可在图表重试。
- 绘图工具条可拖动并记住位置。支持组合图形、对象树文件夹、矩形预设和图上文字编辑。「图表可见性」可分别隐藏绘图、指标、持仓、交易记录与警报。隐藏警报标记不会关闭规则或通知。
- 桌面可选三档界面密度并调整右侧导航。优化行情栏、布局管理、主图放大和价格轴缩放，修复 Windows 托盘菜单中文显示问题。

### 分析、社区与帮助

- 桌面和平板按 CME 平仓交易日汇总已确认的交易，新增绩效分布、交易日历和数据核对。可按需补查缺失记录或预览并导入标准 CSV 对账单。本机分析记录保留 6 个日历月。
- 登录社区后，私人云端可同步上月及当月符合条件的平仓记录和交易日历，仅本人可见。可在「分析 → 数据核对」按子账户暂停或清除云端记录。
- 社区支持品种筛选、草稿、引用和个人主页。桌面可从交易历史生成单笔复盘、多笔复盘或每日战报，确认后才上传，初始仅自己可见。新增指标使用说明、版本关联和评分。
- 桌面和平板新增可搜索的离线帮助中心。桌面按 F1 可快速搜索，已绑定的 F1 交易快捷键优先。

### 平板与手机

- 平板支持多标签、布局模板和自适应侧栏。横屏从右侧下单，竖屏从底部下单，旋转时保留编辑内容。调整设置、警报、回放、指标和绘图菜单尺寸。
- 手机优化竖屏导航与横屏侧栏，收起订单区后仍能核对账户、合约和数量。Windows 和 Android 的 TDV 登录成功后可保留窗口 5 秒，方便确认保存密码，也可立即返回。

### 升级前请留意

- 本地复制交易仅限桌面。使用旧版合约转换、固定手数、固定风险或独立保护等配置的组，请重新核对并保存。暂停复制或退出软件不会自动撤单或平仓。
- 普通图表与回放的分屏布局默认只同步十字线，需要时可手动开启时间同步。绘图保留当前内容、撤销和重做，停止保存独立历史版本。

## English

### Desktop copy trading · Testing only

- Create groups across Tradovate and Rithmic accounts, using the same quantity or a multiplier. **Use simulation or test accounts only.** Copying follows newly confirmed fills. It does not replicate working entry orders or replay earlier fills.
- Select multiple dated or mapped continuous contracts. Trades use the currently mapped delivery month. Recheck changed mappings. The group shares a limit across positions, working orders and orders in flight.
- New groups allow fills without a stop by default. A stop can be required. Stops and targets can be added, edited or canceled after entry. Remaining protective quantities are checked against the net position after changes. Replacing a single protective order with a pair may briefly leave a position unprotected.
- Switch between leaders and followers from the position comparison. Order details keep all contracts in view. A manual leader close with an uncertain response is reconciled before pausing. Unresolved closes are never sent again automatically.
- A follower that exits first through a stop or target pauses for that contract without automatically reopening. Check & resume can clear a verified flat follower contract with complete data and no outstanding orders. If the leader still holds that position, copying waits for the next cycle. Manual pauses remain in place. The built-in guide and the latest 250 local log entries are available.

### Trading, charts and risk

- Drag a stop in the desktop chart preview or ticket. A market order with a reward-to-risk target uses a stable quote while dragging and recalculates on release. An accepted entry opens a fresh draft. Rejections and uncertain responses preserve the current one.
- Search and filter positions, working orders, fills and closed trades. Expand the compact funds bar for more details. Local simulation supports partial closes.
- Find subaccount controls under Trading & risk. The optional cooldown uses confirmed balance drops after reductions or closes. It starts disabled and leaves cancellations, exits and tighter stops available.
- Choose time or Range bars from a grid. Preview tick distances, filter favorites and check session countdowns. Trade lines and temporary notices no longer shift the desktop chart during common trading actions.
- Activation enables calendar updates for 24 CME Group futures products, including early closes and split sessions. Rithmic can retry historical data separately. Drawing groups, rectangle presets, on-chart text editing, independent visibility controls and desktop density settings are available.

### Analytics, community and mobile

- Desktop and tablet analytics group confirmed closes by CME trading day. Inspect gaps, backfill supported history or preview a CSV import. Local analytics retain six calendar months. Private sync covers the current and previous months after community sign-in.
- Create reviews from trading history and confirm before upload. Reviews start private. New community and private sync features require a compatible server. Search offline help on desktop and tablet.
- Tablets gain tabs, layout templates and a side or bottom ticket that retains edits across rotation. Phones get revised navigation and a clearer minimized ticket. Tradovate on Windows and Android allows time to confirm password saving after sign-in.

### Before upgrading

- Review groups using legacy sizing, conversion or independent protection rules. Pausing or exiting does not cancel orders or close positions. Copy trading is desktop only.
- Split charts sync the crosshair by default. Time sync is optional. Current drawings and undo/redo remain available, but separate drawing history is retired. Check local imports before clearing saved sign-ins.

# v2.0.0

## 简体中文

**一、下单界面**

- 新建订单支持显示实时点差及最小跳动数。
- 优化 Rithmic 可下单手数计算，修复部分 Micro 合约可下单数量偏小的问题，支持按子账户自动识别或手动设置 Mini / Micro 换算比例。
- 下单模板支持保存止损、止盈的输入方式，切换账户及重启后保持设置。
- 优化右键快捷下单，根据当前价格自动显示适用的限价方向。
- 优化订单确认、修改挂单及批量平仓界面。
- 移除独立 DOM 面板。

**二、账户管理**

- 合并交易平台与子账户选择器，简化账户切换操作。
- 支持跨自营公司搜索账户及置顶常用公司。
- 支持直接编辑账户别名及一键云端同步。
- 优化 Tradovate 登录与验证体验。

**三、图表与个性化设置**

- 新增图表顶部、底部百分比留白及右侧 K 线预留数量设置。
- 外观与图表设置支持按单项应用到所有已打开的布局及分屏。
- 重新整理全局设置与独立布局设置。
- 新增最高 2× 图表超采样，提升图表显示清晰度。
- 文字绘图工具支持直接在图表内输入和编辑。
- 支持快捷键保存当前布局。
- 设置界面新增搜索功能。

**四、Pine 指标性能与兼容性**

- 提升复杂指标首次加载速度。
- 优化跨品种、跨周期增量计算及复杂循环性能。
- 提升多指标运行及图表缩放、平移时的流畅度。
- 新增指标性能监测面板。
- 支持指标参数搜索、分组折叠及仅显示已修改参数。
- 增强 Pine Script v6 兼容性，支持平均 K 线（Heikin Ashi）数据请求。

**五、警报与成交音效**

- 支持单独隐藏每条警报的图表标记，保持后台监控及通知正常运行。
- 优化警报删除、价格修改及日志查看界面。
- 警报触发历史统一整合至警报日志。
- 成交音效支持原版音效、品种语音及自定义音效。
- 新增中英文女声播报，支持交易品种名称及成交方向。
- 支持分别设置开多、开空、止盈和止损音效。

**六、全新社区功能（删档测试）**

- 支持搜索、关注其他社区用户。
- 新增个人主页、社区动态及脚本展示，支持点赞、评论及收藏。
- 支持 Tradovate 和 Rithmic 子账户分享当日已实现盈亏。
- 新增盈利日榜，区分模拟考核与实盘账户，支持查看全部用户及已关注用户的排名，未经独立核验的盈利记录允许参与排名，并标注「暂未核验」。
- 自动记住上次的分享偏好，支持替换及撤回分享。

**七、移动端体验升级**

- 全新沉浸式横屏界面，扩大图表可视区域。
- 新增六种图表布局，最多支持三图同屏。
- 支持拖动调整分屏比例及双击放大单张图表。
- 新增左手、右手操作模式。
- 优化横屏账户、行情、设置及下单界面。
- 支持直接点击图表选择委托价格。

**八、桌面端更新机制**

- Windows x64 和 Apple 芯片 Mac 支持增量更新，减少重复下载。
- 更新部分二级菜单界面ui，直观展示更新内容、下载进度及节省的流量。
- 增量更新不可用时自动回退至完整安装包。

## English

**1. Order entry**

- The order ticket can display the live bid–ask spread in price units and ticks.
- Fixed understated order limits for some Rithmic Micro contracts. Each subaccount can detect the Mini/Micro ratio automatically or use a manually selected ratio.
- Order templates remember stop-loss and take-profit input modes across account switches and restarts.
- The chart context menu shows the applicable limit order side based on the current price.
- Improved order confirmations, working order edits and bulk position closing.
- Removed the standalone DOM panel.

**2. Account management**

- Switch platforms and subaccounts from a single selector.
- Search across prop firms and pin frequently used firms.
- Edit account aliases directly and sync them to the cloud in one click.
- Improved Tradovate login and verification.

**3. Charts and customization**

- Set top and bottom margins as percentages of chart height and specify the number of bars to leave on the right.
- Apply individual appearance and chart settings to all open layouts and split charts.
- Grouped global and per-layout settings separately.
- Supersampling up to 2× improves chart clarity.
- Add and edit text directly on the chart.
- Save the current layout with a keyboard shortcut.
- Search for settings.

**4. Pine indicator performance and compatibility**

- Reduced initial load times for complex indicators.
- Improved incremental calculations across symbols and timeframes and sped up complex loops.
- Improved responsiveness when running multiple indicators and zooming or panning charts.
- Added an indicator performance panel.
- Search inputs, collapse groups and show only modified inputs.
- Expanded Pine Script v6 compatibility to support requests for Heikin Ashi data.

**5. Alerts and fill sounds**

- Hide individual alert markers while monitoring and notifications continue.
- Improved alert deletion, price editing and log viewing.
- View trigger history in the alert log.
- Choose the original fill sound, instrument announcements or custom audio.
- Chinese and English female voices can announce the instrument and trade direction.
- Assign different sounds to long entries, short entries, take-profit fills and stop-loss fills.

**6. Community beta (test data will be reset)**

- Search for and follow community members.
- Browse profiles, posts and scripts. Like, comment and bookmark.
- Share today's realized profit or loss from Tradovate and Rithmic subaccounts.
- Daily profit rankings separate simulated evaluation accounts from live accounts. View everyone or just the people you follow. Eligible results that have not been independently verified are labeled “Unverified”.
- Sharing remembers your last choices. Replace or withdraw a shared result.

**7. Mobile experience**

- A new immersive landscape view gives charts more space.
- Choose from six layouts with up to three charts on screen.
- Drag dividers to resize charts and double-tap a chart to enlarge it.
- Choose left-handed or right-handed controls.
- Improved landscape layouts for accounts, quotes, settings and order entry.
- Tap the chart to select an order price.

**8. Desktop updates**

- Windows x64 and Apple silicon Macs support incremental updates to reduce downloads.
- Updated several submenus and made release highlights, download progress and data savings easier to see.
- The updater downloads the full package when an incremental update is unavailable.

# v1.9.7

## 简体中文

- 修复 Android 验证授权后加载交易界面时可能闪退的问题，键盘弹出时为激活按钮留出空间。Windows 托盘菜单优先使用支持中文的字体，缺少中文字形时显示英文。
- 桌面和平板可在“交易与风控”中选择浮动下单窗口或右侧展开，默认右侧展开，已有设置保持不变。手机设置顶部新增社区账户入口。
- 绘图设置中的“模板”菜单按工具列出云端和本机模板。可预览、另存、重命名或设置默认样式。
- 统一布局名称字体。云布局有改动时显示橙色铅笔，保存时显示进度圈，失败时显示红色感叹号。子账户别名同步移至子账户菜单的“别名管理”，加载时可预览并勾选要更新的子账户。
- 点击图表持仓、止损或止盈标签的盈亏数值，可在金额与 Ticks 之间来回切换，和设置中的盈亏显示同步。
- TDV 平仓回报不明确时，提示会跟随原子账户的状态更新。仍有同合约挂单、交易暂停或数据不完整时保留提醒。
- 全部平仓窗口汇总待处理的子账户、持仓与挂单。更新重置布局、Hyperprop 连接、社区登录、首次改密与授权信息界面。
- 设置中的“交易”更名为“交易与风控”。在同一页的“子账户风控”区域管理当前子账户的规则和限制。
- 图表订单线的手数编辑框改为左减右加，数量居中显示，标题旁显示合约单位。保留键盘输入和滚轮调节。
- TDV 在同向净持仓增减后，按券商确认的净数量调整已核实的整仓保护单，保留原价。先核对止损回报，再处理止盈。原本仅覆盖部分仓位的保护单不会因加仓自动放大。关联不清或回报缺失时请在券商端核对。

## English

- Fixed an Android crash when loading the trading screen after activation and made the activation form more compact when the keyboard is open. The Windows tray menu selects a font with Chinese glyphs and falls back to English if none is installed.
- Desktop and tablet users can choose a floating or right-side order panel in Trading & risk. The default is the right panel. Existing choices are retained. On phones the community account is at the top of Settings.
- The drawing settings menu lists cloud and local templates for the current tool. Preview, save, rename or set a default style.
- Layout names use regular text. An amber pencil indicates edits, a spinner shows saving and a red warning indicates failure. Manage aliases in the subaccount picker and review changes before loading selected aliases.
- Click a position, stop or target P&L value on the chart to switch between money and ticks. This updates the P&L display setting.
- Uncertain Tradovate close notices now track the original subaccount. Warnings remain when related orders are open, trading is paused or data is incomplete.
- The flatten dialog summarizes accounts, positions and working orders. Updated layout reset, Hyperprop connection, community sign-in, password change and license screens.
- Settings now groups trading preferences and subaccount risk controls under Trading & risk.
- The chart order size editor now centers the quantity between minus and plus buttons and shows the unit beside the title. Typing and mouse-wheel adjustments still work.
- After a same-side net position changes, Tradovate resizes verified full-position protection at the original prices. The stop is confirmed before the target is adjusted. Adding to a position does not enlarge partial protection. Check the broker if links or confirmations are missing.

# v1.9.6

## 简体中文

**UniTrading 更新说明｜相比 v1.9.5｜4C R3.8**

### ⚠️ 升级重要说明

- **升级前请记录原有下单参数。** 新版会清除旧版金额止盈止损、风险计算手数及相关单笔数量上限设置。已有持仓和挂单不因配置迁移而改变。
- **默认使用手数模式，止盈、止损均关闭。** 快捷键下单不再自动套用旧保护参数。首次下单前，请重新设置并核对订单预览。
- **移除 TDV 客户端日盈亏限制、触发锁定及自动平仓机制。** 如依赖这些功能，请先核对券商端风控设置。
- 自建社区需同步升级服务端。公开发布的 Pine 指标源码可被其他社区用户查看。

### 一、全新下单面板

- 桌面端支持移动浮动下单窗口。面板打开时可拖动图表上的入场、止损和止盈预览线。
- 新增手数、风险两种模式。四档自定义风险金额按子账户独立保存。风险手数在本地计算，与普通手数共用下单流程。
- 止盈、止损可按价格、Ticks 或金额设置。止盈还支持按盈亏比 R 设置。
- 恢复 TDV 自动核对可下单数量。子账户菜单增加余额、持仓和挂单信息。
- 优化手机端下单面板与触控操作。

### 二、交易保护机制

- TDV、Rithmic 收到减仓回报后，会尝试将可明确关联的止损、止盈单分别缩减至剩余持仓数量，保留原价格。
- 例如，持仓从 5 张减至 3 张，原来各 5 张的止损单和止盈单会分别尝试调整为 3 张。只减量，不增加数量。多组保护、策略托管或关联不明确时，请人工核对。
- 手数模式允许不设止损直接下单，也可只设止盈。风险定量和按盈亏比止盈仍需有效止损。
- 优化接口限流期间的保护单替换。已知无法提交新保护时保留原单。若结果不明，请到券商端核实。

### 三、行情性能与 API 优化

- TDV 共享 1 分钟 K 线，在本地后台预合成 2m、3m、5m、10m、15m、30m 和 1h。切换周期优先显示缓存，按需用原生历史数据校准。
- 优化半途订阅、断线重连及历史缺口补齐。多窗口共享相同历史行情请求。
- 优化余额刷新和手续费查询，减少重复请求。接口冷却结束后自动恢复合约月份核对。
- 新增滚动一小时 API 用量监控。支持导出脱敏 API 日志，修复 Windows 导出时的闪退问题。

### 四、社区与云布局

- Windows、Android 社区账户互通。支持设备管理、首次登录改密、云布局收藏、分享及版本恢复。
- 绘图模板可独立云同步。支持同步 TDV、Rithmic、TL 子账户别名。
- 支持上传、浏览及使用社区 Pine 指标。发布前须通过本地编译。
- 布局默认保存在本地，登录社区后可主动上传。「立即保存」每个账号跨设备每滚动 60 秒最多两次。开启自动保存后，每 30 分钟检查变更。
- 圆点提示未保存的修改。重启、重连和切换行情源后保留布局关联。

### 五、图表与界面

- 统一右键菜单、对象树、模板和设置界面风格。桌面右键菜单及价格轴设置缩小至原尺寸的 90%。
- 指标旁可直接调整图层顺序。支持覆盖保存图表模板。
- 不同布局可独立设置时区、水印、K 线颜色、标签与线条及交易日分割线。
- 新增成交量指标及颜色透明度设置。历史成交标记移至「设置 → 图表显示」。历史成交标记与订单成交音效默认关闭。

### 六、移动端优化

- 手机时间周期滚轮仅显示收藏周期，K 线选择滚轮采用透明渐变。手机 Pine 默认计算最近 2,000 根 K 线。
- 优化云布局加载和历史加载失败后的恢复。缩小账户菜单、指标面板和长按菜单间距。
- 桌面和平板 Range K 默认提供 10R、50R、100R、200R、1000R，支持自定义添加。手机仍不开放 Range K。

### 七、回放功能

- 支持独立回放窗口，多图表回放可分别配置指标。
- 支持日期跳转、按住快进、自定义交易时段及回放记录管理。
- 优化多品种回放和提前休市处理。


## English

**UniTrading 4C R3.8 | Changes since v1.9.5**

### Before upgrading from v1.9.5

- **Old order defaults are cleared.** When the app reads your settings, it removes per-account cash stops, cash targets, risk sizing and the associated per-order size cap. The new ticket starts in manual size mode with both exits off. Chart orders and keyboard shortcuts no longer attach those defaults. Record any values you need before upgrading and check the preview before submitting. Migration leaves existing positions and working orders unchanged.
- **Tradovate no longer enforces the app’s daily P&L rules.** This also removes the associated settings freeze, trading lock and automatic flattening. Independent position and instrument limits remain. The app does not configure broker-side controls for you.
- **Upgrade self-hosted community servers first** for cloud layouts, drawing templates, subaccount aliases and community indicators. Local layouts work without signing in.
- Historical execution markers and fill sounds default to off. Execution markers moved from Layers to Settings → Chart Display. Replay alerts have been removed. Live alerts run independently.

### Order entry and protection

- The floating desktop ticket works in normal, full-screen and detached windows. Drag entry, stop and target previews on the chart while the ticket stays open. The phone ticket scrolls with the action button at the bottom. The subaccount menu shows balances and counts of positions and working orders from existing snapshots.
- Manual sizing supports independent stops and targets in price, ticks or cash. You can leave the stop blank, including on target-only orders. Reward-to-risk targets such as 2R still require a valid stop.
- Risk mode calculates size locally from the budget, entry, stop price or distance in ticks, and size cap. Customize four local presets per login, subaccount and currency. Switching from a cash stop can carry over its amount and preview price. Both modes share the order checks. Sizing alone needs no separate broker confirmation.
- The Tradovate ticket can show the previous capacity as a reference. It checks automatically when ready and rechecks changes to the contract, side, order type, price, position or working orders. Manual refresh remains available. Historical values do not replace submission checks.
- After a live same-side reduction, Tradovate and Rithmic try to shrink the open quantity of each uniquely identified protective leg to the remaining position. For example, reducing a five-contract position to three can reduce each five-contract stop and target to three at its original price. The app never increases the quantity or cancels and recreates orders for this adjustment. Check broker orders and activity for multiple sets, managed strategies or uncertain state.
- Tradovate checks cancellation and OCO restrictions before replacing protection. Known submission restrictions leave the original orders in place. Blocked commands are not replayed after cooldown. Verify uncertain results or missing protection with the broker.

### Market data and API usage

- Standard Tradovate charts reuse one-minute data for cached 2, 3, 5, 10, 15, 30 and 60-minute previews. Opening a chart can show a preview while native history is checked on demand. Mid-interval subscriptions and reconnects check for gaps. Previews do not replace confirmed native history.
- Windows share identical history reads. Pine reuses confirmed history, manual paging takes priority over preloading, and applying layouts reuses required subscriptions on the same feed. Contract-month checks resume after cooldown, starting with the active chart.
- Tradovate and Rithmic page minute, hourly and daily charts by trading week, and second and Range charts by trading day. On phones, a failed background history restore retries once when the connection and API recover. Drag left to retry manually.
- Tradovate targets affected accounts and fills for balance and commission updates and combines duplicate requests. Unknown ownership still triggers an authorized-account refresh. Unverified P&L remains unknown.
- The status bar shows local rolling-hour Tradovate usage and continues aging out requests while offline. Background work slows in stages as usage rises. Each environment and user shares a ceiling of 400 dry runs per rolling hour. Broker limits apply separately.
- Desktop Settings → Other can export the latest 20,000 redacted Tradovate requests from this session with endpoint and minute summaries. Windows writes directly to `UniTrading/Logs` under the user directory and shows the path.

### Community, layouts and templates

- Windows and Android share community accounts, cloud layouts, favorites and share codes. Administrators provision accounts. Change the temporary password at first sign-in, sign out other devices and save or load subaccount aliases for TDV, Rithmic and TL separately.
- Open Layout groups local and cloud layouts. Saves default to local storage. After sign-in, Save Now writes to the cloud up to twice per rolling 60 seconds per account across devices. Optional cloud autosave checks for changes every 30 minutes independently. A dot marks unsaved changes. The last three previous versions can be restored.
- The Windows tab bar’s + menu creates a blank layout, copies the current layout, opens a cloud layout or uses a local template. An open cloud layout activates its existing tab or detached window. Tabs hide layout names and retain associations across restarts, reconnects and broker changes.
- Each layout stores its time zone, labels and lines, watermark, session dividers and candle colors. Chart templates support overwrite, import and export. Files include Pine source and parameters and exclude accounts, orders and drawings. Named drawing templates sync separately and stay out of layout shares.
- Browse, add, publish and withdraw scripts under Indicators → Community Indicators. Scripts must compile locally before publication. Other community users can read published source code.

### Charts, mobile and replay

- Desktop chart context menus and price-axis settings use 90% of their former size. Switches, layout menus, the object tree and templates share a consistent style. Phone long-press menus are more compact. Reorder indicators from their toolbars, display volume on the main chart and adjust color opacity.
- The phone interval wheel scrolls through favorites only. Tap to browse all intervals and manage favorites. The wheel fades at both ends. Pine defaults to 2,000 bars on phones and 5,000 on desktop and tablets. Desktop and tablet Range charts offer 10R, 50R, 100R, 200R and 1000R plus custom sizes. Range remains unavailable on phones.
- Detach and reattach replay tabs. Returning to a live chart pauses replay and preserves progress. Configure indicators independently per pane, jump to dates, choose sessions spanning midnight and optionally hold to fast-forward. Multi-instrument regular-hours replay now handles early closes. Review P&L and notes, or clear replay records after confirmation.

# v1.9.5

## 简体中文

### 下单与风控

- 桌面和平板可在「设置 → 交易 → 自定义快捷键」为 16 个操作分配按键，包括下单、平仓、推保本和数量预设。重复或冲突的组合无法保存。原有绑定保留，统一用「启用快捷键」控制。
- 实时和回放图表的右键菜单移除「止损限价单」。卖出限价仍可点选，取消默认的 Alt + Shift + S 下单动作，该组合可自行分配。
- 修复多笔成交后均价落在两档之间时推保本失败的问题。多仓止损向上、空仓止损向下对齐到有效价格，保留原止盈。保本价不含费用和滑点。
- 平仓确认后检查并清理残留的关联止损、止盈单。部分平仓保留保护，关联不明确时提示核对。
- 桌面「子账户风控」独立成页。桌面和平板可批量设置品种限制，例如 MES 覆盖连续合约和所有月份，MESZ6 仅限制该合约。Tradovate 连续合约的下单提示区分报价未就绪、过期和本机时间落后。

### 图表、指标与回放

- 设置、对象树、图表模板和绘图工具采用统一布局。桌面和平板可选 95%、100%、105% 或 110% 字号。图表、回放和警报的时区选择支持中英文城市及 UTC 偏移搜索，可同时对照五个城市的时间。
- 价格轴移除「＋」操作按钮。价格标签与线条配色可从「外观与图表」或价格轴右键菜单调整。
- 绘图工具移除「坐标」页，统一使用与指标相同的可见范围设置。多空仓位支持价格与跳数联动、风险参数和统计项选择。修复切换合约后按旧品种最小跳动校验、导致价格无法保存的问题。
- EMA 等 Pine 指标可调整颜色和粗细。相关的开关、数值与颜色可在同一行修改，整个指标共用一个恢复默认按钮。单个脚本的字符和词法记号上限翻倍。
- 回放底部保留时间刻度，图表获得焦点后可按空格前进一步。回放支持单独的价格警报，触价时暂停并提示，不发送实时通知。
- Android 调整发布包构建方式，修复部分设备授权后进入交易界面或重开时闪退的问题。

## English

### Orders and risk controls

- On desktop and tablet, assign shortcuts for 16 actions under Settings → Trading → Custom hotkeys. Conflicts and duplicates cannot be saved. Existing bindings are retained under Enable hotkeys.
- The live and replay context menus no longer show Stop limit. Sell limit remains available by mouse. Alt + Shift + S no longer places an order by default and can be reassigned.
- Break-even stops now work when multiple fills produce an average between ticks. Stops round up for longs and down for shorts, keeping the profit target. Break-even excludes fees and slippage.
- After a confirmed full close, linked stop and target orders are checked and cancelled if still working. Partial closes retain protection. Uncertain links are flagged for review.
- Desktop settings now have a separate page for sub-account risk controls. Enter multiple restricted symbols on desktop and tablet. MES covers the continuous series and all contract months, while MESZ6 covers only that contract. Tradovate order checks distinguish unavailable quotes, stale quotes and a slow computer clock.

### Charts, indicators and replay

- Settings, the object tree, chart templates and drawing tools share a new layout. Desktop and tablet font sizes range from 95% to 110%. Search time zones by English or Chinese city names or UTC offsets and compare five city clocks in charts, replay and alerts.
- Removed the price-axis plus button. Customize label and line colors in Appearance & charts or from the price-axis context menu.
- Drawing settings replace Coordinates with the same visibility controls as indicators. Long and short position tools link prices to ticks and offer risk and statistics controls. Switching symbols now updates the tick size used when saving positions.
- Adjust colors and widths for Pine indicators such as EMA. Related toggles, values and colors can share a row, with one reset button per indicator. Script character and token limits have doubled.
- Replay keeps the time scale visible. Press Space on a focused chart to advance one step. Replay price alerts pause playback and show a local message without sending live notifications.
- Updated Android release packaging to fix a crash on some devices when entering the trading screen after activation or relaunching the app.

# v1.9.4

## 简体中文

**授权码** `propfirmvip`

### 本地警报

- 在右侧栏「分析」与「设置」之间打开警报。手机点品种旁的铃铛。每台设备最多保存 **30 条**警报，暂停的警报也占名额。支持复制、存为模板和跨品种套用。
- 可创建价格、区间和指标警报，也能从图表绘图菜单设置警报。自定义 Pine 指标支持 `alertcondition()`、`alert()` 和同品种跨周期计算。图表上的铃铛可查看、编辑警报，拖动价格线可调整目标价。
- 警报可单独设置周期、星期、时段和时区。保持应用运行并连接行情后，切换品种或关闭图表仍可监控。断线或行情停滞时会提示，恢复后不补发历史信号。
- 支持弹窗、声音、系统通知、邮件、Telegram、ntfy 和 HTTPS Webhook。可测试通知渠道，查看触发记录和送达结果。遇到临时发送故障最多重试两次。

### 回放和图表

- 新建回放默认关闭「允许持仓过夜」，每日平仓时间默认为芝加哥时间 15:59，可自行修改。回放布局可同步品种、周期、十字线、时间和日期范围。
- 绘制趋势线、射线、信息线、延长线或拖动端点时，按住 Shift 可锁定到最近的 45° 整数倍方向，松开恢复自由调整。
- 实时和回放图表的十字线时间标签、回放时钟新增星期显示。图例背景透明，桌面指标行距缩小，行情详情隐藏时区后缀，价格轴设置按钮更小巧。
- Windows 窗口最大化、图表全屏及回放全屏时保留任务栏。

## English

**Activation code** `propfirmvip`

### Local alerts

- Open Alerts between Analytics and Settings in the sidebar, or tap the bell beside the symbol on phones. Save up to **30 alerts** per device, including paused alerts. Duplicate alerts or save templates to reuse on other symbols.
- Create price, range and indicator alerts, or attach an alert to a chart drawing. Custom Pine indicators support `alertcondition()`, `alert()` and same-symbol calculations across timeframes. Tap a chart bell to review or edit an alert, or drag a price line to adjust its target.
- Choose a timeframe, weekdays, hours and time zone for each alert. Monitoring continues when you switch symbols or close a chart while the app is running and receiving quotes. The app warns about disconnections and stalled quotes. Recovery skips historical signals.
- Use pop-ups, sounds, system notifications, email, Telegram, ntfy or HTTPS webhooks. Test a channel and review trigger and delivery history. Temporary delivery failures get up to two retries.

### Replay and charts

- New replays default to overnight positions off, with an adjustable daily close at 15:59 Chicago time. Replay layouts can sync symbols, timeframes, crosshairs, time and date ranges.
- Hold Shift while drawing or adjusting a trend line, ray, info line or extended line to snap to the nearest multiple of 45°. Release Shift to move freely.
- Live and replay crosshair labels and the replay clock now show the weekday. Chart legends have transparent backgrounds, desktop indicator rows are closer together, quote details omit the time zone suffix and the price scale settings button is more compact.
- The Windows taskbar stays visible when maximizing a window or using full screen in charts and replay.

# v1.9.3

## 简体中文

## 相对 v1.9.2 的更新

### Tradovate 合约匹配

- 优先匹配当前图表，同时读取连续合约和候选月份的日线，最多并行 4 路。
- 自动匹配和手动刷新都使用上一完整交易日的收盘价与成交量，遇到多个匹配月份再核对前一交易日。移除后台 5 分钟 K 线复核和疑似换月的额外确认，保留手动绑定、到期拦截和下单合约校验。
- 每个连接的 REST 请求最小启动间隔从 **750 ms 缩短到 100 ms**，同时在途请求上限从 **4 个增至 8 个**。

| 双品种离线测试 | v1.9.2 | 新版 | 变化 |
|---|---:|---:|---:|
| 当前图表 NQ 发出报价订阅 | 4,261 ms | 487 ms | 耗时减少 88.6% |
| ES、NQ 均发出报价订阅 | 4,261 ms | 645 ms | 耗时减少 84.9% |
| 首轮匹配及复核的历史请求 | 8 次日线 + 8 次 M5 | 8 次日线 | 减少 50% |

连接就绪后按 ES、NQ 顺序加载自选列表，当前图表为 NQ，模拟历史回包延迟 120 ms。两版各测 7 次，取发出订阅请求的耗时中位数。

### Pine 指标

- **按实际读取的低周期 K 线分配计算额度。** 普通历史柱从 25,000 个计算单位起，每根低周期 K 线增加 320 个，单柱上限为 500,000。H2 读入 120 根 M1 时可用 63,400，H4 读入 240 根时可用 101,800。同一来源的重复读取和多列数据只计一次，无需低周期数据的指标不会因此加载 M1。
- **减少长历史计算超限。** 单个数组容量从 5,000 增至 20,256 个元素，所有数组合计仍限 100,000 个元素。默认历史加载量不变。自动回收不再引用的对象，跳过未变化的绘图属性写入。整次计算共享 2.5 亿计算单位和 60 秒时限，保留取消和循环保护。

| 离线对照 | v1.9.2 | 新版 | 变化 |
|---|---:|---:|---:|
| 内置指标完成计算 | 1,125 组 | 1,136 组 | 增加 11 组 |
| 同一跨周期绘图脚本在 H2、H4 上完成计算 | 0 / 12 组 | 12 / 12 组 | 12 组均恢复绘图 |
| 重复绘图时单次计算的线程内存分配量中位数 | 7.96 MB | 4.92 MB | 减少 38.2% |

### 交易与回放

- **盈亏可选金额或 Ticks。** 在「设置 → 交易」切换后，单笔持仓、回放浮盈亏及止损止盈（SL/TP）同步显示相对入场价的跳数。持仓以入场均价为基准，按多空方向计算，盈利为正、亏损为负，不乘手数。报单仍使用实际价格，账户汇总和风控仍按金额计算。
- **桌面下单面板新增快捷数量。** 整数合约可快速选择 1、2、3、5、10 张，只显示符合当前数量限制的选项。
- **回放切换到更大步长后，先补完当前 K 线。** 例如从 1 分钟回放的 10:02 切到每步 5 分钟，第一次单步只补完 10:00–10:05 这一根，之后每次推进一根。
- 回放设置固定列出 ES、NQ、GC、CL、MES、MNQ、MGC、MCL 共 8 个品种。英文回撤类型显示为 Static、EOD、TDD。

### 语言与设置

- 首次使用默认简体中文。授权页、登录页和「设置 → 外观与图表」均可切换英文，重启后保留选择。图表右键菜单、新手引导、交易与回放界面同步切换。
- 桌面设置按分类显示。「已保存的登录」归入「账户与连接」，「子账户风控」和「盈亏显示」归入「交易」。切换分类或语言时窗口保持原位，长内容在窗口内滚动。
- 桌面设置固定为 **780 dp** 高，小屏自动收紧。平板弹窗、文字、图标和间距缩小约 **10%**，保留 48 dp 触控范围。在 1280 × 800 的模拟平板上，弹窗从 580 × 720 缩至 522 × 648，占用面积减少 **19%**。
- 新手引导新增「修改绑定合约」，介绍如何在自选列表切换实际月份，以及切换对报价和新订单的影响。

## English

## Changes since v1.9.2

### Tradovate contract matching

- The active chart takes priority. Up to four daily data requests can run in parallel for continuous contracts and candidate months.
- Automatic matching and manual refresh use the last completed trading day's close and volume. If several months match, the previous trading day breaks the tie. Background five-minute checks and extra rollover confirmations have been removed. Manual binding, expiration checks and order contract validation remain in place.
- The minimum interval between REST request starts per connection drops from **750 ms to 100 ms**. Up to **8 requests** can be in flight, up from 4.

| Two-symbol offline test | v1.9.2 | This version | Change |
|---|---:|---:|---:|
| Quote subscription sent for the active NQ chart | 4,261 ms | 487 ms | 88.6% less time |
| Quote subscriptions sent for both ES and NQ | 4,261 ms | 645 ms | 84.9% less time |
| History requests for initial matching and verification | 8 daily + 8 M5 | 8 daily | 50% fewer |

After the connection was ready, the watchlist loaded ES followed by NQ with NQ active. The simulated history response delay was 120 ms. Times are medians of seven runs per version.

### Pine indicators

- **Calculation limits follow the number of lower-timeframe bars actually read.** Each regular historical bar starts with 25,000 work units and gains 320 per lower-timeframe bar, up to 500,000. An H2 bar with 120 M1 bars gets 63,400 units. An H4 bar with 240 gets 101,800. Repeated reads and multiple columns from the same source count once. Indicators that do not need M1 data do not load it.
- **Fewer limit errors on long histories.** The per-array limit increases from 5,000 to 20,256 elements. The combined limit remains 100,000, and the default history size is unchanged. Unreferenced objects are reclaimed and redundant drawing updates are skipped. Each calculation shares a 250 million unit limit and a 60-second deadline. Cancellation and loop safeguards remain active.

| Offline comparison | v1.9.2 | This version | Change |
|---|---:|---:|---:|
| Built-in indicator cases completed | 1,125 | 1,136 | 11 more |
| Same multi-timeframe drawing script on H2 and H4 | 0 / 12 | 12 / 12 | All 12 draw again |
| Median thread allocation per calculation with repeated drawing | 7.96 MB | 4.92 MB | 38.2% less |

### Trading and replay

- **Choose cash or ticks for P&L** under Settings → Trading. Individual positions, replay P&L and SL/TP show signed ticks from entry. Positions use the average entry price and trade direction, with gains positive and losses negative, independent of quantity. Orders still use actual prices. Account totals and risk limits stay in cash.
- **Desktop order tickets offer quick quantities** of 1, 2, 3, 5 and 10 contracts where whole contracts and current quantity limits allow.
- **Switching to a larger replay step finishes the current bar first.** Switching from one-minute replay at 10:02 to five-minute steps completes the 10:00–10:05 bar on the next step. Each subsequent step advances one bar.
- Replay settings list ES, NQ, GC, CL, MES, MNQ, MGC and MCL. English drawdown labels are Static, EOD and TDD.

### Language and settings

- Simplified Chinese is the default. Switch to English on the activation screen, at sign-in or in Settings → Appearance & Charts. The choice persists across restarts and applies to chart menus, onboarding, trading and replay.
- Desktop settings show one category at a time. Saved logins are under Account & Connections. Sub-account risk controls and the P&L display are under Trading. Switching categories or languages keeps the dialog in place. Long pages scroll inside it.
- The desktop dialog is **780 dp** high and adapts to smaller screens. Tablet dialogs, text, icons and spacing are about **10%** smaller while retaining 48 dp touch targets. On a simulated 1280 × 800 tablet, the dialog went from 580 × 720 to 522 × 648, a **19%** reduction in area.
- The guided tour explains how to change the bound contract month in the watchlist and how this affects quotes and new orders.

# v1.9.2

## 简体中文

以下更新以 v1.9.1 为对比版本。

### Pine v6 指标与兼容性

- 指标目录从 67 个增至 97 个，增加 30 个（44.8%）。「内置指标」统一展示 66 个 TradingView 官方指标。「随附指标」保留 FVG IFVG，并加入 15 个原生 v6 和 15 个从 v5 迁移的开源指标。原生 v6 按公开助推数排序，同类只保留通过本地验证且助推最高的一项。
- 双击 Pine 绘图可打开所属指标设置。对象树显示脚本声明的指标名称，布尔参数使用复选框，普通输入支持添加前确认。双击主图或副图可单独放大，再次双击恢复布局。
- 改善类型限定符推断、用户函数默认参数的作用域、集合迭代及库全局常量检查。补充区域及间断台阶绘图、Box 自动换行，并改善表格、集合引用及跨周期对象的处理。
- 批量补柱后保留已收线柱的变量、历史序列和绘图状态。实时更新改进了 `varip`、嵌套对象及共享引用的恢复。跨周期缓存会在历史修订后失效，回放按播放截止时间读取行情。
- 在固定的 1,073 个非策略 API 审计范围内，本地编译验证覆盖 1,005 项（93.7%），执行验证覆盖 1,016 项（94.7%）。在 Phase 3D 到 3E 的同口径复测中，达到完整本地验证标准的 API 从 150 增至 197（增加 47 项，提升 31.3%）。本地独立参考计算覆盖 69 个 TA API、84 条声明和 113 个输出列。TradingView 实际 TA 数值对照仍待完成。

### Pine 性能

以下数据来自同一台 Linux x64 机器、相同行情输入和 JVM 设置下的 Phase 3D 与 3E 跨周期指标基准。P95 是 95% 的更新可在该时间内完成的延迟。

| 已加载 K 线 | 未收线柱更新 P95 | 延迟降幅 |
| ---: | --- | ---: |
| 5,000 根 | 49.043 → 2.508 毫秒 | 94.9% |
| 10,000 根 | 18.805 → 4.195 毫秒 | 77.7% |
| 20,000 根 | 50.461 → 1.384 毫秒 | 97.3% |

符合条件时，跨周期实时更新只重算受影响的末柱。目标柱收线、历史数据修订及其他需要重算历史的场景仍会重新评估。基准中的 10,000 根和 20,000 根全历史计算中位数较高，上表只反映未收线柱更新。

### 行情、图表与回放

- 快速切换图表标签时复用 Tradovate 和 Rithmic 的行情订阅与历史。各图表分别保存缩放和位置，包括同品种、同周期的标签。
- Tradovate 在登录和手动刷新时统一按上一完整交易日的收盘价与成交量匹配月份。换月检查最近五根已收盘的 5 分钟 K 线，唯一候选匹配至少三根即可绑定。桌面右键或触屏长按可手动绑定未到期合约。
- 改善 CME 会话日历、提前收市和跨周期回放边界，并修复回放结算界面等待图表空闲时可能卡住的问题。
- 安装包内含 ES、NQ、GC、CL、MES、MNQ、MGC 和 MCL 的 1 分钟及日线回放档案，共 16 份。

## English

Changes since v1.9.1.

### Pine v6 indicators and compatibility

- Expanded the catalog from 67 to 97 indicators, an increase of 30 (44.8%). The Built-in tab lists 66 TradingView indicators. The bundled catalog includes FVG IFVG, 15 native v6 community scripts and 15 open-source scripts migrated from v5. Native v6 scripts are ranked by public Boost counts, with one verified selection per category.
- Double-click a Pine drawing to open its settings. The object tree shows the script's declared title. Boolean inputs use checkboxes, and regular inputs can ask for confirmation before the indicator is added. Double-click a chart pane to maximize it and again to restore the layout.
- Improved type qualifiers, user-function default argument scope, collection iteration, and library constant validation. Added area and broken step styles and box text wrapping, and improved table, collection reference, and cross-timeframe object handling.
- Preserve completed variables, history, and drawings when a batch of candles arrives. Improve realtime recovery of `varip`, nested objects, and shared references. Invalidate cross-timeframe caches after historical corrections and respect the replay cutoff.
- Of 1,073 non-strategy APIs in the pinned inventory, 1,005 passed local compilation checks (93.7%) and 1,016 passed execution checks (94.7%). In the like-for-like Phase 3D-to-3E audit, fully verified local APIs rose from 150 to 197 (+47, or 31.3%). Independent local numeric reference tests cover 69 TA APIs, 84 declarations, and 113 output columns. Direct TradingView TA numeric comparisons are pending.

### Pine performance

The Phase 3D and 3E multi-timeframe benchmarks used the same Linux x64 machine, input data, and JVM settings. P95 is the latency within which 95% of updates completed.

| Loaded candles | Open-candle update P95 | Lower latency |
| ---: | --- | ---: |
| 5,000 | 49.043 → 2.508 ms | 94.9% |
| 10,000 | 18.805 → 4.195 ms | 77.7% |
| 20,000 | 50.461 → 1.384 ms | 97.3% |

Eligible realtime updates recompute only the affected open chart candle. Target closes, historical corrections, and other changes to confirmed results still trigger reevaluation. Median full-history evaluation was slower in the 10,000- and 20,000-candle benchmarks. The figures above measure open-candle updates.

### Market data, charts, and replay

- Switching chart tabs reuses Tradovate and Rithmic subscriptions and history. Every chart saves its own zoom and position, including tabs with the same symbol and timeframe.
- Tradovate uses the last completed trading day's close and volume for matching after login and manual refresh. A rollover can bind a unique contract that matches at least three of the five latest closed five-minute candles. The watch list also supports manual binding to unexpired months.
- Improved CME session calendars, early-close handling, and multi-timeframe replay boundaries. Fixed a replay settlement screen that could hang while waiting for the chart to become idle.
- Packages include 16 replay archives with 1-minute and daily candles for ES, NQ, GC, CL, MES, MNQ, MGC, and MCL.

# v1.9.1

## 简体中文

以下为相对 v1.8.6 的累计更新。

### Pine 指标与图表

- 内置 66 个 TradingView 公开的 Pine v6 指标及 FVG MTF v6。支持搜索、收藏、粘贴源码和导入 `.pine`、`.txt` 文件。编译成功后自动保存。
- 支持执行本地 Pine 库源码、解析版本依赖并自动补齐随应用提供的库。扩展技术函数、集合、绘图对象、跨周期数据和市场会话等 Pine v6 功能。
- 指标列表可折叠。桌面悬停或触屏点按可显示可见、设置和删除控件。设置支持输入、样式和周期可见范围，保留脚本原名及参数说明。
- 每张图表最多添加 25 个指标。Pine 根据设备和工作量分配并发任务，桌面最多 6 个、手机和平板最多 4 个。复用编译结果、预热缓存及已收线状态，切换标签页、子账户或恢复指标显示时保留图表历史和计算状态。适用脚本可将计算窗口设为最多 20,000 根已加载的 K 线。

### 行情与交易

- Tradovate 使用上一完整交易日的收盘价和成交量匹配连续合约的实际月份，并在后台复核。手动刷新使用已收盘 K 线。
- 支持通过 Hyperprop 连接 Traders Launch 账户，可选择 Tradovate 或 Rithmic 行情源。切换 TL 子账户时保留所选行情源。账户总览支持查看规则和订单记录，下单按券商返回的合约额度校验数量。
- 桌面右键和手机、平板长按菜单提供「一键推保本」，将现有止损移至持仓入场价。手机图表可显示商品代码和周期水印，下单可使用上滑面板或停靠栏。

### 历史回放

- 支持按日期、小时和分钟选择起点，独立设置回放时区。切换时区后保留当前播放位置。
- 支持从桌面和平板的本地 KXZ 档案加载行情，缺失区间由券商补齐。回放推进时保留已加载的历史，重新开始时恢复初始数据、位置和缩放。

### 下载

- 修复 Android 登录 Tradovate 后，连续合约还在匹配月份、订单预览为空时返回图表可能闪退的问题。
- 手机图表工具栏的 K 线样式按钮使用无框图标。
- 提供 Android 基础版、内置 GeckoView 版、Windows x64、macOS Apple Silicon 和未签名 iOS 安装包。Android 基础版使用系统 WebView。

## English

Cumulative changes since v1.8.6.

### Pine indicators and charts

- Browse 66 public TradingView Pine v6 indicators and FVG MTF v6. Search, favorite, paste source, or import `.pine` and `.txt` files. Scripts are saved after compilation.
- Compile and run local Pine library sources, resolve versioned dependencies, and install available bundled libraries. Extend Pine v6 coverage for technical functions, collections, drawing objects, cross-timeframe data, and market sessions.
- Collapse the indicator list and reveal visibility, settings, and removal controls by hovering over or tapping a row. Settings cover inputs, style, and timeframe visibility, with script names and descriptions from the source.
- Add up to 25 indicators per chart. Pine schedules up to six concurrent jobs on desktop and four on phones and tablets. Reuse compiled scripts, warm-up caches, and state from closed candles. Chart history and indicator state remain available when switching tabs or subaccounts or showing an indicator again. Supported scripts can use up to 20,000 loaded candles.

### Market data and trading

- Tradovate matches continuous contracts to their listed months using the previous completed trading day's close and volume, then checks the match in the background. Manual refresh uses closed candles.
- Connect Traders Launch accounts through Hyperprop and select a Tradovate or Rithmic market feed. Switching TL subaccounts retains the selected feed. Review account rules and order history, and validate order size against the returned contract limits.
- Move an existing stop to the position's entry price from the desktop context menu or the touch long-press menu. Phones offer a symbol and interval watermark, a slide-up order panel, and a docked order bar.

### Historical replay

- Choose the starting date, hour, and minute. Replay has its own time zone and preserves the current playback position when it changes.
- Load local KXZ archives on desktop and tablets and retrieve missing ranges from the broker. Loaded candles remain available as replay advances. Restarting restores the initial data, chart position, and zoom.

### Downloads

- Fixed an Android crash when returning from Tradovate sign-in to a chart whose continuous contract has no order preview while its execution month is being resolved.
- The chart style button appears as a frameless icon on phones.
- Available for Android Standard, Android with bundled GeckoView, Windows x64, macOS Apple Silicon, and iOS as an unsigned package. Android Standard uses the system WebView.

# v1.9.0

## 简体中文

本版更新对比 v1.8.6。

### Bug 修复

- 修复含 Pine 指标的图表切换标签页或子账户时重复计算的问题。切回标签页后沿用该图表的运行状态、跨周期订阅和已加载 K 线，行情短暂中断时继续显示原有历史。
- 修复 LiqSweep+iFVG 等长脚本在 1 小时图预热时触发累计计算量限制的问题。每个周期使用独立的预热历史，并按单根 K 线检查执行量。
- 修复 Supertrend 的断档填充、会话输入、整型历史偏移以及部分技术函数的预热和缺值处理问题。回放按当前播放时间截取跨周期行情。

### 新功能

- Pine 指标内置 66 个 TradingView 公开 v6 指标和 FVG MTF v6。支持搜索、收藏、粘贴源码及导入 `.pine` 和 `.txt`。编译成功后自动保存到本机。
- 指标图例可折叠，鼠标悬停或触屏点按指标行可显示可见、设置和删除按钮。设置包含输入、样式和周期可见范围，并显示脚本原有名称、参数和说明。
- 扩展 Pine v6 的函数与方法、集合、跨周期行情、市场会话和绘图。支持编译并执行本机库源码，按版本解析依赖，自动补充随应用提供的库版本。
- 桌面右键和手机、平板长按菜单增加「一键推保本」，可将现有止损直接移动到持仓入场价。手机提供商品代码和周期水印，并保留上滑面板和停靠下单栏两种下单布局。
- 历史回放支持指定小时和分钟开始，回放时区独立保存。播放中切换时区会更新时钟和时间轴，保留当前播放位置。

### 优化

- 单张图表最多添加 25 个指标。Pine 根据设备核心数和待计算指标数分配工作线程，桌面最多 6 个，手机和平板最多 4 个。
- 复用脚本编译结果、历史预热和跨周期缓存。实时行情追加时从最近已收线的计算状态继续，隐藏再显示指标时复用运行状态。
- 数值历史使用原生双精度数组，极值及柱偏移改用滚动计算，减少长脚本中的临时对象分配。普通指标可在设置中将计算窗口扩至 20,000 根已加载 K 线。

## English

Changes since v1.8.6.

### Bug fixes

- Preserve Pine state when switching chart tabs or subaccounts. Returning to a tab reuses its subscriptions and loaded candles. The chart keeps its history visible during a temporary data interruption.
- Fix cumulative execution-limit errors during long hourly warm-ups for scripts such as LiqSweep+iFVG. Warm up each timeframe independently and check the execution budget per candle.
- Fix Supertrend gap fills, session inputs, integer history offsets, and warm-up and missing-value handling for several technical functions. Cross-timeframe data in replay is limited to the current playback time.

### New features

- Browse 66 public TradingView Pine v6 indicators and FVG MTF v6. Search, favorite, paste, or import `.pine` and `.txt` files. Scripts are saved locally after compilation.
- Collapse the indicator legend and reveal visibility, settings, and removal controls by hovering or tapping a row. Indicator settings include inputs, style, and timeframe visibility, with names and descriptions from the source.
- Extend Pine v6 functions, methods, collections, cross-timeframe data, market sessions, and drawings. Compile and run local Pine library sources, resolve versioned dependencies, and install available bundled versions automatically.
- Move an existing stop to the entry price from the desktop context menu or the touch long-press menu. Phones gain the symbol and interval watermark and offer the slide-up and docked order panels.
- Start historical replay at a selected hour and minute. Replay has its own saved time zone. Changing it updates the clock and chart axis and preserves playback position.

### Improvements

- Add up to 25 indicators per chart. Schedule Pine jobs according to available CPU cores and workload, with up to six workers on desktop and four on phones and tablets.
- Reuse compiled scripts, warm-up results, and cross-timeframe caches. Continue from the latest closed candle when live bars arrive, and keep the running state when an indicator is hidden and shown again.
- Store numeric history in primitive double arrays, calculate extrema and bar offsets with rolling windows, and reduce temporary allocations. Indicators can opt in to a window of up to 20,000 loaded candles.

# v1.8.6

## 简体中文

### 图表布局

- **增加更多布局模式**，实时行情和回放均可使用。
- **实时布局可同步品种、周期、十字线、时间和日期范围**。时间同步只对齐右端时刻，各图保留原缩放。日期范围同步同时对齐左右两端。
- **调整默认收藏周期**，为 1m、5m、15m、1h。Range K 线可从周期菜单选择。

### 历史回放

- **独立回放缓存**。电脑和平板分别保存 Tradovate 和 Rithmic 的回放 K 线，可在设置中调整保留根数或按品种清理。优先读取本地 KXZ 历史，缺失区间向券商补齐。
- **历史品种和日期**。本地历史包支持 ES、NQ、GC、CL、MES、MNQ、MGC、MCL 八个连续合约，部分品种的分钟线历史可追溯到 2008 年。多选时，最早可选日期取所选品种中最晚的历史起点。
- **回放性能优化**。回放起点前后各预读最多 5,000 根分钟 K 线，向左拖动可加载更早历史。
- **新增随机日期选择**。可在可用范围内随机选取起止日期。
- **调整回放界面进入逻辑**。回放从所选的起始日期开始，移除回放界面中的「选择 K 线」功能。
- **多品种同时回放**。各分屏可独立选择品种和周期，同一模拟账户可同时持有多个品种。回放步长由可见图表的最短周期限制。重新开始时可保存本次记录，系统会平掉模拟持仓、撤销模拟挂单，并回到原选定的开始日期。

### 行情与操作

- **优化 Tradovate 连续合约匹配机制**。
- **优化多头和空头仓位绘图**。多头和空头仓位工具可单独拖动开仓线，止盈和止损价保持原位，风险收益统计和订单预览随开仓价更新。
- **启动更新提示**。发现新版本时，可选「稍后」「查看更新说明」或「立即更新」。
- **新增新手引导**。电脑和平板可逐步了解主界面、设置和回放控件。可在设置中重看。

## English

### Chart layouts

- **More layout options** are available for live charts and replay.
- **Live layouts can synchronize symbols, intervals, crosshairs, time, and date ranges**. Time synchronization aligns the right edge while preserving each chart's zoom. Date range synchronization aligns both edges.
- **The default interval favorites are now 1m, 5m, 15m, and 1h**. Range bars are available in the interval menu.

### Historical replay

- **Separate replay caches** store Tradovate and Rithmic candles on desktop and tablet. Set the retention limit or clear symbols in Settings. Replay reads local KXZ history first and requests missing ranges from the broker.
- **Historical instruments and dates**. The local archive supports eight continuous contracts: ES, NQ, GC, CL, MES, MNQ, MGC, and MCL. Some minute histories go back to 2008. Selecting multiple contracts limits the start date to the earliest date available for every selected contract.
- **Faster replay loading**. Replay preloads up to 5,000 one-minute candles on each side of the start point. Pan left to load earlier history.
- **Random replay dates** can be picked within the available history.
- **Replay opens at the selected start date**. The in-session candle picker has been removed.
- **Replay multiple instruments together**. Choose the instrument and interval in each pane and hold positions in multiple instruments in one simulated account. The shortest visible chart interval limits the replay step. Restarting can save the run, close simulated positions, cancel working orders, and return to the selected start date.

### Market data and controls

- **Improved continuous-contract matching** for Tradovate.
- **Improved long and short position drawings**. Drag the entry line independently while the target and stop stay fixed. Risk and reward calculations and order previews update as the entry price moves.
- **Startup update prompt** offers Later, View release notes, and Update now.
- **New guided tours** introduce the workspace, settings, and replay controls on desktop and tablet. Reopen the tours in Settings.

# v1.8.5

## 简体中文

- 桌面和平板上，已打开的图表标签和分屏可同时接收各自品种和周期的实时行情，切回标签即可查看最新 K 线。
- 新增美国线、空心和成交量蜡烛、线形、面积、基准线、柱状、高低及平均 K 线等图表样式。每张图表可分别保存样式，并可设置交易日分割线的颜色、粗细和线型。
- Tradovate 和 Rithmic 新增券商原生 Range K 线，可按品种选择范围大小、收藏周期并查看行情订阅状态。
- Rithmic 历史行情按需向券商读取。CME 股指、WTI 原油和黄金的日内大周期按交易日开盘对齐并自动适配夏令时。登录页可选择区域网关。
- Tradovate 可对已打开的品种预加载常用周期，并可单独调整和清理历史缓存。
- 回放支持按品种合并净持仓，平板可使用全屏图表和独立的回放下单界面。

## English

- Open desktop and tablet tabs and split charts receive live updates for their individual instruments and intervals.
- Add OHLC bars, hollow and volume candles, line and area charts, baseline, columns, high-low, and Heikin-Ashi. Save styles per chart and customize the color, width, and pattern of trading-day dividers.
- Tradovate and Rithmic support broker-native Range bars, with selectable widths, favorites, and subscription status.
- Rithmic requests historical data on demand. Longer intraday bars for CME equity indices, WTI crude oil, and gold align to the trading session and follow daylight saving time. The login screen offers regional gateways.
- Tradovate can preload common intervals for open instruments, and its historical cache can be managed separately.
- Replay nets positions by instrument and offers a fullscreen chart and a separate replay order panel on tablets.

# v1.8.4

## 简体中文

- K 线历史缓存按券商、行情环境、品种、周期和 ETH/RTH 时段区分，同环境的不同账户可以共享；首次先显示近期数据，后台补充历史，向左拖动可请求更多数据。
- 手机和平板每组后台初始缓存 10,000 根，桌面为 50,000 根；按需增长至设置上限，手机和平板上限为 50,000 根，桌面上限为 100,000 根。可按品种查看和清理本地缓存。
- 主图与回放共用历史缓存；回放优先读取本地数据，并向券商补齐所选日期范围内缺失的历史。
- 小周期回放支持更稳定的价格轴、时间轴和图表滚动；桌面主图和回放图重置视图时显示 120 根 K 线。K 线实体间距随缩放调整。
- 手机和平板可通过图表边缘按钮展开或收起绘图工具；平板回放底部账户统计栏保持显示并支持横向滚动。桌面右键菜单与窄屏布局适配各设备。
- 多头和空头仓位绘图可生成待确认的限价单或止损单；回放使用模拟账户并保留风控检查。
- 连续合约在同一交易周期内复用首次成功匹配的月份，持续运行时在周一开盘重新匹配，也可手动刷新；收盘价匹配仅供显示，交易需要实时确认。
- 支持控制价格轴自动适应和启动时检查正式更新；订单面板显示平台别名或名称，移动端编辑账户别名时键盘弹出不会关闭输入框。

## English

- Cache candle history separately by broker, market environment, symbol, interval, and ETH/RTH session, with sharing between accounts in the same environment. Show recent data first and load older history in the background or on demand.
- Initially cache 10,000 candles per series on phones and tablets and 50,000 on desktop. History grows on demand up to the configured limit of 50,000 on mobile and 100,000 on desktop. View and clear local history by symbol.
- Share historical data between live charts and replay. Replay reads cached data first and requests missing portions of the selected range from the broker.
- Provide more stable price axes, time axes and scrolling during small-interval replay. Reset desktop live and replay charts to 120 candles. Candle spacing follows chart zoom.
- Open or close drawing tools from the chart edge on phones and tablets. Keep the tablet replay account statistics visible with horizontal scrolling. Context menus and compact layouts adapt to each device.
- Prepare a limit or stop order for confirmation from a long or short position drawing. Replay uses a simulated account and retains risk checks.
- Reuse the first successful continuous-contract match within the trading period, rematch at the Monday open while the app remains running, or refresh manually. Close-price matches are display-only until confirmed live for trading.
- Control price-axis auto-fit and startup checks for stable updates. Show the platform alias or name in the order panel and keep the account alias editor open when the mobile keyboard appears.

# v1.8.3

## 简体中文

- 平板顶部栏采用桌面标签样式，账户切换可展开或收起；批量平仓入口移至交易面板，底栏精简，并缩小行情、下单和分析面板。
- 平板回放设置与下单界面采用紧凑布局，回放覆盖可用屏幕并隐藏底部统计栏；模拟风控和交易计算不变。
- 平板账户菜单分两级向左展开，分别选择登录账户和子账户；桌面及平板右侧的交易入口改名为持仓。
- 缩窄平板标签栏并移除连接处的分隔线；桌面和平板回放控制居中，支持图表选 K 线、日期及随机起点，并按历史数据可用精度选择回放速度和更新周期。
- 回放选择 K 线时，以从 30% 不透明度开始的渐变遮罩提示后续行情；收藏绘图工具栏保留原有拖动手感并记住拖动位置。
- 新绘图可选择仅当前图表、当前布局或本机全部布局同步；也可通过右键单独切换已有绘图的同步范围，不同品种的绘图保持隔离。

## English

- Give tablets desktop-style tabs and a collapsible account selector, move bulk close actions into the trading panel, and compact the account strip and side panels.
- Compact tablet replay setup and order controls, fill the available screen, and hide the bottom statistics strip while retaining simulated trading and risk calculations.
- Open tablet login and subaccount choices in a two-level menu expanding left; rename the desktop and tablet trading rail entry to Positions.
- Slim the tablet tab row and join it to the chart toolbar; center replay controls on desktop and tablets, with bar, date and random start selection and data-aware playback speed and update intervals.
- Fade future bars with a mask starting at 30% opacity when selecting a replay start; keep the favorite toolbar's original drag behavior and restore its saved position.
- Choose whether new drawings stay on the current chart or synchronize within a layout or across layouts on this device; change an existing drawing's scope from its context menu. Drawings remain isolated by symbol.

# v1.8.2

## 简体中文

- 图表和行情列表显示推测的市场状态；休市或行情延迟时优先显示已加载图表的最近 K 线收盘价，不将历史价格作为实时买卖价或用于确认主力合约。
- 手机图表价格轴按内容自动调整宽度；右键菜单移除对象树和图表模板，精简独立下单窗，图表订单预览支持修改数量和提交。平板全屏下单窗采用紧凑布局。
- 手机图表支持收起和恢复账户栏，并提供适合窄屏的图表右键／长按菜单。
- 修复回放图表周期收藏和自定义周期不能实时更新的问题，并让回放下单面板按可用高度显示，避免内容挤在一起。
- Windows、macOS、iPad 和安卓平板支持图表全屏，隐藏侧栏和账户栏；图表下单入口打开居中的可拖动悬浮下单窗，桌面端可按 Esc 退出。
- 优化历史回放控制栏，隐藏连续历史拼接提示；本交易日盈亏按平仓日归属，同时单列供风控使用的当日净值变化。
- 限价单、突破单提交后及成交后可调整止损止盈，市价单成交后也可调整，价格允许超出初始金额；保护腿加量和账户交易锁定仍受原有检查。
- Windows 标签栏与工具栏使用分界色，标签栏空白处支持拖动窗口。
- Android、iOS 和平板长按图表空白处时，可从菜单重置图表视图；平板保留单独的重置视图按钮。
- 移除各平台图表顶部重复的蓝色连续合约说明，行情和下单面板中的合约信息保留。

## English

- Show inferred market status in charts and watchlists; prefer the latest already displayed chart close during a closed session or delayed feed without treating it as a live bid/ask or confirming a continuous contract.
- Size the phone price axis to its labels, remove object tree and chart templates from the phone context menu, compact floating tickets, and allow chart-draft quantity editing and submission; use a compact ticket in tablet chart-only mode.
- Let phone users collapse and restore the chart account bar, and provide a compact plot context menu for touch and mouse.
- Keep replay interval favorites and custom intervals in sync with the main chart, and size the replay order panel to its available height.
- Add chart-only mode on desktop and tablets, with a centered, movable non-modal order ticket; Escape exits on desktop.
- Refine playback controls, hide the continuous-history caveat, and show close-day trade P&L alongside the daily equity change used by risk limits.
- Adjust protection beyond the initial cash amounts after submitting limit or stop entries and after fills; increased leg quantities and account trading locks retain their checks.
- Distinguish the Windows tab row from the chart toolbar and allow dragging the window from empty title-row space.
- Reset the chart view from the long-press menu on Android, iOS, and tablets; tablets also keep a dedicated reset button.
- Remove the redundant blue continuous-contract banner above charts on all platforms; contract details remain in the watchlist and order panel.

# v1.8.1

## 简体中文

🎉 UniTrading 更新至 **v1.8.1**！在 1.8.0 的历史回放、交易复盘和 Pine 指标功能基础上，本次增加系统代理支持并修复相关连接问题。

### 一、Bug 修复

- 修复 Windows 系统 HTTP 代理连接可能被错误地再次作为 SOCKS 代理处理的问题。
- 防止桌面券商客户端自动重发带请求体的交易请求。
- 改进商品类连续合约图表与 Bid、Ask 及实际下单月份不一致的问题，包括 GC、MGC、CL、MCL 等品种。
- 修复连续合约匹配成功后一段时间可能重新显示“等待报价”的问题，保持已匹配结果。
- 修复回放中新 K 线出现时，倒计时显示不正确的问题。
- 修复回放通过图表下单后，已成交订单仍残留“待确认”草稿的问题。
- 修复回放对象树中指标隐藏和删除无效的问题。
- 修复软日损状态屏蔽一致性盈利检查的问题。触及软日损或一致性上限后，会按对应规则自动平仓并限制当日开仓。

### 二、新功能

#### 1. 历史回放与本地模拟交易

- 新增历史回放，可选择期货品种、历史日期、模拟资金和考核规则。
- 支持播放、暂停、单步推进、调整速度、拖动进度条和日历定位；可使用分屏查看不同周期。
- 支持在回放图表中模拟市价、限价和突破单，以及设置止损、止盈和修改订单数量。回放交易使用本地模拟账户。
- 支持本地历史数据缓存，也可重新读取历史数据。

#### 2. 模拟账户考核规则

- 支持设置盈利目标、最大日亏损和最大总亏损。
- 日亏损规则提供**软止损、硬止损、无日止损**；回撤类型支持**静态、日终追踪、浮动追踪**。默认选择软止损和日终追踪。
- 新增一致性选项：**0%、20%、30%、40%、50%**。每日盈利上限按“盈利目标 × 一致性比例”计算，0% 表示不启用。
- 触及软日损或一致性盈利上限时，自动平仓、撤销挂单，并禁止当日新开仓；下一个交易日恢复。
- 达到盈利目标后自动平仓并弹出提示，可选择保存或临时保留本次回放，随后继续分析或通过“重选起点”重新开始。
- 支持设置是否允许持仓过夜；不允许时可设置自动平仓时间。

#### 3. 回放分析与记录

- 新增回放分析页面，展示净值曲线、总盈亏、胜率、平均盈亏比、月度和星期表现、分时段表现及交易频率。
- 支持查看已平仓交易明细、添加复盘备注、保存和删除回放记录。
- 未保存的回放可在当前回放界面临时分析，关闭回放后自动清除。

#### 4. 图表功能

- 新增 **ETH 电子交易时段 / RTH 常规交易时段**切换；常规时段模板支持 ES、NQ、CL、GC 及对应 Micro 合约。
- 新增图表时区设置，可选择整数 UTC 时区及纽约、芝加哥、伦敦等地区时区。
- 新增品种与周期水印，可在设置中开启或关闭。
- 新增图表对象层级调整，绘图和指标可置于顶层或底层，并支持撤销、重做。
- 支持分别设置上涨、下跌 K 线的实体、边框和影线颜色，并区分行情涨跌与 K 线配色。

#### 5. Pine 指标

- 支持在指标菜单中粘贴 **Pine v5/v6 子集**脚本，在主图或副图绘制曲线、信号、参考线、线段、标签和矩形等。
- 新建 Pine 指标默认提供布林带示例；脚本源码随图表配置或模板保存。

### 三、功能优化

- **系统代理：**Windows 和 macOS 的 Tradovate、Rithmic 请求及实时连接跟随系统代理，可配合 Clash、Clash Verge 等软件的规则模式。Android 和 iOS 使用各自的系统网络与 VPN 配置；具体路由取决于代理规则。代理变更后需重新连接已建立的实时连接。
- **行情列表：**新增连续合约更新按钮；多个品种可并发查询，匹配结果不明确时继续等待确认。
- **连续合约图表：**标题显示连续合约和对应月份合约，鼠标悬停可查看价格匹配提示；放大品种与周期水印。
- **图表缩放：**扩大可显示的 K 线数量，屏幕宽度和历史数据足够时，单个图表最多可显示约 **2400 根 K 线**。
- **图表下单：**优化图表右键和订单线操作，可从图表打开下单面板、提交订单并修改数量。
- **限价单：**买入和卖出限价单不再受当前盘口方向限制；触及或越过对手价时可能立即成交，仍按填写的限价提交。
- **回放界面：**优化创建回放面板、资产选择、考核规则、顶部状态栏和账户概览；播放控制、起点滑块和日期定位合并到同一栏。
- **图表设置与桌面退出：**图表时区和退出时保存布局位于“设置 → 外观与图表”。默认退出时自动保存图表和窗口布局，不再弹窗询问；关闭后退出时放弃本次布局修改。
- **平板界面：**优化 Android 平板和 iPad 的顶部工具栏、账户信息、侧栏及价格轴，为图表保留更多空间。部分调整已包含在后续发布的 v1.7.0 平板安装包中。

**安装与使用说明：**提供 Windows x64、macOS Apple Silicon、两个签名 Android APK（标准版和内置 GeckoView 版）以及未签名 iOS IPA。macOS 包未公证。iOS IPA 包含主应用和小组件，需使用有效的 Apple 证书和描述文件分别签名后才能安装；尚未在 iOS 真机验证。连续合约月份按价格推断；回放使用 K 线模拟成交，柱内价格顺序无法完整还原。实盘使用前请先在券商模拟账户核对行情、订单和风控。

## English

🎉 **UniTrading v1.8.1** builds on the historical replay, trade analysis, and Pine indicator features in 1.8.0, adding system proxy support and fixing related connection issues.

### 1. Bug Fixes

- Fixed Windows system HTTP proxy connections being incorrectly treated as SOCKS connections a second time.
- Prevented the desktop broker client from automatically replaying trading requests that contain a body.
- Improved cases where commodity continuous-contract charts did not match the Bid, Ask, or actual contract month used for orders, including GC, MGC, CL, MCL, and other products.
- Fixed an issue where a continuous contract could return to “Waiting for quotes” after it had already been matched. A successful match is now retained.
- Fixed an incorrect countdown when a new candle appeared during replay.
- Fixed an issue where a filled replay order could leave a “Pending confirmation” draft on the chart.
- Fixed indicator hiding and deletion in the replay object tree.
- Fixed an issue where a soft daily loss state could prevent the consistency profit limit from being checked. Reaching either limit now closes positions and restricts new entries for the rest of the trading day.

### 2. New Features

#### Historical Replay and Local Simulation

- Added historical replay with selectable futures products, date ranges, simulated account balances, and evaluation rules.
- Supports play, pause, single-step advancement, playback speed adjustment, a draggable timeline, and calendar navigation. Split charts can display different timeframes.
- Supports simulated market, limit, and stop orders, along with stop-loss and take-profit settings and order quantity changes. Replay trades use a local simulated account.
- Supports local historical data caching and reloading historical data.

#### Simulated Account Evaluation Rules

- Set a profit target, maximum daily loss, and maximum total loss.
- Choose from **soft stop, hard stop, or no daily stop**. Drawdown types include **static, end-of-day trailing, and floating trailing**. Soft stop and end-of-day trailing are selected by default.
- Added consistency options of **0%, 20%, 30%, 40%, and 50%**. The daily profit limit is calculated as the profit target multiplied by the selected percentage; 0% disables the rule.
- When the soft daily loss or consistency profit limit is reached, positions are closed, pending orders are cancelled, and new entries are blocked until the next trading day.
- When the profit target is reached, positions are closed automatically and a dialog appears. The replay can be saved or kept temporarily for analysis, after which a new simulation can be started using Reselect Start Point.
- Choose whether to allow overnight positions. If overnight holding is disabled, an automatic closing time can be configured.

#### Replay Analysis and Records

- Added a replay analysis page with an equity curve, total P&L, win rate, average win/loss ratio, monthly and weekday performance, performance by time of day, and trading frequency.
- View closed-trade details, add review notes, and save or delete replay records.
- Unsaved replay results remain available for temporary analysis and are cleared when the replay window is closed.

#### Chart Features

- Added **ETH electronic trading hours / RTH regular trading hours** switching. The regular-hours template supports ES, NQ, CL, GC, and their Micro contracts.
- Added chart time zone settings, including whole-hour UTC offsets and regional time zones such as New York, Chicago, and London.
- Added an optional symbol and timeframe watermark.
- Added chart object layering. Drawings and indicators can be brought to the front or sent to the back, with undo and redo support.
- Configure the bodies, borders, and wicks of rising and falling candles separately. Market price-change colors and candle colors can also be configured independently.

#### Pine Indicators

- Paste **a subset of Pine v5/v6** scripts in the indicator menu to draw curves, signals, reference lines, line segments, labels, and rectangles on the main chart or in a separate pane.
- New Pine indicators include a Bollinger Bands example by default. Script source is saved with the chart configuration or template.

### 3. Improvements

- **System proxy:** Tradovate and Rithmic requests and live connections on Windows and macOS follow the system proxy and can work with rule-based clients such as Clash and Clash Verge. Android and iOS use their system network and VPN configuration; actual routing depends on the proxy rules. Reconnect existing live connections after changing the proxy.
- **Market watch:** Added a continuous-contract refresh button. Multiple products can be queried concurrently, and ambiguous matches remain unconfirmed.
- **Continuous-contract charts:** The chart label shows the continuous symbol and its matched contract, with price-match details on hover. The symbol and timeframe watermark is larger.
- **Chart zoom:** Increased the number of visible candles. With sufficient screen width and historical data, a single chart can display approximately **2,400 candles**.
- **Chart order entry:** Improved chart context-menu and order-line controls. Users can open the order panel, submit orders, and change quantities from the chart.
- **Limit orders:** Buy and sell limit orders are no longer restricted by their direction relative to the current Bid or Ask. Orders at or through the opposing quote may fill immediately and are still submitted at the specified limit price.
- **Replay interface:** Refined the replay setup panel, asset selection, evaluation rules, header, and account overview. Playback controls, the start-point slider, and date navigation now share one row.
- **Chart settings and desktop exit:** Chart time zone and save-on-exit controls are under Settings → Appearance & chart. Chart and window layouts are saved automatically by default without an exit prompt; disabling this discards layout changes on exit.
- **Tablet interface:** Improved the top toolbar, account information, side panel, and price axis on Android tablets and iPad, leaving more space for the chart. Some changes were already included in later v1.7.0 tablet packages.

**Installation and usage:** The release includes Windows x64, macOS Apple Silicon, two signed Android APKs (standard and bundled GeckoView), and an unsigned iOS IPA. The macOS package is not notarized. The IPA contains the app and widget; both must be signed with valid Apple certificates and provisioning profiles before installation. The iOS build has not been verified on a physical device. Continuous-contract months are inferred from prices, and OHLC replay cannot recover the precise intrabar path. Verify quotes, orders, and risk controls in a broker demo account before live use.

# v1.8.0

## 简体中文

🎉 UniTrading 更新至 **v1.8.0**！本次更新新增历史回放与模拟考核、交易复盘分析和 Pine 指标支持，同时改进连续合约报价匹配、图表设置与下单操作。

### 一、Bug 修复

- 改进商品类连续合约图表与 Bid、Ask 及实际下单月份不一致的问题，包括 GC、MGC、CL、MCL 等品种。
- 修复连续合约匹配成功后一段时间可能重新显示“等待报价”的问题，保持已匹配结果。
- 修复回放中新 K 线出现时，倒计时显示不正确的问题。
- 修复回放通过图表下单后，已成交订单仍残留“待确认”草稿的问题。
- 修复回放对象树中指标隐藏和删除无效的问题。
- 修复软日损状态屏蔽一致性盈利检查的问题。触及软日损或一致性上限后，会按对应规则自动平仓并限制当日开仓。

### 二、新功能

#### 1. 历史回放与本地模拟交易

- 新增历史回放，可选择期货品种、历史日期、模拟资金和考核规则。
- 支持播放、暂停、单步推进、调整速度、拖动进度条和日历定位；可使用分屏查看不同周期。
- 支持在回放图表中模拟市价、限价和突破单，以及设置止损、止盈和修改订单数量。回放交易使用本地模拟账户。
- 支持本地历史数据缓存，也可重新读取历史数据。

#### 2. 模拟账户考核规则

- 支持设置盈利目标、最大日亏损和最大总亏损。
- 日亏损规则提供**软止损、硬止损、无日止损**；回撤类型支持**静态、日终追踪、浮动追踪**。默认选择软止损和日终追踪。
- 新增一致性选项：**0%、20%、30%、40%、50%**。每日盈利上限按“盈利目标 × 一致性比例”计算，0% 表示不启用。
- 触及软日损或一致性盈利上限时，自动平仓、撤销挂单，并禁止当日新开仓；下一个交易日恢复。
- 达到盈利目标后自动平仓并弹出提示，可选择保存或临时保留本次回放，随后继续分析或通过“重选起点”重新开始。
- 支持设置是否允许持仓过夜；不允许时可设置自动平仓时间。

#### 3. 回放分析与记录

- 新增回放分析页面，展示净值曲线、总盈亏、胜率、平均盈亏比、月度和星期表现、分时段表现及交易频率。
- 支持查看已平仓交易明细、添加复盘备注、保存和删除回放记录。
- 未保存的回放可在当前回放界面临时分析，关闭回放后自动清除。

#### 4. 图表功能

- 新增 **ETH 电子交易时段 / RTH 常规交易时段**切换；常规时段模板支持 ES、NQ、CL、GC 及对应 Micro 合约。
- 新增图表时区设置，可选择整数 UTC 时区及纽约、芝加哥、伦敦等地区时区。
- 新增品种与周期水印，可在设置中开启或关闭。
- 新增图表对象层级调整，绘图和指标可置于顶层或底层，并支持撤销、重做。
- 支持分别设置上涨、下跌 K 线的实体、边框和影线颜色，并区分行情涨跌与 K 线配色。

#### 5. Pine 指标

- 支持在指标菜单中粘贴 **Pine v5/v6 子集**脚本，在主图或副图绘制曲线、信号、参考线、线段、标签和矩形等。
- 新建 Pine 指标默认提供布林带示例；脚本源码随图表配置或模板保存。

### 三、功能优化

- **行情列表：**新增连续合约更新按钮；多个品种可并发查询，匹配结果不明确时继续等待确认。
- **连续合约图表：**标题显示连续合约和对应月份合约，鼠标悬停可查看价格匹配提示；放大品种与周期水印。
- **图表缩放：**扩大可显示的 K 线数量，屏幕宽度和历史数据足够时，单个图表最多可显示约 **2400 根 K 线**。
- **图表下单：**优化图表右键和订单线操作，可从图表打开下单面板、提交订单并修改数量。
- **限价单：**买入和卖出限价单不再受当前盘口方向限制；触及或越过对手价时可能立即成交，仍按填写的限价提交。
- **回放界面：**优化创建回放面板、资产选择、考核规则、顶部状态栏和账户概览；播放控制、起点滑块和日期定位合并到同一栏。
- **图表设置与桌面退出：**图表时区和退出时保存布局位于“设置 → 外观与图表”。默认退出时自动保存图表和窗口布局，不再弹窗询问；关闭后退出时放弃本次布局修改。
- **平板界面：**优化 Android 平板和 iPad 的顶部工具栏、账户信息、侧栏及价格轴，为图表保留更多空间。部分调整已包含在后续发布的 v1.7.0 平板安装包中。

**安装与使用说明：**提供 Windows x64、macOS Apple Silicon、两个签名 Android APK（标准版和内置 GeckoView 版）以及未签名 iOS IPA。macOS 包未公证。iOS IPA 包含主应用和小组件，需使用有效的 Apple 证书和描述文件分别签名后才能安装；尚未在 iOS 真机验证。连续合约月份按价格推断；回放使用 K 线模拟成交，柱内价格顺序无法完整还原。实盘使用前请先在券商模拟账户核对行情、订单和风控。

## English

🎉 **UniTrading v1.8.0** introduces historical replay, simulated evaluation accounts, trade analysis, and Pine indicator support. It also improves continuous-contract quote matching, chart settings, and order entry.

### 1. Bug Fixes

- Improved cases where commodity continuous-contract charts did not match the Bid, Ask, or actual contract month used for orders, including GC, MGC, CL, MCL, and other products.
- Fixed an issue where a continuous contract could return to “Waiting for quotes” after it had already been matched. A successful match is now retained.
- Fixed an incorrect countdown when a new candle appeared during replay.
- Fixed an issue where a filled replay order could leave a “Pending confirmation” draft on the chart.
- Fixed indicator hiding and deletion in the replay object tree.
- Fixed an issue where a soft daily loss state could prevent the consistency profit limit from being checked. Reaching either limit now closes positions and restricts new entries for the rest of the trading day.

### 2. New Features

#### Historical Replay and Local Simulation

- Added historical replay with selectable futures products, date ranges, simulated account balances, and evaluation rules.
- Supports play, pause, single-step advancement, playback speed adjustment, a draggable timeline, and calendar navigation. Split charts can display different timeframes.
- Supports simulated market, limit, and stop orders, along with stop-loss and take-profit settings and order quantity changes. Replay trades use a local simulated account.
- Supports local historical data caching and reloading historical data.

#### Simulated Account Evaluation Rules

- Set a profit target, maximum daily loss, and maximum total loss.
- Choose from **soft stop, hard stop, or no daily stop**. Drawdown types include **static, end-of-day trailing, and floating trailing**. Soft stop and end-of-day trailing are selected by default.
- Added consistency options of **0%, 20%, 30%, 40%, and 50%**. The daily profit limit is calculated as the profit target multiplied by the selected percentage; 0% disables the rule.
- When the soft daily loss or consistency profit limit is reached, positions are closed, pending orders are cancelled, and new entries are blocked until the next trading day.
- When the profit target is reached, positions are closed automatically and a dialog appears. The replay can be saved or kept temporarily for analysis, after which a new simulation can be started using Reselect Start Point.
- Choose whether to allow overnight positions. If overnight holding is disabled, an automatic closing time can be configured.

#### Replay Analysis and Records

- Added a replay analysis page with an equity curve, total P&L, win rate, average win/loss ratio, monthly and weekday performance, performance by time of day, and trading frequency.
- View closed-trade details, add review notes, and save or delete replay records.
- Unsaved replay results remain available for temporary analysis and are cleared when the replay window is closed.

#### Chart Features

- Added **ETH electronic trading hours / RTH regular trading hours** switching. The regular-hours template supports ES, NQ, CL, GC, and their Micro contracts.
- Added chart time zone settings, including whole-hour UTC offsets and regional time zones such as New York, Chicago, and London.
- Added an optional symbol and timeframe watermark.
- Added chart object layering. Drawings and indicators can be brought to the front or sent to the back, with undo and redo support.
- Configure the bodies, borders, and wicks of rising and falling candles separately. Market price-change colors and candle colors can also be configured independently.

#### Pine Indicators

- Paste **a subset of Pine v5/v6** scripts in the indicator menu to draw curves, signals, reference lines, line segments, labels, and rectangles on the main chart or in a separate pane.
- New Pine indicators include a Bollinger Bands example by default. Script source is saved with the chart configuration or template.

### 3. Improvements

- **Market watch:** Added a continuous-contract refresh button. Multiple products can be queried concurrently, and ambiguous matches remain unconfirmed.
- **Continuous-contract charts:** The chart label shows the continuous symbol and its matched contract, with price-match details on hover. The symbol and timeframe watermark is larger.
- **Chart zoom:** Increased the number of visible candles. With sufficient screen width and historical data, a single chart can display approximately **2,400 candles**.
- **Chart order entry:** Improved chart context-menu and order-line controls. Users can open the order panel, submit orders, and change quantities from the chart.
- **Limit orders:** Buy and sell limit orders are no longer restricted by their direction relative to the current Bid or Ask. Orders at or through the opposing quote may fill immediately and are still submitted at the specified limit price.
- **Replay interface:** Refined the replay setup panel, asset selection, evaluation rules, header, and account overview. Playback controls, the start-point slider, and date navigation now share one row.
- **Chart settings and desktop exit:** Chart time zone and save-on-exit controls are under Settings → Appearance & chart. Chart and window layouts are saved automatically by default without an exit prompt; disabling this discards layout changes on exit.
- **Tablet interface:** Improved the top toolbar, account information, side panel, and price axis on Android tablets and iPad, leaving more space for the chart. Some changes were already included in later v1.7.0 tablet packages.

**Installation and usage:** The release includes Windows x64, macOS Apple Silicon, two signed Android APKs (standard and bundled GeckoView), and an unsigned iOS IPA. The macOS package is not notarized. The IPA contains the app and widget; both must be signed with valid Apple certificates and provisioning profiles before installation. The iOS build has not been verified on a physical device. Continuous-contract months are inferred from prices, and OHLC replay cannot recover the precise intrabar path. Verify quotes, orders, and risk controls in a broker demo account before live use.

# v1.7.0

## 简体中文

🎉 UniTrading 更新至 **v1.7.0**！本次更新整合 [PR #4](https://github.com/Mind2Money/UniTrading/pull/4) 和 [PR #5](https://github.com/Mind2Money/UniTrading/pull/5)，带来桌面多窗口、多图布局、平板界面、盘口和图表改进，以及连续合约行情修复。

📖 **新功能使用说明**

1. 在主窗口顶部标签栏末尾点击“+”新建图表标签；桌面端可将标签拖出为子窗口，也可拖回。标签支持拖动排序。
2. 使用图表的“布局”选择多图排列，并拖动分隔线调整比例；各子图可分别设置品种、周期、指标和绘图。
3. 右键或长按图表选择下单方式后，先在下单界面填写并确认订单；桌面和平板使用右侧下单栏。
4. 子窗口可选择交易子账户，窗口下方显示该账户的资金及回撤信息；关闭软件时可保存或放弃窗口和图表修改。

🖥️ **桌面与平板**

✅ 图表标签可以新建、切换、排序、拖出和收回；每个布局保存图表、分隔比例、周期、指标和绘图。新建窗口入口位于主窗口标签末尾。
✅ 独立子窗口提供行情、DOM、下单及交易侧栏，并支持选择子账户、查看账户资金与回撤；交易账户不可用时暂停下单。两个平仓入口保留确认步骤。
✅ 退出桌面软件时确认退出；存在修改时可选择保存或放弃。重启后恢复已保存的布局与窗口。
✅ Android 平板和 iPad 使用适配平板的桌面式交易界面，支持图表标签和排序；平板标签不能拖出为独立系统窗口。
✅ 优化 Windows 标题栏标签和行情显示，修复标签操作及重启后行情刷新问题；修复 Android 横屏键盘弹出时的界面和输入焦点问题。

📈 **图表与行情**

✅ 新增可调整大小的多图布局、只读 DOM 盘口、成交量柱和当日 VWAP。盘口深度取决于 Tradovate 行情权限，VWAP 根据已加载的日内 K 线近似计算。
✅ 指标曲线可分别设置线宽和线型；改进价格轴、缩放、撤销、图表右键菜单以及北京时间显示。
✅ 修复 @MCL 连续图表与当前实际交易合约 K 线不一致的问题；确认当前主力前暂停显示。图表使用当前主力合约的历史，不拼接旧月份。
✅ 当实际合约有成交而连续合约图表停滞或明显落后时，限频重订阅连续行情，不根据报价拼造 K 线。实时券商连接仍需验证，数据源延迟无法由此消除。
✅ 修复部分可单独修改的止损、止盈线无法拖动的问题，改单仍遵循原有确认与风控流程。

📦 **下载与注意事项**

✅ 提供 Windows x64、macOS Apple Silicon、Android 标准版和内置 GeckoView 版；macOS 包未公证。
⚠️ iOS IPA 为**未签名版本**，不能直接安装，需自行使用有效的 Apple 签名与描述文件重新签名；本次未在 iOS 真机或真实交易账户验证。实盘使用前请先在模拟账户核对行情、下单和风控。

## English

🎉 **UniTrading v1.7.0** combines [PR #4](https://github.com/Mind2Money/UniTrading/pull/4) and [PR #5](https://github.com/Mind2Money/UniTrading/pull/5), adding desktop workspaces, multi-chart layouts, a tablet interface, DOM and chart improvements, and continuous-contract fixes.

📖 **Getting started**

1. Use the + at the end of the main window's tab bar to create a chart tab. On desktop, drag a tab out into a window and back, or reorder tabs.
2. Choose a multi-chart layout and drag its dividers. Each chart keeps its own symbol, timeframe, indicators and drawings.
3. Choose an order from the chart context or long-press menu, then complete and confirm it in the order form; desktop and tablets use the right-hand order panel.
4. A detached window can select a trading subaccount and shows that account's funds and drawdown. On desktop exit, save or discard workspace changes.

🖥️ **Desktop and tablets**

✅ Save and restore chart layouts and detached windows. Detached windows have market, read-only DOM, order and trade panels, account selection and account figures; unavailable accounts cannot trade and flatten actions still require confirmation.
✅ Android tablets and iPad use a desktop-style interface with sortable chart tabs; tablets cannot detach tabs into system windows. Desktop exit requires confirmation and offers save or discard when modified.
✅ Fix Windows title-bar tab interactions and restored quotes, and Android landscape keyboard layout and focus.

📈 **Charts and markets**

✅ Add resizable multi-chart layouts, read-only DOM, volume and session VWAP. DOM depth depends on Tradovate permissions; VWAP is an approximation from loaded intraday bars.
✅ Configure indicator line width and style; improve chart scaling, axes, undo, menus and Beijing-time display.
✅ Align @MCL bars with the verified current execution contract, hiding the chart until it is confirmed. History comes from the current contract and is not back-adjusted or spliced.
✅ Rate-limit resubscription when continuous bars stall or substantially lag a trading dated contract; no bars are fabricated from quotes. Live-broker testing is still outstanding and upstream delays can remain.
✅ Restore dragging of individually editable stop and target lines, retaining existing confirmation and risk checks.

📦 **Downloads and limitations**

✅ Windows x64, macOS Apple Silicon, Android standard and bundled GeckoView builds are provided; the macOS build is not notarized.
⚠️ The iOS IPA is **unsigned** and cannot be installed as-is. Re-sign it with a valid Apple certificate and provisioning profile. This release has not been tested on an iOS device or a live trading account; verify market data, orders and risk controls on a demo account first.

# v1.6.0

## 简体中文

🎉 UniTrading 更新至 **v1.6.0**！新增子账户风控（交易锁定、手数与品种限制、订单风控、平仓此子账户和全部子账户）、手机的停靠下单栏和独立弹窗、图表长按菜单与市价下单、图表锁定和跟随现价的自动价格轴，以及入场后添加止损止盈和成交音效。

🙏 **特别鸣谢**
感谢 DC 群的 @XAU真爱粉 提交 [PR #3](https://github.com/Mind2Money/UniTrading/pull/3)：子账户风控（交易锁定、手数与品种限制、订单风控、平仓此子账户和全部子账户）、手机的停靠下单栏和独立弹窗、交易分析的本机平仓缓存，以及收藏周期按时长排序都来自这次贡献。

📖 **新功能使用说明**
1. 子账户风控：先在顶部“交易子账户”下拉里选中要管理的子账户，再打开「设置 → 子账户风控」，分别设置“交易锁定”“手数与品种限制”“订单风控”
2. 平仓：账户页“交易”页签顶部的“平仓此子账户”“平仓全部子账户”，确认框列出要处理和要跳过的子账户
3. 手机下单界面：在「设置 → 交易 → 下单界面」里选上滑面板、停靠下单栏或独立弹窗

🛡️ **子账户风控**
✅ 「设置 → 子账户风控」新增三项按子账户保存的规则：交易锁定、手数与品种限制、订单风控。平仓、撤单、收紧止损和挂减仓单不受这些规则限制（两个平仓按钮执行期间除外）；减仓单指与持仓方向相反、连同已挂的同方向单最多也只成交到持仓数量的单，不论哪几张先成交，持仓都不会反向。已挂的减仓单已经覆盖持仓时，再挂的反向单在交易锁定期间和禁止交易的品种里被拒（开启订单风控时只算手挂的单，券商自己的括号腿不算），提示先撤销或减少已挂的减仓单，或直接平仓；给持仓挂止损单例外（连同已挂的止损不超过持仓），例如只挂着满仓止盈时照样能挂止损，它和止盈都成交时持仓会反向；已有满仓止损时再叠挂的止损不算例外。交易锁定、禁止交易的品种和最大持仓都不拦与持仓反向的挂单改价和减量，不论它的数量多少（暂停期间止损只能收紧）；超过持仓的这类挂单移到能立即成交的价位，会马上成交并让持仓反向
✅ 交易锁定：券商当日总盈亏达到亏损上限或盈利目标后，这个子账户暂停开仓、加仓和放宽止损（持仓仍可能经上一条所说的挂单反向），直到券商报告下一个交易日；盈亏回落、切换账户、重启或停用规则都不会提前解锁。选“平仓并锁定”时，触发后先撤会开仓、加仓或反手的挂单，再平掉全部持仓，止损止盈单由应用留到平仓确认后再撤
✅ 交易锁定规则可以冻结到下一交易日（周五冻结到下周一）或下周一，冻结期间不能修改或停用；冻结按券商交易日计算，改本机时间不会解冻，结束后券商数据暂时过时也不会重新冻结；冻结时券商快照已过时，应用先重取一次交易日，等待时表单显示“正在向券商获取交易日…”；券商答复之前关闭表单即放弃，不保存，答复到了之后保存照常完成
✅ 手数与品种限制：最大持仓把每个品种挂单全部成交后可能出现的最大持仓相加，期货按整数张，止损、止盈等减仓单不占额度；同一组括号单的止损和止盈只按较大的一条计，券商没有标明成组的单按全部数量计，等入场成交的括号腿不计；超过上限时新单和加量只能是减仓单，或是不让总量变大的新止损单，不能反手，挂单都可以撤、改价或减量；禁止交易的品种可以写根代码（MES 包括 @MES 和各月份合约）或具体月份
✅ 订单风控：新开仓单按设置的金额自动带上止损止盈；或者按单笔风险金额和止损价计算数量，另设单笔最大数量，在图表上拖动草稿止损线时实时显示算出的数量。图表右键和键盘下单同样适用。减仓单不加止损止盈，所以连同已挂的手挂减仓单（止损、止盈等）会超过持仓的反向单（保护止损除外）在发出前被拒；券商括号单（包括只带止损或只带止盈的）旁的分批平仓照常发出，之后请把括号腿减到剩余持仓。改挂单和止损止盈时亏损和利润也不能越过设置的金额；与持仓反向的挂单（单独修改的止损止盈腿，手挂的止损单、限价单）加量后须仍是减仓单或不超过持仓的止损单，提示写明是它自己超过持仓，还是连同其他减仓单超过；单独修改的止损止盈腿往不利于持仓的方向移动或者加量时，按持仓数量检查金额，只改这条腿分几步也放不宽，价位不变只减量总是可以；新挂的止损单（数量不超过持仓）不按金额检查，所以把腿改小或撤掉后再新挂止损，合计亏损可以超过设置的金额。Rithmic 挂单的止损止盈随入场价一起移动
✅ 账户页“交易”页签新增“平仓此子账户”和“平仓全部子账户”：先撤会开仓、加仓或反手的挂单，平仓确认后再撤止损止盈。“全部”包括本应用所有登录下的子账户，Live 也在内；只读和未连接的子账户列出但跳过。开启“跳过交易确认”时也要确认
✅ 本机风控记录读不出时，所有子账户暂停开仓，设置里出现“重置风控设置”，确认后清除这台设备上的全部风控规则
✅ 自动平仓没有确认完成时，不论当前在哪个页面都会弹出提示，写明是哪个子账户，请到券商核对持仓和挂单；提示一直留到点关闭为止，被下单结果等其他提示暂时顶替后会重新出现，切换子账户、Android 因深色模式、字号或语言变化重建界面也不会清掉；自动平仓进行中界面被重建时不会重发指令，提示自动平仓被中断、结果待核对
⚠️ 交易锁定需要券商报告交易日，目前只有 Tradovate 能用，Rithmic 和本地模拟上不可用。Tradovate 上每个设了交易锁定的子账户约每 20 秒多一次资金快照请求，和下单指令排在同一个请求队列里
⚠️ 规则只在这台设备上的 UniTrading 里生效，券商网站、其他终端和其他设备不受限制；应用退出、被系统挂起或断线时不检查盈亏，也不会自动平仓
⚠️ 开启金额止损止盈后，Tradovate 和 Rithmic 上已有持仓的合约不能再加仓：应用不在已有净仓上叠加括号单
⚠️ 每条指令按检查时券商快照里的持仓和挂单判断：在 Tradovate 上很快地连按两次市价下单时，第二笔可能在第一笔成交之前按原来的持仓检查，锁定期间也可能因此反手
⚠️ Tradovate 的平仓请求本身会撤掉该合约的全部挂单：自动平仓或平仓按钮没有完成时，止损可能已被券商撤掉，请到券商核对
⚠️ 以上功能只经过离线测试，没有在真实 Tradovate 或 Rithmic 账户上运行；Android 只做了编译检查

📱 **手机下单界面**
✅ 「设置 → 交易 → 下单界面」可选上滑面板（默认，就是原来的下单面板）、停靠下单栏或独立弹窗
✅ 停靠下单栏竖屏在图表下方、横屏在图表右侧，不遮挡 K 线；止损止盈开关和价格始终可见，数量滑动条、参考 SL / TP 和预估放在“更多设置”里，展开与否会记住，下一单和重启后照旧；最小化再展开，表单的滚动位置和预估的展开状态不变
✅ 独立弹窗在对话框里下单：点 ×、按返回或点对话框外面只是收起，草稿留在图表上，底部按钮变成“继续下单”，点它接着编辑；这时再按返回，或点“取消订单”、图上草稿线的“×”，丢弃草稿
⚠️ 停靠下单栏和独立弹窗只在桌面测试中验证过，手势、键盘和系统返回没有在 Android 设备上试过

🧾 **下单确认**
✅ 确认框显示止损价和止盈价，没有设置时写“未设置”；市价单的这两项标为预估，券商的提示也显示在确认框里，例如 Rithmic 市价单的括号按实际成交价生成。横屏手机上放不下时内容可以滚动，确认按钮不可用的原因排在券商提示前面

👤 **账户页与交易分析**
✅ 资金（余额、净值、今日盈亏、保证金）和回撤与风险移到账户页“总览”，“交易”页签放持仓、挂单、历史和两个平仓按钮
✅ 交易分析把这台设备同步到的平仓记录在本机保留 30 天，券商不再返回的较早记录也计入统计，总览的“已加载历史净盈亏”同样计入；页眉写明本机记录从哪一天开始
✅ 部分平仓记录的净盈亏待确认时，总览和分析页一样合计净盈亏已知的记录，并写明另有几笔未计入，不再整项显示“—”；全部待确认时仍显示“—”，并写明几笔未计入
✅ 清除已保存登录时删除这些记录；断开已保存的登录时保留，重新连接后照常计入；断开没有保存的登录（例如没勾选记住密码的 Rithmic 登录）时一并删除
⚠️ 只记录应用运行并选中该子账户时同步到的记录，不会向券商补取更早的历史；记录以明文 JSON 存在应用数据目录，没有像已保存的登录那样加密

📈 **图表**
✅ 工具栏上的收藏周期按时长从短到长排列，未收藏的当前周期排在最后
✅ 图表空白处的菜单新增“买入市价”“卖出市价”两项，排在限价单、突破单前面，数量取下单面板，走与下单面板相同的校验、订单风控和确认；没有报价或交易商不支持市价单时不显示
✅ 手机和触屏上长按图表打开与右键相同的菜单：按在绘图上打开绘图菜单，按在订单线或其标签上打开线上按钮的菜单，按在空白处打开画水平线和下单的菜单，并在按住的位置显示十字线。都不命中时（例如价格轴、指标副图）仍按原来显示十字线和数值提示
⚠️ 长按菜单只在桌面测试中用模拟触摸验证过，没有在 Android 设备上试过；菜单下单没有在 Tradovate、Rithmic 账户上实际下单
✅ 桌面图表可以加锁：点图表下方缩放按钮条最右边的锁，加锁后鼠标滚轮不再缩放，而是前后移动图表（向前滚看更早的 K 线，向后滚回到较新的 K 线），价格轴上的滚轮也不再缩放价格；拖动、按钮和双指缩放照常可用。锁定状态会记住，重启后照旧
✅ 打开图表时价格轴不再拉得很大：图表停在最新 K 线时，自动价格轴以现价居中，高度按可见 K 线计算，持仓、止损止盈和挂单价位仍保留在图内，离现价较远的叠加指标（如 MA、BOLL）可能超出图外；现价离中线超过图高的四分之一才重新居中，不会每跳一下就晃动。以前手动拉过的价格轴只在回看历史的视图里恢复，停在最新 K 线的视图打开时改用自动价格轴；保存的价格轴与当前行情对不上（价格已远离、或单位不同）时也改用自动价格轴

🔊 **成交音效**
✅ 「设置 → 交易」新增“成交音效”开关，默认开启，并写明这是搞笑功能：入场、止盈、止损成交时各播放一段搞笑音效
✅ 关闭后成交不再出声，正在播放的片段立即停止；关闭期间的成交不会在重新打开后补播

🛡️ **入场后添加止损止盈**
✅ Tradovate 和 Rithmic 的持仓可以在入场后添加止损、止盈：在图表持仓线上拖出 SL / TP，或在交易页点持仓的“止损/止盈”填写价格。止损以普通 Stop 单、止盈以普通 Limit 单下到交易商，数量等于当前持仓
✅ 止损和止盈同时添加时作为一组 OCO 提交（Tradovate `placeOCO`，Rithmic OCO 请求）：成交一条，交易商服务器撤销另一条，软件关闭后同样有效
✅ 已有一条、再加另一条时，软件先撤销已有那条，服务器确认撤销后，再把两条作为一组 OCO 重新提交。撤销到重新下单之间约 1–2 秒没有这条保护；若已有那条在撤销前成交，不再下单；若 OCO 被拒，提示仓位当前缺少这条保护
✅ 软件下的止损止盈带有标签，单独一条也显示为该仓位的 SL / TP，可以拖动改价；其他来源、没有关联的反向单仍显示为“待确认”
⚠️ 只经过离线测试，没有在 Tradovate、Rithmic 账户上实际下单。Rithmic 的 OCO 请求（模板 328）字段取自开源库 rithmic-rs，没有在真实服务器上发过；单独撤销 OCO 中的一条时，交易商是否同时撤销另一条也未核实，撤单后请看仓位上的保护是否还在

## English

🎉 UniTrading is now **v1.6.0**! It adds sub-account risk controls (trading lock, lot and symbol limits, order risk, and flattening one account or all of them), the docked order bar and popup order page on phones, long-press menus and market orders on the chart, a chart lock and an automatic price axis that follows the current price, stops and targets added after entry, and fill sounds.

🙏 **Special thanks**
Thanks to @XAU真爱粉 from our Discord for [PR #3](https://github.com/Mind2Money/UniTrading/pull/3): the sub-account risk controls (trading lock, lot and symbol limits, order risk, and flattening one account or all of them), the docked and popup phone order pages, the local cache of closed trades for analytics and the starred intervals sorted by length all come from it.

📖 **How to use the new features**
1. Sub-account risk controls: pick the account in the "trading account" picker at the top, then open Settings → Sub-account risk and set up "trading lock", "lot and symbol limits" and "order risk"
2. Flattening: "flatten this account" and "flatten all accounts" sit at the top of the Trading tab of the account page; the confirmation lists the accounts it will work on and the ones it skips
3. Phone order page: choose the slide-up sheet, the docked bar or the popup under Settings → Trading → Order page

🛡️ **Sub-account risk controls**
✅ Settings → Sub-account risk has three rules, kept per trading account: trading lock, lot and symbol limits, and order risk. Closing, cancelling, tightening a stop and placing an order that only reduces a position are not blocked, except while a flatten button is running; such an order is on the opposite side and, together with the orders already working on that side, can fill no more than the position, so whatever fills first the position cannot reverse. When the working exits already cover the position, another order against it is refused during a trading lock, in a blocked symbol and with order risk on, with a note to cancel or reduce those exits first, or to close the position; with order risk on only the exits placed by hand count, not the broker's own bracket legs; a stop for the position that fits in it together with the stops already working is the exception and still goes, as beside a working target of the whole position (if both fill the position reverses), but a second full stop beside a working one is no exception. A trading lock, a blocked symbol and the lot cap let any working order against the position be moved or reduced, whatever its size (during a pause a stop only tightens); one larger than the position, moved to a price that fills at once, fills and reverses the position
✅ Trading lock: once the broker's day P&L reaches the loss limit or the profit target, the account cannot open, add or loosen a stop (the working orders above can still reverse the position) until the broker reports the next trading day; a P&L that comes back, switching accounts, restarting or turning the rule off does not end it early. With "flatten and lock" a trigger also cancels the orders that could open, add or reverse and closes every position; the app keeps stops and targets until the close is confirmed
✅ The trading lock rule can be frozen until the next trading day (a Friday's until Monday) or the next Monday, and cannot be changed or turned off meanwhile; the freeze follows the broker's trading day, so changing the device clock does not end it, and once it has ended a broker snapshot that goes stale does not bring it back; when the broker's snapshot is old, freezing fetches the trading day once and the form says so while it waits; closing the form before the broker answers gives up without saving, and once the answer is in the save completes
✅ Lot and symbol limits: the cap adds up, per symbol, the largest position the working orders could leave if they all filled, in whole contracts for futures, so stops, targets and other reducing orders take none of it; the stop and target of one bracket count as the larger of the two, orders the broker does not group count in full, and the bracket of an entry that has not filled counts for nothing; over the cap a new or raised order passes only if it reduces a position, or is a new stop for it that does not raise the total, never a reversal, and any working order can still be cancelled, moved or reduced; a blocked symbol is a root (MES covers @MES and every MES month) or a single month
✅ Order risk: new opening orders get a stop and target from cash amounts; or the quantity comes from a risk amount and the stop price, with a maximum per order, and dragging the draft stop on the chart shows the quantity as you go. Orders from the chart's context menu and the trading keys follow the same rule. Orders that reduce a position get no stop or target, so one against the position that could fill more than it together with the working exits placed by hand (stops and targets the broker does not hold as its protection) is refused before it is sent, unless it is a protective stop; a scale-out beside the position's own broker bracket, one-legged or OCO, goes as usual, and the bracket legs should then be cut to what is left. Changing an order or its stop and target cannot go past the amounts either; an order against the position raised by an edit (a stop or target leg changed on its own, a stop or limit placed by hand) has to stay a reducing order or a stop no larger than the position, and the refusal says whether the order itself or the exits beside it exceed the position; a stop or target leg changed on its own is held to the amounts, for no more than the position, when it moves against the position or takes more lots, so no number of edits of that leg loosens it, and cutting it at the same price always passes; a new stop no larger than the position is not held to the amounts, so stops placed after the leg is cut or cancelled can lose more than the amount in total. On Rithmic a pending entry's stop and target move with its price
✅ The Trading tab of the account page has "flatten this account" and "flatten all accounts": orders that could open, add or reverse are cancelled first, stops and targets once the close is confirmed. "All" covers the accounts of every login in the app, Live included; view-only accounts and those of logins that are not connected are listed and skipped. Both ask for confirmation even with confirmations turned off
✅ When the risk rules saved on the device cannot be read, every account stops opening positions and Settings offers "reset risk settings", which clears all risk rules on this device once you confirm
✅ When an automatic flatten ends without being confirmed, a notice naming the account shows on whatever page is open, asking you to check the positions and orders at the broker; it stays until you close it, comes back after another notice such as an order result has taken its place, and is not cleared by switching accounts or by Android rebuilding the screen for dark mode, font size or language; a flatten cut off by such a rebuild is not sent again, and a notice says it was interrupted and its outcome needs checking
⚠️ The trading lock needs the broker's trading day, which only Tradovate reports, so it is not available on Rithmic or the local demo. On Tradovate each account with a trading lock adds a cash snapshot request about every 20 seconds, in the same request queue as orders
⚠️ The rules apply to UniTrading on this device only: the broker's website, other platforms and other devices are not limited by them, and nothing is checked or flattened while the app is closed, suspended by the system or disconnected
⚠️ With cash brackets on, Tradovate and Rithmic accounts cannot add to a contract they already hold: the app does not put a new bracket on an existing net position
⚠️ Each command is checked against the positions and orders in the broker's snapshot of that moment: on Tradovate, a second market order sent in quick succession can be checked before the first has filled, against the old position, so it can reverse a position even during a lock
⚠️ Tradovate's close request cancels the contract's working orders itself: when an automatic flatten or a flatten button does not finish, the stop may already be gone at the broker, so check there
⚠️ All of this was only checked in offline tests, never on a real Tradovate or Rithmic account; on Android it was only compiled

📱 **Phone order page**
✅ Settings → Trading → Order page offers the slide-up sheet (the default, and the order panel you had), a docked order bar and a popup
✅ The docked bar sits below the chart in portrait and beside it in landscape, so it covers no bars; the stop and target switches and prices are always shown, while the quantity slider, the reference SL / TP and the estimates wait behind "more settings", which stays open or closed as you left it, also after a restart; minimizing and restoring it keeps the form scrolled and folded as it was
✅ The popup is a dialog: ×, back or a tap beside it only puts it away and leaves the draft on the chart, where the bottom button turns into "resume order" and opens it again; back at that point, "cancel order", or the × on the draft line on the chart drops the draft
⚠️ The docked bar and the popup were only checked in desktop tests; gestures, the keyboard and system back have not been tried on an Android device

🧾 **Order confirmation**
✅ The confirmation shows the stop and target prices, or "not set"; for a market order they are marked as estimates, and the broker's notes show there too, such as Rithmic building a market order's bracket from the fill price. On a phone held sideways its content scrolls, and the reason the confirm button is off comes before the broker's notes

👤 **Account page and analytics**
✅ Funds (balance, equity, day P&L, margin) and drawdown and risk move to the Overview tab of the account page; the Trading tab has positions, orders, history and the two flatten buttons
✅ Analytics keeps the closed trades this device synchronized for 30 days, so older trades the broker no longer returns still count, in the overview's net result of the loaded history too; the header says from which day the device has them
✅ When some closed trades have no net result yet, the overview adds up the known ones as the analytics page does and says how many it left out, instead of showing "—" for the whole figure; when none is known it still shows "—", with the number of trades left out
✅ Forgetting the saved logins deletes them; disconnecting a saved login keeps them, and they count again once it reconnects, while disconnecting a login that is not saved (such as a Rithmic login without "remember") deletes them too
⚠️ Only trades synchronized while the app ran with that account selected are kept, and no older history is fetched from the broker; they are stored as plain JSON in the app's data folder, not encrypted like the saved logins

📈 **Charts**
✅ Starred intervals on the toolbar run from shortest to longest, with a current interval that is not starred at the end
✅ The chart's menu on the empty plot has "buy market" and "sell market", above the limit and stop orders; they carry the order panel's quantity and go through the same checks, order risk and confirmation as the panel, and they are left out without a quote or on a broker without market orders
✅ On phones and touch screens a long press on the chart opens the menu a right click does: on a drawing the drawing's menu, on an order line or its label the line's buttons, on the empty plot the horizontal line and the orders, with the crosshair at the finger. Where nothing opens (the price axis, an indicator pane) the press shows the crosshair and the values tooltip as before
⚠️ The long-press menus were only checked with simulated touch in desktop tests, not on an Android device; orders from the menu have not been placed on a Tradovate or Rithmic account
✅ The desktop chart can be locked with the lock at the right end of the zoom buttons below the chart. While it is locked the mouse wheel moves the chart through time instead of zooming (roll away from you for earlier bars, towards you for later ones), and the wheel over the price axis no longer zooms the prices; dragging, the buttons and pinch zoom work as before. The lock is remembered across restarts
✅ A chart no longer opens with a stretched price axis: while it shows the newest bar, the automatic axis is centred on the current price and as tall as the visible bars need, with positions, stops, targets and orders still kept in view, while overlay indicators far from the price, such as MA or BOLL, may fall outside it. It only centres again once the price moves more than a quarter of the height from the middle, so it does not jump at every tick. A price axis set by hand now comes back only with a view of the past; a view on the newest bar opens on the automatic axis, and so does a saved axis that no longer fits the market (the price moved away, or other price units)

🔊 **Fill sounds**
✅ Settings → Trading has a new "fill sounds" switch, on by default, and it says the sounds are a joke feature: a funny clip plays on an entry, take-profit or stop-loss fill
✅ Switched off, fills are silent and a clip that is playing stops at once; a fill that happened while it was off is not played after it is switched back on

🛡️ **Stop loss and take profit after entry**
✅ Tradovate and Rithmic positions can take a stop loss and take profit after entry: drag SL / TP out of the position line on the chart, or enter prices under "Stop loss / take profit" on the position in the trade page. The stop goes to the broker as a plain Stop order and the target as a plain Limit order, sized to the position
✅ Added together, they go out as one OCO pair (Tradovate `placeOCO`, the Rithmic OCO request): when one fills, the broker's server cancels the other, also while the app is closed
✅ With one line in place, adding the other cancels it first and, once the server confirms the cancel, places both lines again as one OCO pair. The position goes without that line for about 1–2 seconds in between; if it filled before the cancel, nothing more is sent; if the OCO pair is rejected, the app says the position is now missing that line
✅ Stops and targets the app places carry a tag, so a single one also shows as the position's SL / TP and can be dragged to a new price; unlinked opposite orders from elsewhere still show as unresolved
⚠️ Tested offline only; no order has been placed this way on a Tradovate or Rithmic account. The Rithmic OCO request (template 328) follows the open-source rithmic-rs library and has never been sent to a live server. Whether a broker also cancels the other line when one line of an OCO pair is cancelled on its own is not confirmed: check the position's protection after such a cancel

# v1.5.0

## 简体中文

🎉 UniTrading 更新至 **v1.5.0**！新增账户页与交易分析、账户别名、多图表窗口和面板独立窗口、秒级周期、手机双指缩放、图表右键下单和键盘下单，Android 新增内置浏览器版安装包。

🙏 **特别鸣谢**
感谢 DC 群的 @XAU真爱粉 提交 [PR #2](https://github.com/Mind2Money/UniTrading/pull/2)：账户页（总览 / 交易 / 分析）、交易分析与盈亏日历、双指缩放、手机常驻收藏周期和短横屏布局都来自这次贡献。

📖 **新功能使用说明**
1. 切换账户与别名：顶部“登录账户”“交易子账户”两个下拉直接切换；点下拉里每行右侧的铅笔可以起别名，留空保存即恢复原名，别名只存在本机
2. 账户页与交易分析：手机点底部第一个“账户”，桌面点顶栏“账户总览”；“分析”页按合约和时区（芝加哥 / 北京 / UTC）看净盈亏、胜率、盈利因子和最大回撤，点盈亏日历的某一天看当日明细，“交易明细”列出本月的平仓记录
3. 手机图表：双指张合缩放、双指移动平移；工具栏常驻显示收藏周期，点 ▾ 打开全部周期，在菜单里点星号收藏或取消
4. 秒级周期：周期菜单的“秒”分组，或在“添加自定义周期”里选“秒”作单位
5. 多图表与独立窗口（桌面）：最右侧面板栏底部的“窗口”菜单可以把面板移到独立窗口，“新建图表窗口”同时打开多个图表
6. 右键与键盘下单（桌面）：在图表空白处右键画水平线或挂限价单、突破单；在「设置 → 交易」打开“键盘下单”，点一下图表后按 W / S（或 ↑ / ↓）市价买卖
7. 绘图默认设置：绘图设置对话框底部点“保存为默认”，之后新画的同类绘图都用这份设置
8. 单独修改止损止盈：无法配对的止损止盈，在图表上拖动它的线改价，或在交易页点保护单上的铅笔修改
9. 内置浏览器版：鸿蒙等系统 WebView 不满足要求、登录不了 Tradovate 的手机，安装文件名以 `-webview.apk` 结尾的版本

📱 **Android 安装包**
✅ 发布页新增内置浏览器版 APK（文件名以 `-webview.apk` 结尾，约 95 MB，只支持 arm64）：Tradovate 登录改用 APK 自带的 GeckoView，不依赖手机的 System WebView，鸿蒙等系统 WebView 不满足要求的手机可以安装这个版本
✅ 两个版本的包名和签名相同，可以直接互相覆盖安装并保留数据；应用内更新只更新到同类型的安装包
✅ 标准版不再因为 WebView 不支持独立配置而拒绝登录，这种情况下 Demo 和 Live 共用网站登录状态；确实缺少必需能力时，提示写明缺哪一项和 WebView 版本
⚠️ 这两项改动尚未在鸿蒙真机上验证，内置浏览器版也未用真实账号登录过

📈 **图表**
✅ 修复打开画图工具栏“图标”的表情面板时报错、面板打不开的问题；表情、贴纸、符号三个标签页现在都能打开并选用
✅ 绘图的设置可以保存为工具默认：设置对话框底部新增“保存为默认”，保存样式、层级（例如斐波那契的各层数值、颜色和显示与否）、参数和可见周期，之后新画的同类绘图都用这份设置；“恢复初始默认”回到内置设置。以前的“设为此工具的默认样式”只保存颜色线型，斐波那契设好的层级在新画时会丢
✅ 十字线竖线不再停在最新一根 K 线上：指针移到 K 线之外的留白时竖线跟随指针，时间轴按周期顺推显示该位置的时间（不跳过休市时段）；图例和指标读数此时显示最近一根 K 线
✅ 自选品种的 K 线在后台预读并缓存：当前周期和收藏周期都读全 2000 根，添加品种后随即开始。打开已缓存的图表直接显示，只补取之后缺少的 K 线，指标不再随着历史一页页加载反复重绘
✅ 打开已缓存的图表时，最新一根 K 线不再先紧挨着旧的末根画出来，等缺少的 K 线补齐后一起显示
✅ 周期支持秒级：周期菜单新增“秒”分组（1、5、10、15、30 秒），自定义周期可以选“秒”作单位，例如 45 秒；秒级图表的时间轴、十字线和图例时间显示到秒
⚠️ 秒级周期在本地模拟和 Tradovate 上可用（Tradovate 用 Demo 账户实测 `@MES` 的 30 秒、5 秒、1 秒：各取到 2,000 根并持续更新）；Rithmic 的秒线请求没有在真实服务器上验证
✅ 图表视图按品种和周期记住：每屏 K 线数、位置和手动拉过的价格轴在切换品种、周期、账户、交易商、手机页面和图表窗口后不再重置，重启后照原样恢复；没看过的品种和周期沿用当前的每屏 K 线数，停在最新 K 线
✅ 在图表空白处点鼠标右键打开菜单：在该价位画水平线，或在该价位挂限价单、突破单。价位在市价下方时给出买入限价和卖出突破，在上方时给出卖出限价和买入突破；数量取下单面板当前的数量，不带止损止盈。默认弹确认框，开启“跳过交易确认”后点击即下单
⚠️ 右键菜单需要鼠标，触屏没有对应入口；菜单下单只经过离线测试，没有在 Tradovate、Rithmic 账户上实际下单

🖥️ **桌面窗口**
✅ 任意面板都能以独立窗口显示：面板栏底部新增“窗口”菜单，图表、行情、下单、交易、订单流可以分别移到独立的系统窗口，关闭窗口即收回主窗口
✅ 移出的面板不占主窗口空间，剩下的面板自动接管；行情、下单、交易图标照常收起和展开独立窗口里的面板
✅ 窗口的位置和大小会保存，重启后照原样打开；“重置布局”把全部面板收回主窗口
✅ 在独立窗口里下单、改单时，确认框和操作提示出现在当前操作的窗口里
✅ 图表可以多开：“窗口”菜单的“新建图表窗口”打开新的图表窗口，每个窗口有自己的品种和周期，最多 8 个。下单面板、行情选中和订单流跟随最后点击的图表；每个图表都能画图、拖订单线、右键下单和按键下单
✅ 同一品种的画线在所有图表间共享，撤销按品种进行，不会撤掉另一个图表后画的线
✅ 图表窗口的品种、周期、位置和大小会保存，重启后照原样打开；所有打开的图表都保持实时更新
⚠️ Rithmic 的多图表同时订阅只经过离线测试；Tradovate 对同时订阅的图表数量有上限，8 个窗口加预读是否会触到上限尚未实测

🛡️ **止损止盈**
✅ 无法配对的止损、止盈不再只能看不能改：关联待确认的单，以及因为配对不完整而锁住仓位保护的止损止盈，可以逐张单独修改。图表上拖动这条线改价格；交易页的“单独改单”（持仓行里是保护单上的铅笔按钮）打开对话框，Tradovate 可同时改数量，Rithmic 只改价格
✅ 只改这一张单，同一仓位的其他单不变；止损价越过当前报价会立即触发、限价越过会立即成交，这两种直接拒绝；数量大于当前净仓时提示全部成交后会反向持仓。沿用交易确认设置
⚠️ 只经过离线测试，没有在 Tradovate、Rithmic 账户上实际改过单；Rithmic 单独改括号子单数量未开放，等待在服务器上核实

⌨️ **键盘下单**
✅ 「设置 → 交易」新增“键盘下单”开关，默认关闭。开启后在 W / S 和 ↑ / ↓ 两组按键里选一组：点一下图表后，按 W（或 ↑）市价买入，按 S（或 ↓）市价卖出，数量取下单面板，不带止损止盈
✅ 沿用交易确认设置：默认按键后弹确认框，Enter 确认、Esc 取消；开启“跳过交易确认”后按键即成交，按住不放只下一单
✅ 图例显示当前按键、数量和是否需要确认；键盘焦点不在图表上时（例如正在输入框里打字）按键不下单，图例提示先点一下图表
⚠️ 只经过离线测试，没有在 Tradovate、Rithmic 账户上用按键实际下单；中文输入法开启时字母键是否生效尚未验证
⚠️ Tradovate 的预读不限速：首次补齐时会超过服务器每小时 180 次图表请求的额度，超出期间打开图表和主力核实的每次请求多等 1～3 秒；手机和桌面各自预读，共用这份额度。Rithmic 的预读只在离线测试中验证过

👤 **账户页**
✅ 手机底部导航的“交易”改为“账户”，放在首位，分总览、交易、分析三页；持仓与订单在“交易”页，点图表下方的持仓栏直接进入
✅ 手机和桌面顶部新增“登录账户”“交易子账户”两个下拉，直接切换交易商和子账户；切换时关闭上一个账户未提交的下单、改单和确认框
✅ 交易分析：按芝加哥、北京时间或 UTC 的平仓自然日统计当前子账户已加载的平仓记录，显示净盈亏、胜率、盈利因子、平均盈亏比、已实现最大回撤、累计或每日盈亏图，以及带周汇总的每日盈亏日历；缺少净盈亏的记录标为“待确认”，不按零计
✅ 桌面端点工具栏的“账户总览”在对话框里打开这三页，工作区和独立窗口保持不动
✅ 登录账户和交易子账户可以起别名：点顶部两个下拉里每行右侧的铅笔输入，留空即恢复原名。别名显示在各处账户名的位置，下拉和总览里原名作为小字保留，实时盈亏通知的标题也用别名；别名只保存在本机，手机和电脑各自设置
✅ 桌面右侧栏去掉了交易子账户面板，行情列表占满侧栏，收起按钮移到行情标题栏右端；之前保存的布局照常恢复
⚠️ 统计只覆盖券商已返回的历史记录，自然日不等于交易所结算日

📱 **手机图表**
✅ 图表支持双指缩放和平移，以两指中心为锚点；按下第二根手指时取消尚未提交的订单线和画线拖动，不会因此改单或下单
✅ 手机图表工具栏常驻显示收藏周期，用 15s、5m、1h、D 这样的短标签，其余周期仍在下拉菜单里；桌面工具栏的收藏周期也改用短标签
✅ 横屏的矮屏幕改用窄侧边导航和更矮的交易栏，给 K 线留出更多高度；旋转屏幕不再重建界面，图表缩放和当前页面保持不变
⚠️ 双指手势只在桌面测试里用模拟触摸验证过，没有在真机上试过

## English

🎉 UniTrading **v1.5.0** is out! It adds the account page with trade analytics, account aliases, several chart windows and panels in windows of their own, second intervals, pinch zoom on phones, orders from the chart's context menu and from the keyboard, and a built-in browser APK for Android.

🙏 **Special thanks**
Thanks to @XAU真爱粉 from our Discord for [PR #2](https://github.com/Mind2Money/UniTrading/pull/2): the account page (overview / trading / analytics), the trade analytics and P&L calendar, pinch zoom, the starred intervals on the phone toolbar and the short landscape layout all come from it.

📖 **How to use the new features**
1. Switching accounts and aliases: the "login" and "trading account" pickers at the top switch directly; the pencil at the end of a row gives it an alias, saving it empty brings the broker's name back, and aliases stay on the device
2. Account page and analytics: on a phone tap "Account", first in the bottom bar; on the desktop click "account overview" in the toolbar. The Analytics tab shows net P&L, win rate, profit factor and maximum drawdown by contract and time zone (Chicago / Beijing / UTC); tap a day in the P&L calendar for its trades, and "trades" lists the month's closed trades
3. Phone charts: pinch to zoom, move two fingers to pan; the toolbar shows the starred intervals, ▾ opens all intervals, and the star in that menu adds or removes one
4. Second intervals: the "seconds" group of the interval menu, or "seconds" as the unit of a custom interval
5. Several charts and panel windows (desktop): the "windows" menu at the bottom of the right-hand panel rail moves a panel into a window of its own, and "new chart window" opens another chart
6. Context-menu and keyboard orders (desktop): right-click empty chart space to draw a horizontal line or place a limit or stop order; turn on "keyboard trading" in Settings → Trading, click the chart, and W / S (or ↑ / ↓) buy and sell at the market
7. Drawing defaults: "save as default" at the bottom of a drawing's settings dialog makes every new drawing of that tool start with them
8. Changing a stop or target on its own: drag the line of a stop or target that cannot be paired, or use the pencil on its protection chip in the trade list
9. Built-in browser APK: on phones whose System WebView cannot sign in to Tradovate, such as HarmonyOS, install the APK whose name ends in `-webview.apk`

📱 **Android packages**
✅ The release page now has a built-in browser APK (file name ending in `-webview.apk`, about 95 MB, arm64 only): the Tradovate login uses GeckoView inside the APK instead of the phone's System WebView, for phones whose System WebView falls short, such as HarmonyOS devices
✅ Both packages share one package name and signature, so either installs over the other and keeps your data; in-app updates stay on the same kind of package
✅ The standard package no longer refuses to log in when the WebView lacks separate profiles; Demo and Live then share the website's login state. When a required capability really is missing, the message names it and the WebView version
⚠️ Neither change has been run on a real HarmonyOS phone yet, and the built-in browser package has not logged in with a real account

📈 **Charts**
✅ Fixed an error that kept the icon picker of the drawing toolbar from opening; its emoji, sticker and symbol tabs now open and can be picked from
✅ Drawing settings can be saved as the tool's default: "save as default" at the bottom of the settings dialog keeps the look, the levels (a Fibonacci's values, colours and which ones show, for example), the parameters and the intervals shown on, and every new drawing of that tool starts with them; "restore built-in defaults" goes back. The old "set as this tool's default style" kept colours and lines only, so a Fibonacci's levels were lost on the next one
✅ The crosshair's vertical line no longer stops at the newest bar: in the empty space beside the bars it follows the pointer, and the time axis shows that position's time, counted on at one interval per bar without skipping closed hours; the legend and indicator readouts then show the nearest bar
✅ Watch-list history is read ahead and cached in the background: the shown interval and the starred intervals each get their full 2,000 bars, starting as soon as a symbol is added. A cached chart opens at once and only fetches the bars since, so indicators no longer redraw as history arrives page by page
✅ A cached chart no longer draws the newest bar right next to its old last bar first; it appears together with the bars in between
✅ Second intervals: the interval menu has a new "seconds" group (1, 5, 10, 15, 30 seconds), and a custom interval can take seconds as its unit, 45 seconds for example; on a second chart the time axis, the crosshair and the legend show times to the second
⚠️ Second intervals work on the local demo and on Tradovate (checked on a Demo account with `@MES` at 30, 5 and 1 seconds: 2,000 bars each, then live updates); the Rithmic request for second bars has not been checked against a real server
✅ The chart remembers its view per symbol and interval: the bars per screen, the position and a price axis zoomed by hand no longer reset when you change symbol, interval, account, broker, phone page or chart window, and come back after a restart; a symbol and interval not seen before keeps the current bars per screen and opens on the newest bar
✅ A right click on empty chart space opens a menu: draw a horizontal line at that price, or place a limit or stop order there. Under the market it offers a buy limit and a sell stop, over it a sell limit and a buy stop; the order takes the order panel's quantity and carries no stop or target. A confirmation appears unless you turned confirmations off
⚠️ The menu needs a mouse and has no touch equivalent; orders from it were only checked in offline tests, never placed on a Tradovate or Rithmic account

🖥️ **Desktop windows**
✅ Any panel can live in a window of its own: the panel rail has a new "windows" menu that moves the chart, market list, order ticket, trade list or order flow into a separate system window; closing the window brings the panel back
✅ A panel that left takes no room in the main window and the others take over its space; the rail's market, order and trade icons still fold and unfold a panel in its own window
✅ Window positions and sizes are saved and restored on the next start; "reset layout" brings every panel back into the main window
✅ When you trade from a separate window, confirmations and notices appear in the window you are working in
✅ Several charts at once: "new chart window" in the windows menu opens another chart window with its own symbol and interval, up to 8. The order panel, the market list's selection and the order flow follow the chart you clicked last; every chart can draw, drag order lines, and place orders from its context menu or the trading keys
✅ A symbol's drawings are shared by every chart that shows it, and undo works per symbol, so it never takes back a line another chart drew since
✅ Chart windows keep their symbol, interval, position and size and open as they were on the next start; every open chart stays live
⚠️ Several live charts at once on Rithmic were only checked in offline tests; Tradovate caps simultaneous chart subscriptions, and whether 8 windows plus the read-ahead reach that cap has not been tried

🛡️ **Stops and targets**
✅ A stop or target that cannot be paired is no longer read-only: an order whose link is unconfirmed, and a stop or target whose incomplete pairing locks the position's protection, can each be changed on its own. Drag its line on the chart to change the price; "change on its own" in the trade list (a pencil on the protection chip in a position row) opens a dialog where Tradovate also takes a new quantity and Rithmic the price only
✅ Only that order changes, nothing else on the position; a stop past the current quote would trigger at once and a limit past it would fill, so both are refused; a quantity above the net position warns that a full fill reverses it. Confirmations follow your setting
⚠️ Checked in offline tests only, never on a Tradovate or Rithmic account; changing the size of a Rithmic bracket leg on its own stays off until it is checked against the server

⌨️ **Keyboard trading**
✅ Settings → Trading has a new "keyboard trading" switch, off by default. Turn it on and pick one pair of keys, W / S or ↑ / ↓: after a click on the chart, W (or ↑) buys at the market and S (or ↓) sells at the market, with the order panel's quantity and no stop or target
✅ It follows the confirmation setting: by default a key opens the confirmation, which Enter confirms and Esc dismisses; with confirmations off the order goes out at once, and a held key sends one order only
✅ The legend shows the keys, the quantity and whether a key still asks; while the keyboard focus is not on the chart, for example while you type in a field, the keys place nothing and the legend says to click the chart first
⚠️ Only checked in offline tests; no order was placed with a key on a Tradovate or Rithmic account. Whether the letter keys work while a Chinese input method is on has not been checked
⚠️ Tradovate read-ahead is not rate-limited: the first fill goes over the server's 180 chart requests per hour, and while it is over, every chart request waits 1–3 seconds more, including opening a chart and leader checks; phone and desktop each read ahead and share that budget. Rithmic read-ahead has only been verified in offline tests

👤 **Account page**
✅ On phones the bottom bar's "Trade" becomes "Account", placed first, with Overview, Trading and Analytics tabs; positions and orders are under Trading, and the position bar under the chart opens it directly
✅ Phones and the desktop toolbar get two pickers at the top, for the login and for the trading child account; switching closes the previous account's unsent order, edits and confirmations
✅ Analytics: the current child's loaded closed trades by calendar day in Chicago, Beijing or UTC time, with net P&L, win rate, profit factor, average win/loss, realized maximum drawdown, a cumulative or daily P&L chart and a daily P&L calendar with weekly totals; a trade without net P&L is marked as pending and not counted as zero
✅ On the desktop, the toolbar's account overview button opens these tabs in a dialog; the workspace and any panel windows stay as they are
✅ Logins and trading accounts can have aliases: tap the pencil at the end of a row in either top picker and type one; an empty alias brings the broker's name back. The alias shows wherever the name did, with the broker's name in small text in the pickers and the overview, and it titles the live P&L notice; aliases stay on the device, so phone and desktop are set separately
✅ The desktop side column no longer has the accounts panel: the market list fills it, and its fold button sits at the right end of its title row; saved layouts open as before
⚠️ The statistics cover only the history the broker returned, and a calendar day is not an exchange settlement day

📱 **Phone charts**
✅ Pinch to zoom and pan the chart around the point between the two fingers; a second finger cancels an order-line or drawing drag that was not committed, so it changes no order
✅ The phone chart toolbar shows the starred intervals inline with short labels such as 15s, 5m, 1h and D, and the other intervals stay in the dropdown; the desktop toolbar's starred intervals use the same short labels
✅ Short landscape screens get a narrow side rail and a lower trade bar, leaving more height for the bars; turning the phone no longer rebuilds the screen, so the chart zoom and the open page stay
⚠️ The pinch gesture was only checked with simulated touches in desktop tests, not on a phone

# v1.4.0

## 简体中文

🎉 UniTrading 更新至 **v1.4.0**！新增 Rithmic 订单流、TradingView 式画图工具、账户回撤显示、macOS 版和应用内更新，界面配色按 Material 3 重做。

📊 **Rithmic 订单流**
✅ 登录 Rithmic 后可从“订单流”打开足迹（Bid × Ask）、逐笔成交量分布（POC / 70% 价值区）、Delta / CVD、可按成交量过滤并暂停显示的逐笔成交，以及只读多档 DOM
✅ 桌面订单流入口移到最右侧图标栏，首次展开占原主图区右半边，可拖动分隔线调宽并保存比例，双击恢复对半；下单、行情和下方交易面板继续显示，手机使用独立分析页
✅ 右侧面板栏改用 Material 3 原生导航栏和药丸形导航项，常显“行情、下单、交易、订单流”文字，扩大点击区域和按钮间距
⚠️ 统计来自本次订阅的最近 20,000 笔真实成交，不含历史回补；重连、换合约或关闭分析后重新打开会重新采集。未知主动方向单独列出，不计入 Delta；DOM 取决于账户 L2 行情权限，尚未核实边界的聚合快照降级为买一卖一

🎨 **配色**
✅ 按 Material 3 的色调体系重做主色：按钮、选中项和强调文字都由同一个主题强调色推导，换强调色时整套颜色一起变化，文字和按钮对比度都达到可读标准
✅ TradingV 主题保留 TradingView 的黑色页面、#2962FF 主按钮和青红 K 线；面板从纯黑改为 #131313，文字提亮，选中行上的红绿价格、工具栏和各类按钮都更容易看清

💻 **macOS 版**
✅ 新增 Apple Silicon 的 macOS 桌面版（macOS 13 及以上），支持 Tradovate 和 Rithmic 登录，授权记录和已保存登录由系统钥匙串保护
⚠️ 尚未在真实 Mac 上实测登录。安装包未经 Apple 公证，解压后先执行 `xattr -cr UniTrading.app` 再打开
⚠️ macOS 登录窗口不能记住密码，每次需要手动输入

📈 **行情**
✅ 编辑自选改为拖动调整顺序，去掉上移、下移箭头：鼠标按住整行，手机按住左侧手柄，拖到列表边缘自动滚动

📈 **图表**
✅ 新增 TradingView 式左侧画图工具栏：趋势线、通道、干草叉、斐波那契、江恩、形态、艾略特波浪、周期、多空仓位、仓位预测、成交量分布图、测量、几何形状、文字注释和图标，共一百多个工具
✅ 磁铁吸附、继续绘图、锁定、隐藏、一键移除、框选放大和收藏工具都可用；绘图按品种保存，切换周期和重启后保留
✅ 选中绘图后可拖动控制点或整体移动，修改颜色、线宽、层级和坐标；支持撤销重做、克隆、复制粘贴和快捷键（Alt+T、Alt+F 等）
⚠️ 绘图只能放在 K 线主窗格；帖子和观点只保存链接与文字；贴纸用表情符号代替；手机上点图表左缘的小按钮展开工具栏
✅ 指标设置同样改为拖动调整顺序：鼠标按住卡片标题，手机按住左侧手柄
✅ 持仓、挂单和下单草稿的线上标签改为 TradingView 式样：方向、盈亏、TP、SL、数量、类型和 ×，标签落在价格线上，价格轴读数用同一颜色；持仓和止损止盈的预计盈亏保留
✅ 按住标签上的 TP、SL 按钮拖到目标价即可添加止盈止损，草稿松手回填表单，持仓和挂单松手后确认
✅ 点 × 可直接在图表上平仓、撤单或撤销止损止盈，“关联待确认”的单也能撤；在线上点鼠标右键打开同样的操作。默认仍弹确认框，开启“跳过交易确认”后点击即执行
✅ 下单数量上限先显示上次的结果，后台向服务器核对，只有服务器返回不同的上限才更新，不再卡在“计算中”，也不再过期后要手动刷新
✅ 修复 Tradovate 数量上限经常算不出来的问题：加载合约资料时查询不再被作废；数量上限未知时手数加减按钮仍可用
✅ 支持鼠标滚轮：在图表上滚动缩放时间，在右侧价格轴上滚动缩放价格，Shift + 滚轮或触控板横向滑动平移
⚠️ Tradovate 和 Rithmic 的已有持仓、挂单仍不能在这里新增或删除止损止盈，线上不显示 TP、SL 按钮，下单草稿不受影响

🛡️ **账户风险**
✅ 新增“可回撤额度”和“危险度”：桌面底部资金栏和手机交易页显示当前账户离爆号线还有多少，危险度是一个完整回撤额度已用掉的比例，50% 起变橙、80% 起变红，TDD 和 EOD 账户用同一尺度
✅ Tradovate 账户按账户模块的爆号线（Drawdown Auto Liq Level）计算，随行情更新
✅ Rithmic 账户优先取券商上报的自动平仓线，随风控推送更新；鼠标移到这两项上可以看到这条线怎么来的，手机上直接写在卡片里
⚠️ 拿不到规则或账户净值时显示“—”，不按 0 计算；这些数字只用于显示，不影响下单
⚠️ Rithmic EOD 账户没有上报爆号线时由程序计算，亏损日之后额度会偏大，请以券商后台或 R | Trader 为准；本版尚未用真实账户核对 UniTrading 显示的数字

📋 **交易列表**
✅ 已识别的止损、止盈单合并到所属持仓下，未成交挂单匹配到的止损、止盈合并到该挂单下，显示价格、数量和预计盈亏并可直接撤销，不再各占一行

🎯 **止损止盈校验**
✅ 下单前按订单方向校验：买入单止损须低于入场价、止盈须高于入场价，卖出单相反；市价单的止损止盈要越过买卖价差，不再放行落在价差内或正好等于成交价的止盈
✅ 修改持仓止损止盈时先校验价格：大于零、符合最小变动单位、在当前可平仓价的正确一侧、止损止盈不颠倒，不合格时直接提示原因，确认按钮不可用，跳过确认时拖线也不会发出
✅ 持仓后只和当前可平仓价比较，与入场价无关，推保本、把止损推过入场价不受影响；每次只校验改动的那条线，价格已贴近止盈时也能移动止损

🖥️ **桌面布局**
✅ 面板改为 TradingView 式排版：图表在左、交易区在图表下方，下单面板和行情面板依次排在右侧，最右侧一列图标
✅ 行情、下单、交易三个面板都能收起和展开，图表自动占用空出的位置，状态本机保存；可以用最右侧图标，也可以用面板自己的收起按钮。“重置布局”恢复全部面板
✅ 下单、账户、行情、交易、订单流面板的标题统一了字号、行高、左边距和按钮样式

🆕 **应用内更新**
✅ 「设置 → 关于与更新」可以检查新版本并一键更新：Windows 自动下载、校验、替换程序并重启；Android 下载校验后打开系统安装界面，第一次需要在系统页面允许本应用安装未知应用
✅ 账户有持仓或挂单、或账户状态无法确认时不能更新；登录状态和设置保存在程序目录之外，更新不受影响
✅ 从源码运行、本地模拟和 macOS 版也能在「关于与更新」里手动检查，发现新版本时打开发布页下载；检查后显示检查时间，并加了更新日志入口
⚠️ 这个版本本身仍要手动下载一次，之后的版本才能在应用内更新

## English

🎉 UniTrading is now **v1.4.0**! It adds Rithmic order flow, TradingView-style drawing tools, account drawdown readouts, a macOS build and in-app updates, and rebuilds the interface colors on Material 3.

📊 **Rithmic order flow**
✅ Added Bid × Ask footprints, traded volume profiles with POC and a 70% value area, Delta / CVD, a filterable tape with display pause, and a read-only multi-level DOM after Rithmic sign-in
✅ Desktop order flow opens from the right icon rail, initially using half of the original chart area. Drag the divider to resize and save the ratio, or double-click to restore equal halves; the order ticket, market sidebar and terminal stay visible, while phones use a dedicated analysis page
✅ The right panel rail now uses the native Material 3 navigation rail with pill indicators and persistent Market, Order, Trades and Order Flow labels, larger click targets and more spacing
⚠️ Statistics cover the most recent 20,000 live trades collected during this subscription, without historical backfill. Reconnecting, changing contracts, or reopening analysis starts a new window. Unknown aggressor volume stays separate from Delta; DOM requires account L2 permissions, and aggregated snapshots with unverified replacement boundaries fall back to top of book

🎨 **Colors**
✅ Rebuilt the main colors on Material 3 tones: buttons, selections and accent text all derive from one theme accent, so changing it recolors the whole set, and text and buttons meet readable contrast
✅ The TradingV theme keeps TradingView's black page, #2962FF main buttons and teal and red candles. Panels move from pure black to #131313, text is brighter, and red and green prices on selected rows, the toolbars and every kind of button are easier to read

💻 **macOS**
✅ New macOS desktop build for Apple Silicon (macOS 13 or later) with Tradovate and Rithmic sign-in; the license record and saved logins are protected by the system keychain
⚠️ Sign-in has not been run on a real Mac yet. The package is not notarized by Apple: after unzipping, run `xattr -cr UniTrading.app` before opening it
⚠️ The macOS login window cannot remember passwords; enter yours each time

📈 **Market watch**
✅ Reorder the watch list by dragging instead of up and down arrows: hold a row with the mouse or its left handle on a phone; the list scrolls when you reach its edge

📈 **Charts**
✅ New TradingView-style drawing toolbar on the left of the chart: trend lines, channels, pitchforks, Fibonacci, Gann, patterns, Elliott waves, cycles, long and short positions, forecasts, volume profiles, measuring, shapes, text notes and icons, over a hundred tools
✅ Magnet, keep drawing, lock, hide, remove all, zoom to a range and favourite tools all work; drawings are saved per symbol and survive interval changes and restarts
✅ Select a drawing to drag its points or move it whole and change colour, width, levels and coordinates; undo, redo, clone, copy, paste and shortcuts such as Alt+T and Alt+F are supported
⚠️ Drawings go on the main price pane only; posts and ideas keep your link and text; stickers are emoji; on phones the toolbar opens from the small tab on the left edge of the chart
✅ Indicator settings reorder the same way: hold a card title with the mouse or its left handle on a phone
✅ Position, order and draft lines now carry TradingView-style tags: side, profit or loss, TP, SL, quantity, type and ×, sitting on the price line with a matching price-axis tag; estimated results for positions, stops and targets are kept
✅ Hold a tag's TP or SL button and drag it to a price to add a target or stop: a draft fills the form on release, a position or order asks for confirmation
✅ Press × to close a position, cancel an order or cancel a stop or target right on the chart, including orders marked as unresolved; right-click a line for the same actions. A confirmation still appears unless you turned confirmations off
✅ The order quantity limit now shows the last known value at once and checks the server in the background, changing only when the server answers differently; no more waiting on "calculating" or refreshing an expired limit
✅ Fixed the Tradovate quantity limit often failing to resolve: loading contract details no longer voids the check, and the quantity buttons work while the limit is unknown
✅ Mouse wheel support: scroll over the chart to zoom time, over the price axis to zoom price; Shift + wheel or a sideways trackpad swipe pans
⚠️ Tradovate and Rithmic positions and orders still cannot add or remove stops and targets here, so their lines show no TP and SL buttons; order drafts are not affected

🛡️ **Account risk**
✅ New drawdown room and danger figures: the desktop status bar and the phone trade page show how far the current account stands above its drawdown line; danger is the share of one full trailing amount used, turning orange at 50% and red at 80%, on one scale for TDD and EOD accounts
✅ Tradovate accounts use the Accounts module's Drawdown Auto Liq Level and follow the market
✅ Rithmic accounts use the auto-liquidation line the broker reports first and follow its risk updates; hover either figure to see how the line comes about, and on phones it is written on the card
⚠️ Without a rule or an account value these show "—", never 0; they are display figures only and do not affect orders
⚠️ When a Rithmic EOD account reports no line the app computes one, and the room reads too large after a losing day, so go by your broker's back office or R | Trader; the figures UniTrading shows have not been checked on a real account yet

📋 **Trade list**
✅ Recognized stop and target orders now sit under their position, and those matched to an unfilled order under that order, with price, quantity and estimated result; each can be cancelled there instead of taking a row of its own

🎯 **Stop and target checks**
✅ Orders are checked against their direction before placement: a buy's stop must be below its entry and its target above it, and the reverse for a sell; market orders must clear the bid/ask spread, so a target inside the spread or exactly at the fill price is refused
✅ Editing a position's stop or target now checks the price first: above zero, on the tick grid, on the right side of the current closing price, and with stop and target not crossed. A failure shows its reason and disables the confirm button, and a chart drop with confirmations off is not sent
✅ After a fill only the current closing price counts, never the entry, so moving a stop to break-even or past it is unaffected; only the line being changed is checked, so a stop can still move when price is right at the target

🖥️ **Desktop layout**
✅ Panels now follow TradingView's arrangement: the chart on the left with the trade list under it, then the order panel, the market panel and a column of icons on the right
✅ The market, order and trade panels can each be folded and reopened, from the icon column or their own button; the chart takes the free space and the state is remembered. Reset layout brings every panel back
✅ The order, account, market, trades and order flow panels now share one title size, row height, left inset and button style

🆕 **In-app updates**
✅ Settings → About & updates checks for a new version and updates in one press: Windows downloads, verifies, replaces the program and restarts; Android downloads, verifies and opens the system installer, and the first time asks you to allow installs from this app in a system screen
✅ Updating is unavailable while an account has open positions or working orders, or while its state cannot be confirmed; logins and settings live outside the program folder and are not affected
✅ Source runs, the local demo and the macOS build can also check by hand under About & updates and open the release page when a newer version exists; a check now shows when it ran, and there is a changelog link
⚠️ This version itself still needs one manual download; later versions can update in the app

# v1.3.1

## 简体中文

🎉 UniTrading 更新至 **v1.3.1**！修复 Lucid 账户连接失败，图表加载历史时不再移动。

🔌 **Tradovate 连接**
✅ 修复 Lucid 账户登录后提示 “Tradovate HTTP 307”、读不到账户的问题：现在按 Tradovate 登录回复指定的服务器连接账户和行情
⚠️ 此修复尚未用真实 Lucid 账户实测；更新后仍提示 307 时，请重新登录一次

📈 **图表**
✅ 加载历史 K 线时图表停在最新时间：Tradovate 首次打开时第一页整页出现，不再从右往左逐批长出来，更早的 K 线在后台并入
✅ 平移或缩放过的图表不再随历史加载一路往回退，始终停在原来的 K 线上

## English

🎉 UniTrading is now **v1.3.1**! It fixes Lucid accounts failing to connect and keeps charts in place while history loads.

🔌 **Tradovate connection**
✅ Fixed Lucid logins stopping at "Tradovate HTTP 307" with no accounts: accounts and market data now connect to the servers Tradovate's login reply names
⚠️ This fix has not been run with a real Lucid account yet; if 307 still appears after updating, sign in again

📈 **Charts**
✅ Charts stay on the latest time while history loads: on Tradovate the first page appears whole instead of growing from right to left, and older bars join in the background
✅ A panned or zoomed chart no longer drifts back as history loads; it stays on the same bars

# v1.3.0

## 简体中文

🎉 UniTrading 更新至 **v1.3.0**！新增 Rithmic 接入，全部界面按 Material 3 重做。

🔌 **Rithmic 接入**
✅ 开启应用内 Rithmic 登录入口（登录页、设置、账户切换、空合约页）。Paper Trading 的登录、账户、行情、图表、下单、改单、撤单和成交配对已实测
✅ 连续合约优先使用账户可交易的交易所，失败时换下一个交易所，错误信息写明交易所；连续图表跟随到期合约的实时逐笔和 K 线
✅ 连续图表改用服务器的主力连续历史，包含换月前的 K 线，不再只显示当前到期合约自身稀疏的早期行情
✅ 登录 Rithmic 后自动加载 MES，直接进入主界面；随后在后台同步账户可交易的产品，添加品种时不用先搜索
✅ 登录时同步按产品的下单上限、手续费和最近 7 天成交，下单预估显示双边手续费
✅ 余额改用服务器的账户余额，当日盈亏和手续费计入余额；净值和浮动盈亏不重复计算
✅ 修复下单后误报“交易结果未知”并暂停交易的问题
✅ 修复持仓和挂单的止损、止盈、入场价无法修改的问题
✅ 历史列表配对入场和止盈、止损、平仓成交，并显示手续费和净盈亏；止损触发时播放止损音效

📈 **图表**
✅ Tradovate 的分钟周期图表向更早翻页，1 小时、4 小时图不再只有约一个月的 K 线；首次打开时 K 线会分批出现
✅ 点击持仓、历史或挂单时，图表保持在连续合约上，不再切到历史更短的到期合约；此前停在到期合约上的图表，启动后自动回到连续合约

🎨 **界面重做（Material 3）**
✅ 全部页面按 Material Design 3 重做：统一配色、字号、圆角和官方图标，新增应用图标与桌面窗口图标
✅ 手机每页只有一条顶栏；横屏和平板改用侧边导航，图表高度增加
✅ 手机和桌面共用一套下单表单；下单与确认按钮随买卖方向变色，确认按钮直接写“买入”“平仓”“撤单”
✅ 订单类型统一为市价、限价、突破；“保护价”改称止损/止盈
✅ 交易页的资金数据全部显示在摘要卡片内，不用再横向滚动
✅ 行情列表表头只显示一次，账户状态改用文字标签
✅ 设置页重新分组，桌面删除重复的“切换账户”弹窗
✅ 修复手机上 Rithmic 登录弹窗看不到 Live 选项的问题，修复持仓编号显示成 `#ition:9` 的问题

⚠️ **注意**
UniTrading 尚未通过 Rithmic 的 conformance 审核，Rithmic 的平仓尚未实测，请先用 Paper Trading 账户确认行为
Tradovate 的真实下单、改价和成交回执尚未联调。Live 模式会把你确认的指令发送到真实账户，请先用 Demo 账户确认行为

⬇️ **安装**
1️⃣ Windows x64：下载 `UniTrading-1.3.0-windows-x64.zip`，解压后运行 `UniTrading\UniTrading.exe`。需要 WebView2 Runtime；安装包没有代码签名，首次运行可能出现 SmartScreen 提示
2️⃣ Android 8.0 及以上：下载 `UniTrading-1.3.0-*.apk` 并安装
3️⃣ Windows 的登录状态和设置保存在 `%LOCALAPPDATA%\UniTrading`，替换程序目录不受影响

## English

🎉 UniTrading is now **v1.3.0**! It adds Rithmic and rebuilds every screen on Material 3.

🔌 **Rithmic**
✅ Enabled the in-app Rithmic login entries (welcome, settings, account switcher, empty-catalog). Paper Trading login, accounts, market data, charts, placing, modifying and cancelling orders and fill pairing are verified
✅ Continuous contracts prefer an exchange the account can trade, fall back to the next one, and name the exchange in errors; continuous charts follow live trades and bars of the dated contract
✅ Continuous charts use the server's front-month history, including bars from before each roll, instead of only the current dated contract and its thin early trading
✅ Rithmic login loads MES automatically and opens on the main screen, then syncs the account's tradable products in the background so the add-symbol list needs no search
✅ Login also syncs per-product order limits, commissions and the last 7 days of fills; order previews show the round-trip commission
✅ The balance now uses the server's account balance, including the day's P&L and fees, and equity and floating P&L count open P&L once
✅ Fixed orders being reported as "result unknown", which paused trading
✅ Fixed stop-loss, take-profit and entry price edits being refused on positions and pending orders
✅ History pairs entries with their take-profit, stop-loss and closing fills, with fees and net P&L; a triggered stop plays the stop-loss sound

📈 **Charts**
✅ Tradovate intraday charts now page further back, so 1-hour and 4-hour charts no longer stop at about a month of bars; on first open the bars arrive in batches
✅ Selecting a position, trade or order keeps the chart on the continuous contract instead of switching to the dated contract and its shorter history; a chart left on a dated contract returns to the continuous contract at startup

🎨 **Material 3 redesign**
✅ Every screen follows Material Design 3: one colour, type and shape system, official icons, plus an app icon and a desktop window icon
✅ Each phone page has a single top bar; landscape phones and tablets use side navigation, which gives the chart more height
✅ Phone and desktop share one order form; the order and confirm buttons take the side's colour, and confirmations name the action: Buy, Close, Cancel
✅ Order types are consistently Market, Limit and Stop, and stop loss / take profit replaces the old protection-price wording
✅ All account figures fit on a summary card on the trade page, with no sideways scrolling
✅ The quote list shows its column captions once, and account states are text labels
✅ Settings are regrouped, and the desktop's duplicate account-switch dialog is gone
✅ Fixed the Live option being unreachable in the Rithmic login dialog on phones, and position ids showing as `#ition:9`

⚠️ **Heads up**
UniTrading has not passed Rithmic's conformance review, and closing a position on Rithmic has not been verified live, so check behaviour on a Paper Trading account first
Real Tradovate order placement, changes and fill receipts have not been verified against a live server. Live mode sends the commands you confirm to a real account, so check behaviour on a Demo account first

⬇️ **Install**
1️⃣ Windows x64: download `UniTrading-1.3.0-windows-x64.zip`, extract it and run `UniTrading\UniTrading.exe`. WebView2 Runtime is required; the package is not code-signed, so SmartScreen may warn on first launch
2️⃣ Android 8.0 or later: download and install `UniTrading-1.3.0-*.apk`
3️⃣ Windows logins and settings live in `%LOCALAPPDATA%\UniTrading`, so replacing the program folder keeps them

# v1.2.0

## 简体中文

🎉 UniTrading 更新至 **v1.2.0**！这是首个带 tag 的发布，包含 1.1.4 之后的全部改动。

🔐 **授权**
✅ 首次启动需要输入授权码，验证通过后本机保持授权

📈 **行情与图表**
✅ 新增 MT5 风格行情列表，可搜索添加连续合约、从列表切换图表，重开时回到上次的图表
✅ 新增连续合约图表，按上一完整交易日成交量确定主力，下单路由到实际到期合约
✅ 支持多指标叠加与副图（MA、EXPMA、BOLL、RSI、MACD、KDJ、ATR），参数和颜色可调
✅ 新增虚线十字线，坐标轴显示所指价格和时间
✅ K 线保存到本地，重启后恢复并自动补齐缺失区间

🧾 **交易**
✅ 可在图表上拖动草稿和挂单的止损止盈，下单面板增加保护单勾选和数量滑块
✅ 新增“跳过交易确认”设置
✅ 历史按服务器配对显示，含费用，可展开查看入场和出场明细；显示券商报告的今日盈亏
✅ 入场、止盈、止损成交时播放音效

📱 **手机与桌面**
✅ 手机改为图表优先布局，下单面板可折叠、可最小化
✅ Android 新增实时盈亏常驻通知，Android 16 起支持 Live Update
✅ 桌面面板可拖动调整大小，设置页重新分组

🛠️ **问题修复**
✅ 修复数量滑块未按账户可用容量计算的问题
✅ 修复连续合约解析不稳定，以及解析期间行情列表没有价格的问题
✅ 指令已受理但结果未确认时，改为按服务器状态对账，不重复提交；设置页新增“同步账户”

🚧 **开发中**
Rithmic 登录尚未完成，本版本隐藏了全部入口

⚠️ **注意**
真实下单、改价和成交回执尚未联调。Live 模式会把你确认的指令发送到真实账户，请先用 Demo 账户确认行为

⬇️ **安装**
1️⃣ Windows x64：下载 `UniTrading-1.2.0-windows-x64.zip`，解压后运行 `UniTrading\UniTrading.exe`。需要 WebView2 Runtime；安装包没有代码签名，首次运行可能出现 SmartScreen 提示
2️⃣ Android 8.0 及以上：下载 `UniTrading-1.2.0-*.apk` 并安装
3️⃣ Windows 的登录状态和设置保存在 `%LOCALAPPDATA%\UniTrading`，替换程序目录不受影响

## English

🎉 UniTrading is now **v1.2.0**! This is the first tagged release and includes everything since 1.1.4.

🔐 **License**
✅ First launch asks for a license key; once verified, the device stays licensed

📈 **Market and charts**
✅ New MT5-style watch list: search and add continuous contracts, switch charts from the list, and reopen the last chart
✅ New continuous contract charts: the leader comes from the last completed trading day's volume, and orders route to the actual expiry
✅ Multiple overlays and panes (MA, EXPMA, BOLL, RSI, MACD, KDJ, ATR) with adjustable parameters and colours
✅ New dashed crosshair with price and time readouts on the axes
✅ Candles are saved locally, restored after a restart, and missing ranges are filled in automatically

🧾 **Trading**
✅ Drag stop loss and take profit of drafts and pending orders on the chart; the order panel gains protection checkboxes and a quantity slider
✅ New "skip trade confirmation" setting
✅ History shows server-paired trades with fees, and each expands to its entry and exit; the broker-reported daily P&L is displayed
✅ Sounds play on entry, take-profit and stop-loss fills

📱 **Phone and desktop**
✅ Phones get a chart-first layout with a collapsible, minimizable order panel
✅ New ongoing live P&L notification on Android, with Live Updates from Android 16
✅ Desktop panels can be resized by dragging, and settings are regrouped

🛠️ **Fixes**
✅ Fixed the quantity slider not following the account's available capacity
✅ Fixed unstable continuous contract resolution and missing watch-list prices while it runs
✅ An accepted command with an unconfirmed result now reconciles against server state without being resubmitted, and settings gain "Sync account"

🚧 **In development**
Rithmic login is not finished, so every entry to it is hidden in this version

⚠️ **Heads up**
Real order placement, changes and fill receipts have not been verified against a live server. Live mode sends the commands you confirm to a real account, so check behaviour on a Demo account first

⬇️ **Install**
1️⃣ Windows x64: download `UniTrading-1.2.0-windows-x64.zip`, extract it and run `UniTrading\UniTrading.exe`. WebView2 Runtime is required; the package is not code-signed, so SmartScreen may warn on first launch
2️⃣ Android 8.0 or later: download and install `UniTrading-1.2.0-*.apk`
3️⃣ Windows logins and settings live in `%LOCALAPPDATA%\UniTrading`, so replacing the program folder keeps them


