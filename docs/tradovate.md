# Tradovate 使用与验证

## 接入方式

当前应用 1.6.0 默认不注册本地模拟券商。首次启动点击“登录 Tradovate”；已有连接时从“账户 / 切换账户”选择“连接 Tradovate”，选 Demo 或 Live，再打开官方登录页。完整功能与验证矩阵见[当前状态](current-status.md)。

- 页面为 `https://trader.tradovate.com/welcome`，由官方网页执行签名与登录，MFA/验证码保持原流程。
- 只读取本应用弹出的登录窗口返回的 `accessToken`、`mdAccessToken` 等会话字段；不扫描 Chrome/Edge 的用户资料，不从密码输入框读取账号密码。
- 认证与续期使用共享 `live.tradovateapi.com`；账户和行情仍连接用户选择的 Demo/Live 环境。认证域名不代表交易环境。
- 部分机构的环境由 Tradovate 迁到了独立主机，登录回复用未公开的 `apiHosts` 字段指明（Tradovate 网页端也按它切换）。例如 Lucid 的 Demo 在 `demo-api.lucid.ninjatrader.com` 和 `md-demo-api.lucid.ninjatrader.com`，默认 Demo 主机对这些用户的请求返回 HTTP 307。登录按回复选择该环境的交易主机（`demo`/`live`：REST 和账户流）和行情主机（`mdDemo`/`mdLive`），缺项或为空时用默认主机，主机随登录加密保存。规则见 [`TradovateHosts.kt`](../tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/TradovateHosts.kt)：只接受 `*.tradovateapi.com` 和 `*.ninjatrader.com` 的小写纯主机名；其他值或另一环境的交易主机会拒绝登录并说明字段名，不回退到默认主机。
- HTTP 跳转一律不跟随，主机不取自跳转目标。旧版本保存的登录没有主机信息，读取账户列表收到跳转时，只采用认证主机续期回复里的 `apiHosts` 并重试一次；回复没有给出主机时提示重新登录。运行中的会话不换主机，续期回复里的不同主机到下次连接才生效。
- 取得有效账户会话后自动返回应用，无须等待额外的 `mdAccessToken` 或点击“完成登录”。行情使用账户访问令牌连接对应 md 网关，是否有权限以服务器响应为准。
- 仅从 Tradovate 默认主机或登录回复指定且通过校验的主机（HTTPS/WSS）读取数据和提交用户确认的命令，不经过压缩包内第三方服务。
- Native API 权限仍由 Tradovate 决定。官方网页登录成功不保证该账户可使用 API、实时行情或某种订单。

## 记住密码和自动填充

### Windows Desktop

使用 WebView2 自有密码管理功能，开启 `IsPasswordAutosaveEnabled` 和 `IsGeneralAutofillEnabled`。是否保存由浏览器提示和用户选择决定；应用不复制密码到自己的数据库。

Windows 登录窗口按环境使用独立的 WebView2 配置目录，分别位于 `%LOCALAPPDATA%/UniTrading/browser/demo` 和 `.../live`。外部 Edge、Chrome 及另一环境保存的密码不会自动带入。下次进入同一环境时，若有多个账号，可点击账号框选择浏览器提供的候选项。是否提供保存和填充由 WebView2 决定。

网页登录成功后，登录窗口显示 5 秒倒计时。若 WebView2 提示保存或更新密码，请在倒计时结束前确认。点击“立即返回”或关闭已登录的窗口可提前返回。登录成功前点击“取消登录”会放弃本次连接。

需要系统 Microsoft Edge WebView2 Runtime 和 Windows .NET Framework 4.x。`:composeApp:run` 会自动构建/准备 native host；无需 .NET SDK。

### macOS

登录窗口是独立的 Swift + WKWebView 程序（`native-auth/TradovateLogin.swift`，Apple Silicon，macOS 13 及以上），与 Windows host 用同一套管道协议。Demo 和 Live 各用一份网站数据（macOS 14 起；13 上两者共用）。WKWebView 没有密码管理器，账号密码每次手动输入或粘贴；收到会话后约 1.5 秒自动返回。

### Android

使用 Android WebView 的独立 Demo/Live profile 与系统 Autofill 框架。标准版与内置浏览器版共用手机和平板登录流程。验证成功后向已启用的系统密码服务提交一次自动填充请求，显示 5 秒倒计时，可点“立即返回”。倒计时结束时若系统弹窗占用焦点，等待焦点恢复，最长从登录成功起计 60 秒。**自动保存/填充依赖用户启用一个系统密码服务**；WebView 不自带独立密码管理器。未启用时登录窗提供设置入口，返回后重新检查服务状态。两个版本只在官方登录页为可明确识别的用户名和密码框补充缺失的自动填充标签，不读取输入内容。

标准版要求 System WebView 支持文档起始脚本和受限 WebMessage。缺少时登录窗写明缺哪一项和 WebView 的包名、版本，不降级成对所有网页暴露 JavaScriptInterface 的方案。多 profile 是可选的：不支持时 Demo 和 Live 共用网站登录状态（与 macOS 13 相同），登录窗会显示说明。

内置浏览器版（文件名以 `-webview.apk` 结尾）用 APK 自带的 GeckoView 代替 System WebView，给系统 WebView 不满足要求的设备使用，例如鸿蒙。只支持 arm64-v8a。Demo 和 Live 由各自的 contextId 隔离。登录脚本与其他平台相同，由内置扩展在页面脚本之前注入，经 `nativeMessagingFromContent` 把消息交回应用，应用再校验来源和主框架。保存和填充密码同样走系统 Autofill。

2026-11-10 在 API 36 x86_64 模拟器上验证：GeckoView 159 打开真实登录页，语言下拉和键盘输入可用；用只在本机打的临时补丁让真实页面收到模拟的登录回复，Demo、Live、Demo 依次交回对应环境的会话。强制关闭多 profile 后标准版能打开登录页并显示说明。未验证：真实账号登录、MFA 和验证码、鸿蒙真机、GeckoView 下系统密码服务的保存和填充。

同日抓包只看连接目标、未解密内容：内置浏览器首次打开登录页时，GeckoView 自身额外连接 Mozilla 的 `firefox.settings.services.mozilla.com`、`firefox-settings-attachments.cdn.mozilla.net`、`content-signature-2.cdn.mozilla.net`（配置下载）和 `location.services.mozilla.com`（按 IP 判断地区）。页面引用的分析脚本（如 LaunchDarkly、Heap）由 Tradovate 的网页决定，使用系统 WebView 时同样会加载。

## 交易能力与限制

- 服务器提供账户、实际到期合约、产品 tickSize/valuePerPoint、Bid/Ask、历史和实时 K 线。
- 当前支持 USD 线性期货，数量为正整数张；均价保留六位十进制，允许均价不在报价 tick 上。
- 授权同步后按账户读取持仓限制，每批最多 50 个。打开下单面板后按实际执行合约声明需求，按匹配的父限制 ID 读取子参数。使用原有账户推送更新单合约方向规则的参考余量。该值按原生合约数量展示，假设同向普通开仓挂单全部成交。时段、组合、归属或成交状态不确定时显示原因。参考余量不用于交易校验。
- 下单面板的账户共享额度只作开仓参考。核对未限定产品的 `Overall`、`fungibleExposedLimit` 及硬限制子参数。限定单一产品家族或无法确认的组合不当成全局额度。普通对称原生规则会标明“假设共享”。没有配置时保留未知，历史空仓试算折算值不确认为账户上限。参见 [NinjaTrader 产品折算设置](https://partner.ninjatrader.com/prop/overview/prop-firm-management/risk-management-setup#product-fungibility)。
- 参考额度与本地试算次数分开。每个账户从已同步的实际月份、净仓、有效委托和成交重新核对占用。反向委托只计超出可减净仓的部分，无法确认关联或成交进度时停止显示数量。未确认或剩余为零均不影响原有减仓和平仓路径。
- 开发者可在账户授权后调用 `broker.configureQuotaReference("100", maximum = 5L, weights = mapOf("SIL" to (1L to 5L)))`。示例账户号仅用于 Mock。正分数表示一张合约占用的基准份额。自定义最大值只用于配置为空或明确拒绝读取的场景。调用 `broker.configureQuotaReference("100")` 清除设置，退出登录也会清除。设置只在内存中生效，不会改写券商配置或交易凭据。
- `QuotaProducts.kt` 按同标的、同报价、同交易所归组，核对 USD 点值和期货类型。合约表依据 CME Group 的 [股指](https://www.cmegroup.com/articles/faqs/micro-e-mini-equity-index-futures-frequently-asked-questions.html)、[金属](https://www.cmegroup.com/markets/metals/metals-product-guide)、[能源](https://www.cmegroup.com/markets/microsuite)、[外汇](https://www.cmegroup.com/markets/fx/fx-product-guide)、[农产品](https://www.cmegroup.com/content/dam/cmegroup/markets/agriculture/files/micro-ag-futures-fact-card.pdf) 和 [加密货币](https://www.cmegroup.com/articles/faqs/frequently-asked-questions-cryptocurrency-futures.html) 规格。品种目录可以扩展。未知代码、计价方向不一致或元数据冲突时不猜测比例。
- 手动数量模式下，“校验当前数量”只对指定入场数量试算一次。“查询最大数量”执行边界搜索，已知上限 N 仍验证 N 和 N+1。只改变持仓、挂单、价格、余额或表单显示不会自动重新搜索。明确拒绝读取配置且符合试算条件时，每次授权会话每个账户最多自动搜索一轮。切换方向、执行合约、窗口或重新同步均不重置该机会。手动校验和查询仍可用。通用 401、403、限流和网络错误不会触发该兜底。
- 按风险自动计算开仓数量时，先在下单面板点击“重新确认可下单数量”。图表单要选对应方向、订单类型和有效入场价。有效期从券商试算回包算起，不满 15 秒且账户和订单条件仍匹配时才可使用。到期后重新点击，确认数量不会直接发送订单。仅减仓和紧急平仓无新增试算要求。
- 本机 `order-capacity-v1` 只提供历史参考和搜索起点。用户发起的最大值查询保留 400 ms 合并。相同的在途单笔校验和在途最大值搜索各自合并，两者共享试算节拍和本地额度。单笔成功不代表已知最大值，任一试算结果都不保证实际成交。
- 底部账户栏在保证金比例右侧显示 API 整数百分比。按最近一小时实际请求数乘 100 再除以 4000，向下取整，允许超过 100%。相同环境、相同 Tradovate 用户在本进程的窗口、图表、子账户和连接实例共享两本计数。Demo 与 Live 分开。切换合约、重新同步、续期和重连不会重置。其他进程、设备、外部网页登录流量不可见，不能推断券商真实余量。
- 本地估算包括 REST、账户和行情 WebSocket 实际交给传输层的请求。授权、订阅、取消订阅、失败及实际重发均计数。被动推送、心跳、缓存命中及排队未发出的请求不计入。正常为 0～3499。3500 起黄色，降低后台查询频率。4000 起橙色，暂停自动最大数量搜索、后台手续费请求和图表预加载。4500 起红色，进一步暂停非必要成交明细补查。必要同步、风险读取、用户操作和取消订阅照常执行原有安全校验。
- 本地预警阈值保留在统计和调度中。计数不封顶，预警不禁用交易。橙色以上回到黄色时，刚解除暂停的可选请求再等 2 秒。后台费用与历史数据可能暂缺，不能按零处理。恢复后按原有授权、版本和队列规则核对，不集中补发试算。
- 同一环境内同一 Tradovate 登录的所有实例和子账户共享 `order/dryrun` 本地额度。滚动 3600 秒内最多预留 400 次，最小探测间隔保持 1000 ms。每次探测在进入 REST 队列前扣减额度，排队取消仍计入已用次数。用满 400 次后，下一次探测会被本地拦截，无法确认新上限。面板保留未能确认数量的结果。此限制仅适用于试算，平仓仍需用户确认和券商回报。
- 试算额度释放后不自动试算，其他子账户可能先使用到期的额度。本地试算限制不为平仓预留券商网络配额。
- 「平仓此子账户」和「平仓全部账户」先列出账户范围，确认后按账户顺序处理。仅 Tradovate 本次确认的平仓和必要撤单在原 REST 队列中优先。已发送请求、账户锁、待确认指令仍可能造成等待。新试算和部分历史查询短暂让行，实时账户推送和行情继续。
- 平仓应以账户持仓和挂单均清零的回报为准。空响应、缺少订单号、收到订单号都不能单独证明已成交。若未确认，部分止损、止盈可能已被撤销，请立即通过券商官方渠道核对持仓、挂单和保护单。程序不会用反向开仓替代平仓。
- [NT Connect 用户级限制](https://partner.ninjatrader.com/connect/overview/core-concepts/rate-limits) 与预警分开处理。默认网关收到 HTTP 或 WS 原始 429 后，从同一环境和登录的最近业务发送起暂停一小时，更长的服务器等待优先。无法关联的迟到帧从收到时起保守计时。冷却期间包括紧急平仓、主动风险查询和重连在内的业务请求均不能发出。心跳与被动推送可继续。请立即通过官方交易平台核对持仓、挂单及保护订单。
- [接口惩罚](https://partner.ninjatrader.com/connect/overview/core-concepts/penalty-tickets) 按同一登录和规范化路径处理，查询参数变化不能绕过等待。按 p-time 等待，缺少有效时长或需要验证码时保守等待至少一小时。组织自定义网关若在 429 中明确返回接口惩罚，按该接口等待和更长的 Retry-After 执行。只有有效 Retry-After 时保守暂停该登录至指定时间。范围和时长均未知时保留一小时安全等待，不能据此认定所有网关执行同一规则。其他客户端和 IP 或子网级限制无法由本地统计推算。
- 交易结果未知、保护缺失及平仓失败仍有独立提示。没有顶部用量栏、接口倒计时或限流弹窗。等待结束不会补发旧交易指令。
- 交易从进入账户队列起记录当前限制状态。若等待期间发生登录或本操作所需接口的处罚，即使已经到期，旧指令也不再发送。请核对最新账户状态后重新操作。行情、手续费和试算接口的单独限制不直接阻断其他交易。
- 已有单边保护时，补齐另一侧会先检查登录、撤单、OCO 三项限制，在撤单即将发出时再次核对。已知限制下不撤旧单。撤单与新 OCO 仍是两次独立请求。若撤单确认后新保护未建立或结果未知，请立即通过券商官方平台核对持仓与保护订单，避免重复下单。
- 运行期间用单调时间。应用按登录摘要键保存本地计数窗口和等待时长，不保存账号、令牌、订单、票据或响应。重启从新版快照扣除已知离线时间，时钟回拨及无时间戳旧快照不扣。真实券商等待不因设备时钟前跳提前解除。正常合并写入间隔为 5 秒，断开及收到限制时额外保存。异常退出、存储失败和设备时间错误可能影响本地估算。未配置存储的独立调用只用内存。
- 诊断事件 `LOCAL_HOURLY_LIMIT` 与服务端 `HTTP_429` 分开统计。例如 `localQuota slot=1 limit=400 used=340 remaining=60 nextReleaseMs=12000` 表示该登录剩余 60 次，最早一笔额度将在 12 秒后释放。
- 真实服务器可能省略成功响应的 `rejectReason`：此时必须存在完整、有效的风险计算结果才接受；空响应、缺字段或显式拒绝不会视为成功。
- 数量预校验使用服务器的风控结果，不依赖本地 Bid/Ask 在 15 秒内更新；休市或行情安静时仍可查询。实际交易预览和交易指令仍要求有效实时报价。
- Windows 可执行 `./gradlew :composeApp:tradovateReadOnlyCapacityProbe -PconfirmTradovateReadOnly=true`，用本机加密保存且当前选中的 Demo 会话验证数量上限和触摸拖动。此诊断只允许读取、行情订阅和 `order/dryrun`，硬性拦截下单、改单、撤单和平仓，比较诊断前后的服务器订单记录；日志仅输出汇总，不输出令牌或账户名称。该任务不会在普通测试中自动运行。
- 净额仓位按账户 + 合约显示，外部增减仓/反向成交以服务器推送更新。
- 原始成交按服务器 fill 显示。无法可靠配对或缺少费用数据时，已实现净盈亏保持未知。
- 远程使用有效的服务端成交配对生成 `ClosedTrade`，没有点击原始成交定位图表的流程；历史图表每品种/周期请求并保留最近 2000 根，未实现更早历史分页。
- 支持 Market / Limit / Stop、撤单、服务器 liquidation、挂单入场价修改。
- 带保护价的新订单使用一个 `order/placeoso` 请求；双保护由服务器关联为 OCO。已有该合约净仓时不叠加新括号单，避免保护数量失配。
- 保护单识别支持原生父子关系、无父订单的 OCO 以及单层 ATM 的 `orderStrategy/orderStrategyLink`。只有同账户、同合约、方向/剩余数量及关联证据一致时才开放保护价修改；不靠价格高低猜测 SL/TP。
- 挂单表与图表区分入场、SL 止损、TP 止盈和关联待确认。保护单不走入场改价路径；不完整、多组或冲突的关联不能按仓位修改保护价。每次只改一条保护价；删除保护是撤销对应挂单，复杂保护结构需在官网处理。
- 入场后添加止损止盈（2026-11-12 起）：没有任何反向单的持仓可以添加保护。止损是普通 Stop 单、止盈是普通 Limit 单，数量等于净仓，`text` 写入 `UT-P-<请求 ID>` 标签。只加一条用 `order/placeorder`；两条同时加用 `order/placeoco`（第一条为止损，`other` 为止盈），回执须带 `orderId` 和 `ocoId`，缺任一项按结果未知处理。已有一条时再加另一条：先 `order/cancelorder` 撤掉已有那条，等账户流显示它已结束（最多 10 秒），确认没有成交、净仓未变、报价有效、价格仍合法后，再用 `placeOCO` 同时下两条；其间约 1–2 秒没有那条保护。Tradovate 没有把已有订单与新订单关联成 OCO 的接口，这是用户在 2026-11-12 选定的做法。分类器把带此标签、没有父子/OCO/策略关联、方向与净仓相反的 Stop/Limit 认作该仓位的 SL/TP（检查订单的所有版本，改价后的新版本不带 `text` 也算）；两张都带标签但没有 OCO 关联时仓位保护只读。此路径只用离线模拟数据验证，没有对真实账户发送过；单独撤销 OCO 的一条时 Tradovate 是否连带撤销另一条未核实。
- 无法配对的退出单可以单独修改（2026-11-10 起）：关联待确认的单，以及因为关联不完整而锁住仓位保护的止损、止盈，只要状态是 Working 且还有未成交数量，就能逐张改价格和数量。图表上拖这条线改价格（数量不变），交易页的“单独改单”或保护单上的铅笔按钮打开对话框，可同时改数量。发送的是对这一张单的 `order/modifyorder`（`orderQty` 为总数量，须大于已成交数量），不影响同一仓位的其他单，也不会因此重新配对。止损价越过 Bid/Ask 会立即触发、限价越过会立即成交，这两种直接拒绝；数量大于当前净仓时提示全部成交后会反向持仓。Suspended 状态的单（等待入场成交的括号或 ATM 腿）不在此列。此路径只用离线模拟数据验证，没有对真实账户发送过。
- 未成交入场单的原生括号（父子 / OCO）在图表上作为该入场单的 SL/TP 线显示，可在成交前拖动改价：确认后对对应括号单发送 `order/modifyorder`，数量取括号单自身数量。入场单非 Working、已有成交、括号与入场数量不一致、同类括号不唯一或属于 ATM（策略按成交价重新定价）时只读。此路径只用离线模拟数据验证，未对真实账户发送过。
- 1.1.2 分类修复仅用隔离副本和合成数据验收（107 项测试通过），没有接触用户账户；详见 [TP/SL 分类修复](tpsl-classification-fix.md)。
- 预估盈亏标为毛盈亏，缺失的手续费和保证金不显示为 0。实时净值若由余额 + 浮盈计算则标记“估算”。
- 报价超过 15 秒不能用于新下单/改保护；撤单不依赖实时行情，服务器 liquidation 不使用本地反向市价单冒充平仓。
- 受理不等于成交；回执后仍以订单/仓位推送为准。网络结果未知时不自动重发，当前会话停止继续写入，须先到官网核对。
- 已受理后缺少实体事件、重连快照对账及仓位删除的等待状态恢复尚不完整，可能持续阻止后续写入；离线复现见[审计 A1](implementation-audit.md)。
- REST 请求有统一最小间隔，不会通过轮换身份/端点规避频率限制；429/授权拒绝如实报告。
- 本地版本号只用于阻止过期的界面编辑提交，未确认 Tradovate 服务端支持客户端 CAS。
- 不包含跨账户复制交易、自动策略、负价格期货、外币换算、第三方 SSO 白名单扩展、iOS 登录组件。

## 行情与交割月份核对

- 普通时间图表保留首屏 256 根和自动加载目标 10,000 根。显示达到目标时，按已显示的最早一根自动补齐周初缺口。之后每次向左翻页处理一个交易周，先读可信连续缓存，有缺口再请求。首次不足目标时，手动翻页先补当前残周。盘中电子盘按芝加哥周日 17:00，常规时段按周一 08:30，日线按 UTC 周一交易日期划分。每个边界分别按当地日期计算。交易周仅用于分段，不证明节假日休市，也不生成虚构 K 线。
- 交易周可能拆成多页，特别是秒线。实际发包数受可用数据、缓存、券商分页和限制影响。未完成的周不能标记完整，失败后可以重新拖动。自动补齐遵守后台预加载限制。磁盘缓存仍按设置保留最近的数据，显式翻页可在当前图表临时显示更多数据。Range 与历史回放仍使用各自的读取机制。

- 历史图表按 `md/getChart` 实际返回的有效票据和 `p-time` 等待，支持小数秒。同一接口多条限制取最晚截止。成功后不另加固定恢复期或固定发送间隔。验证码、无效等待时间和 429 仍由独立保护处理。
- 同一行情连接、品种、周期和起止时间完全相同的历史区间读取可以共享。只有已收盘且单个缓存覆盖区间足够时才直接读取缓存。合约月份核对、实时订阅和区间图走各自的校验流程。切换图表或取消读取不会取消其他窗口仍需要的结果。
- 自选行情对连续品种显示月份核对状态。关盘期间仍使用交易时段数据确认上一完整交易日，比较连续品种和到期合约的收盘价与成交量。缺少完整日线、候选不唯一、没有权限或报价订阅失败各有独立提示。历史价格不充当实时下单报价。
- 首次匹配被接口限制中断后，等待适用的冷却结束，每轮维护最多恢复一个仍在使用且需要匹配的品种，优先当前图表。临时网络失败有一次退避机会。再次失败需要手动更新，权限不足或数据不唯一时不会反复请求。
- 手动选择的有效月份不被后台结果覆盖。若对月份有疑问，先核对券商显示的实际到期合约与行情权限。确认原因已解除后，可用行情面板的更新按钮核对尚未手动绑定的品种。连续点击不会清除冷却，也不会自动发出交易指令。

## 快速交易与后台请求

- 每个 TDV 连接的 8 个 REST 并发位置中，后台任务最多占 6 个。下单、平仓、撤单、改单和保护数量调整沿用账户串行确认与券商限流校验，优先获取下一次可用的发送机会。已发出的读取不会被强行中断。
- 撤销原保护到新 OCO 提交期间，后台手续费、交易统计和试算等待本次指令结束。客户端仍需等待撤单确认，并在提交前核对最新仓位、保护单、报价和接口状态。两次提交之间仍有风险，不能保证无保护间隔为零。
- 当减仓的净持仓比保护单部分成交回报先到时，仅对仍可确认关联的原保护单复核剩余量。若剩余量超过当前持仓，则优先调整止损。不会扩张部分成交的保护单。
- 同一次连接中，下单面板按账户、实际合约、方向、订单类型和有效入场价分别记住最近的试算结果。双屏切换 MNQ、NQ、CL 后回到已试算的合约，只要映射、持仓、委托、资金和风控状态仍匹配且内存记录仍在，就不会因切换而再次试算。每个连接最多保留 128 条记录。
- 有效期从原试算回包开始计算。未满 15 秒且校验仍通过时显示当前上限，到期后仅显示历史参考。切换图表不会延长有效期。按风险计算的开仓单若需要最新上限，请点“重新确认可下单数量”。手动刷新和指定数量校验仍重新核对。重新同步、重连或相关账户条件变化会使原记录失效。
- 秒线实时流仍在更新时，缓存拼接失败可单独重试历史区间，重复触发按 30、60、120、240 秒间隔退避。未接上的历史不能作为已确认缓存。失去实时更新或显式清除缓存时保留原有恢复流程。

## 历史成交手续费

只读取已授权账户、活动成交和活动配对涉及的费用。服务端配对的毛盈亏独立展示，缺少任一侧手续费时，手续费合计和净盈亏均保持未知。费用为零需要有效记录证明。重新同步、重连或无法判断变化范围时，重新确认全部相关费用。一般修正仅使对应成交的旧金额失效。新费用记录如能通过成交、委托和账户三项信息核对归属，可只补查这一笔。字段不完整的推送不能直接用于确认费用。

- 默认使用 [单笔 deps](https://partner.ninjatrader.com/connect/api/rest-api-endpoints/orders/fill-fee-dependents)，由请求里的 masterid 标识成交，适用于手续费记录 ID 独立的环境。
- [批量 items](https://partner.ninjatrader.com/connect/api/rest-api-endpoints/orders/fill-fee-items) 要求 FillFee.id 等于 Fill.id。发布时由开发者在 FillFeeReads.kt 的 `releaseFeeCapabilities` 登记已验证的 `FeeHost(环境, 精确 API 主机)`，可登记多个。须确认该范围所有登录类型的权限和映射。当前登记为空，普通用户无需配置，未核实环境保持单笔。没有自动探测。
- 兼容桌面 `UNITRADING_TDV_FILL_FEE_ITEMS_HOST` 和 `TradingRuntime` 的 `verifiedFillFeeItemsHost`。显式配置仅可匹配本次登录环境的官方默认 API 主机。组织专用主机必须经开发者登记。重定向后按实际主机重新判断，不会以配置指定连接地址。
- 批量模式可复用 [账户同步](https://partner.ninjatrader.com/connect/overview/core-concepts/web-sockets/user-syncrequest) 中完整且唯一的原始手续费。单笔模式先通过 masterid 建立本次会话的唯一映射。实时推送要有七项金额和各自 USD 币种，归属与有效配对可核实，且变化值有可比较的新时间戳。只推送 commission、字段不明或版本不足时，针对相应成交补查。完全相同的有效记录无需再次读取。无法建立映射时会扩大核对范围。删除时撤下旧金额。
- 只合并后台手续费补查，固定窗口 35 ms。没有推送的历史更正无法从另一笔成交的变化中推导，需要重新同步。完整同步会清除旧映射和费用版本，不会清除惩罚等待。
- 批量模式每批最多 50 笔，串行进入现有 REST 队列。缺失的手续费可能尚未入账、无权读取或已归档。返回重复、意外或缺失主键时拒绝整批，暂停该实例的对应接口。没有按顺序猜测、自动改用其他接口或逐笔补发。确认不兼容后，应清除显式配置或由开发者撤销对应登记后重新发布。限流未解除时请勿通过切换模式、重启、重新登录或重连重试。
- 两种手续费模式收到 HTTP 429 都停止剩余请求。默认主机保留原有一小时手续费保护，组织网关返回明确等待时服从对应期限。不切换接口，不自动重试。仅在等待结束后有新同步或相关新事件时重新评估。
- 启用 `UNITRADING_TDV_DIAGNOSTICS=1` 后查看 `fillFee/items` 或 `fillFee/deps`、`TRADE_HISTORY`、`feeIssueTotals` 以及最近限流记录。查看 `feeMode`、`feeBatchSize`、`feeReadState`、当前待查和在途数量。费用计数按最近 60 秒、3600 秒及诊断会话累计排列。诊断不输出请求参数、原始回包或票据。

## 余额快照与账户事件

- 首次登录、手动同步和断线重连会核对全部当前授权且未关闭的账户。普通 position 和 cashBalance 事件使用更新前后的账户归属。fill 通过 orderId 关联订单所属账户，同时检查直接提供的 accountId。转移归属时核对双方。归属不足或冲突时保守核对全部有效账户。
- 受影响账户的旧财务快照立即失效。单个后台任务以固定 2 秒窗口合并待查账户，期间的新事件不会重置窗口。各账户保留独立版本。
- 同步失败时先应用当前连接上已排队的事件，撤下旧财务快照。仍在线时安排一次完整余额核对。成功的余额读取不能代替完整订单或持仓同步。
- 余额接口收到 HTTP 429 时停止剩余读取并使财务快照失效。默认保留该接口一小时保护，组织网关返回明确等待时服从对应期限。接口惩罚按 p-time 等待，时长未知或出现验证码时至少一小时。切换子账户、重连和同步都不能绕过有效限制。请通过官方平台核对风险。
- 桌面启动前设置 `UNITRADING_TDV_DIAGNOSTICS=1` 可查看 `balanceWindows`。三列为最近 60 秒、3,600 秒和诊断会话累计。`balanceSent.ACCOUNT_EVENT` 与 `balanceSent.RISK` 区分事件补查与主动风控查询。`balancePendingAccounts` 和 `balanceInFlight` 是当前数。读取许可、实发、未发和取消分别统计，不能相加当作 HTTP 次数。

### 余额查询重叠

以下为适配器的独立读取和合并能力，供显式调用与测试使用。应用不再从本地盈亏风控调用这一路径。

风控读取只有在本次响应可提交，且包含有效的 totalCashValue、netLiq、initialMargin、totalPnL、realizedPnL、openPnL 和可确认的交易日时，才能覆盖尚未发送的事件读取。缺少字段时保留必要补查。已经发出的请求遵守原有版本和序号检查，余额限流等待仍由该实例全部子账户共享。

诊断中的 `balanceLogicalRequests` 为逻辑需求，`balanceActualSent` 和 `balanceSent` 来自同一计数。不要把两者相加。`balanceCoalescedBeforeSend` 记录加入排队查询的风控调用数，`balanceCoalescedByRisk` 记录已被完整结果覆盖的事件读取数。`balanceSharedInFlight` 是有多个调用者登记过且实际发出的查询次数，后到的风控调用不能加入已经发送的查询。`balanceSeparateRiskReads` 记录因同版本已有在途发送而独立创建的风控请求。`balanceIndependentVersionReads` 记录替换忙碌版本后的首次实际发送。`balanceWaiterCancelled` 和 `balanceSharedRequestFailed` 分别统计等待者取消及共享发送失败。`balanceActiveSharedRequests` 和 `balanceWaitingCallers` 是当前有调用者的风控任务数和调用者总数，包括单人任务。

## 账户风险度

桌面底部资金栏和账户页“总览”的“回撤与风险”卡片显示当前账户的“可回撤额度”和“危险度”，算法与 BatchTradovate 相同。

- **爆号线**是账户模块的 Drawdown Auto Liq Level：`accountRiskStatus.maxNetLiq` − `userAccountAutoLiq.trailingMaxDrawdown`，追到 `trailingMaxDrawdownLimit` 后封顶并显示“已锁定”。两种实体来自 `user/syncrequest` 和之后的推送。缺任一数字时没有爆号线，两项都显示“—”。
- **可回撤额度** = 账户净值 − 爆号线，用资金栏同一个净值：空仓或持仓全部有 15 秒内的报价时是余额加浮动盈亏，否则是券商快照 `netLiq`，都没有时显示“—”。
- **危险度** = 1 − 可回撤额度 ÷ `trailingMaxDrawdown`，限制在 0～100%，TDD 和 EOD 用同一尺度。50% 起橙色，80% 起红色。
- 悬停可看爆号线的来源；手机直接写在卡片里。断线时来源显示“行情中断”或“缓存快照”，不会显示为实时。
- 这些数字只用于显示，不参与下单判断。风险实体的推送只更新这两项，不触发对账或资金快照刷新。

## 子账户和手动交易

[子账户风控](account-risk-lock.md)保留手数、品种限制及订单风控。Tradovate 的本地日盈亏规则不再执行。

- 当日盈亏取自 `cashBalance/getcashbalancesnapshot` 的 `totalPnL`，交易日取自同一账户 USD `cashBalance` 的 `tradeDate`，与[今日盈亏](daily-pnl.md)相同。
- 登录、账户同步和事件资金刷新照常工作。行情跳变、达到旧日盈亏阈值和提交交易不再触发日盈亏核验。
- 交易队列仍限制同一连接最多 8 路 REST 并发。合约、月份、产品、币种及交易日历资料最小启动间隔 100 毫秒，普通交易、余额与手续费等最小间隔 300 毫秒。紧急平仓和必要撤单保持优先，真实券商限制继续生效。
- 应用不在已有净仓上叠加新的括号单（见上文），所以子账户开启金额止损止盈后，不能在已有持仓的合约上加仓。

## 存储与隐私

- 密码由浏览器/系统密码服务保存；Kotlin 和 native host 不读取密码字段。
- 1.1.3 起会话通过重定向进程管道或限定 origin 的 Android WebMessage 交接后，在本机加密保存，不写入 Demo JSON、命令行、日志或剪贴板。
- Windows 使用当前用户 DPAPI，文件位于 `%LOCALAPPDATA%/UniTrading/credentials-v1/tradovate.dpapi`；设置 `UNITRADING_DATA_DIR` 时改为该目录下的 `credentials-v1`。macOS 的文件在 `~/Library/Application Support/UniTrading/credentials-v1`（文件名相同），内容为 AES-256-GCM，随机密钥存在登录钥匙串（按数据目录和文件各一把，不同步到 iCloud），通过系统 `security` 工具读写，避免 ad-hoc 签名的应用每次更新后弹出钥匙串授权。Android 使用 Keystore AES-256-GCM，密文位于应用 `noBackupFilesDir`。
- 重启按用户 ID 和 Demo/Live 环境恢复有效会话，从服务器重新同步账户，恢复上次选择的交易商/账户。运行中续期同步保存；临近过期的会话先续期再读取账户。过期、撤销的登录需要重新认证；网络故障保留凭据并提供重试入口。
- 「设置 → 已保存的登录」（登录页和空合约页也有）提供“清除已保存登录”，确认后删除应用保存的会话（含已记住的 Rithmic 密码）和本机缓存的交易分析平仓记录，并断开连接；Windows 同时清除应用内 Tradovate Demo 和 Live 两个登录窗口保存的账号、密码及网站数据。不会撤单、平仓或删除子账户风控规则。正常退出和设置里的“断开 <登录>”保留会话，重启仍可恢复；断开已保存的登录也保留它在本机缓存的交易分析平仓记录，没有记住密码的 Rithmic 登录断开时删除，见[账户分析](account-analytics.md#本机平仓缓存)。
- 旧版本只保存浏览器资料，升级后须成功登录一次才能建立应用会话存档。iOS 尚无登录组件，也未接入凭据存储。
- 只接受官方主文档和匹配环境的消息；拦截非白名单导航、下载与证书失败，不绕过服务端挑战。
- 只想换账号时，在 Windows 的“连接 Tradovate”中选 Demo 或 Live，点击“清除 Demo 网页登录记录”或“清除 Live 网页登录记录”。此操作会删除该环境下所有账号的网页记录，保留应用加密会话、交易连接和另一环境的记录。若提示失败，请先关闭相应的登录窗口再重试。两种清除方式都不影响外部浏览器或系统密码管理器。

## 构建与测试

```bash
./gradlew :broker-api:desktopTest :demo-broker:desktopTest :tradovate-broker:desktopTest :composeApp:desktopTest :androidApp:assembleDebug :composeApp:stageTradovateLoginHost
```

Native host 的离线策略测试：

```bash
native-auth/build/1.1.1/UniTrading.TradovateLogin.exe --self-test
```

浏览器桥还运行 Node.js 隔离测试，因此全套测试需要 Node.js。测试不访问登录账户或发送真实订单。

### 当前验证边界（1.1.4）

常规 JVM/KMP/Compose 套件 127 项通过，当前主题/导航/图表验收见 [1.1.4 记录](theme-navigation-chart.md)。登录保存与恢复使用合成会话、DPAPI/Keystore 及 Android 进程恢复测试；这些测试未覆盖真实账户的免登录流程。

真实账户读取证据仍来自以下 1.1.1 的 Windows Demo 只读流程。真实下单、改价、成交回执未联调；Android 完整登录到账户/行情链路、iOS、真机和 release 设备运行尚未形成通过记录。本次审计重跑回归并确认了待处理缺口，见[实现核对](implementation-audit.md)。

### 历史验证边界（1.1.1）

该版本结果：**86 项 JVM/KMP/Compose 自动测试通过，0 失败、0 跳过**；Windows native 策略 self-test 另有 **52 项断言通过**。Android debug APK 构建成功（1.1.1 / versionCode 3）。

APK SHA-256：`a11173e4cac3042b7595ee84c8ce6aa7b02d5f3211be8da74cae73785bba750c`。

- 已有本地 Demo 交易/拖动/恢复测试继续运行。
- 新增协议测试覆盖 origin 与环境隔离、JWT 字段提取、帧解析、合约精度、净额状态、原始成交、OSO、改价、保护关系、超时不重发、行情授权缺失、服务器 liquidation。
- UI 测试覆盖空远程目录、Live 明示、整数张数和未知保证金显示。
- Node.js 运行实际登录桥脚本，验证只捕获目标会话、不读取密码/本地存储、不向跨域/子框架开放交接。
- Windows native host 已编译，52 项断言覆盖共享认证域、令牌清理及自动完成状态机；不再强制等待手动 DONE。
- Windows 真实 Demo 只读实测：会话自动交接成功，2 个授权账户、2 个合约、实时报价与 155 根历史 K 线进入插件；订单请求为 0。浏览器记住的账号密码已出现自动填充，诊断仅点击官网 Login，未读取密码字段。
- Android 1.1.1 已构建；此前官方登录页可打开，模拟器未启用密码服务，因此不把 Android 密码自动填充记为实测通过。
- **真实下单、改价和成交回执未联调；未发送真实交易。** 自动测试仍使用合成令牌与模拟协议，真实账户只用于单独、明确禁止订单端点的只读诊断。
- iOS、Android 真机及 Windows 安装包发布未验证。

## 参考来源

- 用户提供扩展的静态分析与来源 hash：[接入计划](tradovate-integration-plan.md)。参考扩展本身未执行或整体复制。
- [Tradovate 官方 API](https://api.tradovate.com/)：OpenAPI 中的 Product/Contract/Position/Order/OSO/liquidation 与行情协议。
- [Tradovate 官方示例](https://github.com/tradovate/example-api-faq)：WebSocket、历史图表与服务器订单策略。
- [WebView2 密码保存](https://learn.microsoft.com/en-us/dotnet/api/microsoft.web.webview2.core.corewebview2settings.ispasswordautosaveenabled)。
- [Android Autofill](https://developer.android.com/identity/autofill/autofill-optimize)。
