# UniTrading · Tradovate 请求诊断（第一阶段）

基线为 [PR #49](https://github.com/Mind2Money/UniTrading/pull/49) 的 [c29a4004](https://github.com/ltt202326/UniTrading/commit/c29a400408aaec008d85050dccda1fdf614c4b5d)。仅增加观测。没有增加请求、改变节流、重试、缓存选择、交易校验和订阅决策。无新增运行依赖。

## 结论与证据边界

- 项目 HyperpropConnection 将 TDV 与 Rithmic 并列，消息来自 Tradovate Demo。用户提供的原截图显示 5 分钟图表、数量校验失败提示和 Tradovate HTTP 429。该提示由 TradovateTransport 的通用非成功状态分支生成。它没有接口路径、限额类型或服务端计数。无法由此认定哪一次调用被拒、是否为一分钟限额、是否由 M1 引发。
- ChartRequests 将 M1 编码为 MinuteBar 且 elementSize 为 1。界面的 1m 也用于周期选择。另一个独立概念是按分钟统计 API。参考 [Tradovate API 的 Request Rate Limits And Time Penalty](https://api.tradovate.com/) 和 [官方 FAQ](https://github.com/tradovate/example-api-faq)，服务端可按秒、分钟、小时限制请求，429 表示请求过多。p-time 为秒，p-ticket 只记录存在性。423 单独视为待核对的信号，不能据此断定原因。图表同时打开数量也独立归类。未设定任一服务端限额值或假定 REST、WS 共享配额。
- 本文数字来自源码、模拟测试和用户原截图。没有连接交易账户，没有真实流量样本，也没有证据说明限制已经消除。

## 使用

需要含此次源码改动的构建。默认关闭。使用带控制台的桌面开发运行，在仓库根目录 PowerShell 执行以下命令。启动命令仅作使用说明，本次验证没有运行客户端。

```powershell
$env:UNITRADING_TDV_DIAGNOSTICS = "1"
.\gradlew.bat :composeApp:run
Remove-Item Env:UNITRADING_TDV_DIAGNOSTICS
```

KMP 集成可在连接前打开，使用调试入口调用下列 API。summary 与 recentLimits 是挂起函数，在协程中调用。默认输出到标准输出，Windows 图形启动器可能没有控制台。仅转交这两个方法的返回值或回调收到的字符串，不要转发整个应用日志。回调在统计协程运行，应快速返回，避免同步等待 summary。关闭后不再接收新事件，旧队列会排空。重新开启会重置统计，已存在的订阅不会回溯。

```kotlin
import com.unitrading.tradovate.ApiDiagnostics

ApiDiagnostics.enable { redacted -> println(redacted) }
// 在调试协程中按需读取
val current = ApiDiagnostics.summary()
val lastEight = ApiDiagnostics.recentLimits()
ApiDiagnostics.disable()
```

使用本地模拟传输复现即可。收到触发摘要后先检查 lost 和 truncated。再看 trigger 的 transport、name、source、chart、retry 与 Signal。按相同传输的 share60、sources60、peak1/60 和 retry 查看主要请求。被拒的请求可能只是最后一次调用。对照另一个传输的同时段统计，不把二者相加后和某个固定阈值比较。

## 统计口径

| 字段 | 口径 |
|---|---|
| logical、sent | 依次为最近 1 秒、60 秒、3600 秒，单调毫秒时钟，左开右闭。logical 是 REST 排队前、普通 WS 进入 rawRequest、图表进入 requestMarketChart 的接口调用。部分调用在上游已经取得调度许可。sent 是 REST 队列放行后调用传输或取得 WS 发送锁后调用 send 的次数，含发送抛错。未统计 TCP 包、底层透明重试、握手、心跳、推送、登录网页或其他券商。 |
| intentTotals | 本次开启后的上层入口次数。TRADE_COMMAND 在命令锁内、幂等检查之前。CAPACITY_SEARCH 在容量锁内、校验之前。HISTORY_RANGE、PRELOAD_SERIES、ACCOUNT_REFRESH 分别统计区间加载、预载任务和全账户刷新。分页与多次试算可分别产生多个逻辑请求。 |
| total、logicalTotal、share、share60 | 接口累计发送、累计逻辑请求、在同一传输的累计占比和滚动分钟占比。两个传输各自按最近 60 秒降序。 |
| peak1/60、flight、inFlight | 开启以来单接口滚动 1 秒与 60 秒最大发送数、接口当前和最大在途、进程总在途。WS 收到关联 ACK 结束在途，流订阅另计。 |
| duplicate | 同连接范围内相同接口及相同参数在之前 60 秒已出现的累计发送次数。请求体按键排序，忽略 p-ticket，保留其他参数差异。查询串按原顺序，授权帧不做指纹。仅在内存使用数值指纹，存在碰撞可能。 |
| retry | 原图表重试循环、带票重发、明确的停滞和常规时段恢复、定时重试取消图表及账户列表迁移后的重发。原循环重发不重复计 logical。重新启动的恢复任务有独立 logical。普通重连后的新同步、重新入队和手工刷新不推断为原请求重试。 |
| ok/fail/timeout/cancel | 累计已发送尝试的互斥终态。传输异常、非 2xx、识别出的错误、惩罚、订单拒绝及 dryrun 非 Success 拒绝进入 fail。试算拒绝有时是正常边界探测。超时优先于协程取消。排队中止不会产生发送终态。ACK 成功不保证成交或历史数据完整。 |
| sources60、sourcesTotal | 来源、周期、用途的滚动分钟与累计分布。RETRY 前缀保留原来源。USER 指交易或搜索等入口，自动风控调用同一交易入口也会归入此类。ACCOUNT 为账户和默认元数据路径，RISK 为 refreshDailyPnl，CAPACITY 为数量探测，MATCH 为连续合约匹配，AUTH 为授权。MARKET、HISTORY、GAP、PRELOAD、REPLAY、INDICATOR 分别表示订阅、历史、补缺、预载、回放、指标。由回放缓存统一代理的 Pine 请求计入 REPLAY。 |
| 图表 | 按实际发送的 chartDescription 区分 M1、SECONDS、OTHER_MINUTES、DAILY、RANGE、UNKNOWN。用途为 LIVE、LIVE_HISTORY、HISTORY、GAP、PRELOAD。一次冷启动请求可同时包含历史和实时，按一次计。 |
| active | 按 socket 和订阅键去重的客户端观测值。quote、DOM、user、chart、history 分列。历史与实时同 ID 计一次。历史结束 eoh、退订成功、连接关闭清理。漏 ACK、提前到达的 eoh、断线未确认和中途开启可能导致偏差。 |
| cache | 各类累计命中次数 / 有效查询次数。REPLAY 以启用缓存或使用归档且区间无需任何券商补段为完整命中。部分命中按未完整命中。CHART、DISK、REGULAR、PRELOAD、RANGE 按观测读取点返回非空判定，不代表整个时间区间完整。 |
| limits | 每个接口累计识别的 423、429、票据、等待、验证码要求、simultaneous chart 和常见频控错误文本。仅输出类别和安全字段。非成功 HTTP 最多检查响应前 16 KiB，文本字段限前 512 字符。未匹配的未知格式可能漏报。 |

事件通过 trySend 进入单消费者队列，上限 8192。窗口最多保留 131072 个逻辑或发送起点，订阅集合上限 8192。每次检测限流在后台生成当时的摘要，包含已发送的触发请求，保留最近 8 份。控制台每秒最多输出一次限流摘要。lost 表示队列丢事件，truncated 表示达到窗口或订阅上限，两者非零时计数、占比、在途或活跃状态可能不完整。报告按进程合计，不导出账户、符号、URL 参数、请求体、票据值、原始错误或指纹。

## 请求调用链

REST 公共尾部为 TradovateBroker.rest → TradovateRestQueue.request → PrioritySlots 并发许可和间隔许可 → TradovateWire.dispatchRest → KtorTradovateWire.measuredRequest → client.request → HTTP 状态和 JSON。每个 broker 实例现有 8 个并发许可、相邻启动至少间隔 100 ms，除行情资料以外的 REST 请求之间至少间隔 300 ms。这是客户端代码参数。WS 公共尾部为 TradovateSocket.request / authorize → rawRequest → sendLock → TradovateWireSocket.send → Ktor session.send → reader / decodeFrames → 按 i 配对，推送按 e 分流。以下列出公共尾部之前的项目调用路径。

| 入口与中间调用 | 发送接口 |
|---|---|
| connect → discoverAccounts；迁移或会话到期 → renewSession | REST account/list、auth/renewaccesstoken。auth/me 仅为地址处理预留，当前项目未找到发送点 |
| connect / connectMarket → 两个 socket.authorize；connect / resynchronize → synchronizeAccount | WS authorize、user/syncrequest，REST fillPair/list |
| connect、resynchronize、accountEvent → refreshBalances → refreshBalance；AccountRiskController.configure / monitor → refreshPnl → refreshDailyPnl → refreshBalance | REST cashBalance/getcashbalancesnapshot |
| synchronizeAccount / accountEvent → scheduleHistoryDetails → hydrateTradeEntities → hydrateContracts；成交费用循环 | REST fill/items、order/items、fillFee/deps 或已验证主机的 fillFee/items |
| searchInstruments → hydrateContracts → loadBatch / entity | REST contract/suggest、contractMaturity/items、contract/item、contractMaturity/item、product/item、currency/item |
| refreshContinuous → resolveContinuous / rankContinuous → selectVolumeLeader；listedMonths、resolveDailyFingerprintMatch → readDailyData | REST contractMaturity/deps、contract/ldeps、tradingSession/ldeps，WS md/getChart（日线）、md/cancelChart |
| TradingScreen → AlertController 合并图表与警报 → watchQuotes → syncQuoteSubscriptions；watchOrderFlow → syncDom | WS md/subscribequote、md/unsubscribequote、md/subscribeDOM、md/unsubscribeDOM |
| AlertController → watchAllWithExtendedHistory → startWatch → requestChart；chartEvent → continueChartHistory → requestChart | WS md/getChart，冷启动、实时、补缺、历史分页 |
| TradingScreen → watchRangeCharts / retryRangeChart → reconcileRangeCharts → startRangeStream；olderRange / fillRangeGap → readRangePage | WS md/getChart，Range 首屏、翻页和缺口 |
| TradingScreen → preloadHistory / watchRegularHistory → preloadWorker → preloadSeries → readSeries → preloadPage；fillRegular → readRegularHistory → historyFrom | WS md/getChart，后台、常规时段、秒级或 M1 源 |
| ReplaySetupDialog / TradingScreen / HistoricalReplayDialog → ReplayHistoryCache.loadMinutePage / load → 缺失区间 → observedHistory；DesktopOlderHistory、rememberPineWarmup → observedHistory → historyFrom → loadHistoryRange → preloadPage | WS md/getChart，回放、用户翻页、指标预热 |
| 以上图表路径 → requestMarketChart → HistoryReplayScheduler（需要历史许可时）→ ApiBudget.chartStart → TradovateSocket.rawRequest；切换、完成、退订、清理 → cancelCharts / cancelExtraCharts / retryChartCancellations | WS md/getChart、md/cancelChart |
| QuantityCapacityState.rememberQuantityCapacity → session.orderCapacity → discoverOrderCapacity → accepts → capacityBody | REST order/dryrun |
| 下单、改价改量、撤单、平仓、保护单及风控通过 AccountSession → command → sendWrite，部分保护操作经 addProtection | REST order/placeorder、order/placeoso、order/placeoco、order/modifyorder、order/cancelorder、order/liquidateposition |

## 值得核对的放大路径（源码推算）

1. 数量校验由上下文、持仓、挂单和手工刷新触发。已有 400 ms 合并、容量锁、每次探测间隔与本地小时计数。旧上限合适时两次可确认，否则倍增、二分和边界复核产生多次 dryrun。次数不能由用户点击量推断。
2. position、cashBalance、fill 更新会触发延迟 2 秒的全账户刷新，刷新中版本变化可再跑一轮。风控对有规则且快照过期的账户另有约 20 秒的到期检查。手续费按缺失成交逐个查，明细版本变化可能重复查。
3. 有缓存时实时订阅和缺口补齐可分别发送。多图、常规时段聚合、预载、连续合约日线对比、指标和回放分段会叠加。秒级回放每段最多 6 小时，Tradovate M1 每段最多 15 天，段内仍可翻页。历史调度限制并行，不保证一分钟总量。
4. simultaneous chart 明确拒绝与票据分开处理。前者保留 2 秒和 4 秒两次重试机会。正常历史分页只携带一次有效票据。合约匹配再次收到有效票据时，只有其他图表已成功打开且服务端给出新的正等待时长才继续。票据值可相同，每次需重新等待，单次匹配的每个请求最多带票重试 4 次。单次成功不会解除其他有效等待。历史和实时 ID 不同还可能分别取消，失败的取消存在 3 秒清理任务。
5. 每实例 REST 队列独立，多个登录和网页等外部客户端可能影响用户所见结果。单个进程的统计无法还原券商侧整体配额。

## 本次验证

JDK 21，Kotlin 2.4.20，JVM target 17，JUnit 4.13.2。Gradle Wrapper 9.7.1 在本环境下载失败，改用同版本 Kotlin 编译器直接编译 broker-api 与 tradovate-broker 的 commonMain、桌面实现和 commonTest。桌面 Compose 的 commonMain、jvmAndAndroidMain、desktopMain 使用对应 Compose 插件、已有桌面依赖与生成的 Res 资源访问类，日历按项目脚本从 TSV 生成。最终 broker JAR 与桌面回放测试一起重新运行。没有运行只读账户探针。

| 模拟或单元测试 | 观察结果 |
|---|---|
| broker-api 与 tradovate-broker | 416 项全部通过，包括新增 9 项 ApiDiagnosticsTest 和 1 项 HistoryPreloadTest |
| ReplayHistoryCacheTest | 13 项全部通过，包括新增快速步进用例 |
| 并发 | 16 个并发协程，各自使用 MockTradovateWire，合计 1600 次调用。模拟下单、改单、撤单、余额刷新各 400，固定模拟时间下各占 25%，各 384 次同参数重复。丢失 0，结束在途 0。这是统计层并发验证，不代表真实吞吐。 |
| 图表 | 80 次跨三个模拟品种和四档时间周期切换，外加一次 Range。另有三图同时加载并确认历史结束和断开清理。模拟四笔无应答请求，峰值在途 4，3 次超时、1 次主动取消。发送异常单独记失败。 |
| 限流 | 模拟 429 和 423 连发，保留两次摘要和原始业务异常。1 次 M1 逻辑请求先遇 simultaneous chart，再收到 p-ticket，最终发送 3 次，其中重试 2 次。验证摘要排序、脱敏、队列输出回调异常隔离与最近 8 份限制。 |
| 试算 | 模拟上限 10 张，无旧上限提示，1 次 CAPACITY_SEARCH 调用 10 次 dryrun，未调用真实下单接口。 |
| 回放 | 首次加载 100 个分钟区间，再逐个读取 100 次。模拟 broker 共收到 1 个区间请求，完整命中 100/101。 |
| 边界 | 模拟时钟检查 999、1000、60000、60999、3600000、3660999 毫秒及重复计数过期。9 项诊断测试另重复三轮，均通过，不重复计入 429 项总数。 |

有完整构建环境时可在仓库根目录复测。以下为复测命令，本次没有通过 Gradle 运行。

```powershell
.\gradlew.bat :broker-api:desktopTest :tradovate-broker:desktopTest
.\gradlew.bat :composeApp:desktopTest --tests "*ReplayHistoryCacheTest"
```

尚未验证 Android、iOS、完整 Gradle 构建、真实 HTTP 引擎与券商返回格式、长时间 CPU 和内存开销、实盘或真实模拟账户的请求及额度。合成的 429、423 在传输接口层注入，未走真实 HTTP 服务器。无法把调用量占比直接解释为券商侧配额消耗。

## 修改文件

- `composeApp/src/commonMain/kotlin/com/unitrading/app/ReplayHistoryCache.kt`
- `composeApp/src/commonMain/kotlin/com/unitrading/ui/DesktopOlderHistory.kt`
- `composeApp/src/commonMain/kotlin/com/unitrading/ui/HistoricalReplayDialog.kt`
- `composeApp/src/commonMain/kotlin/com/unitrading/ui/TradingScreen.kt`
- `composeApp/src/commonTest/kotlin/com/unitrading/app/ReplayHistoryCacheTest.kt`
- `composeApp/src/desktopMain/kotlin/com/unitrading/Main.kt`
- `docs/release-notes.md`
- `docs/tradovate-api-diagnostics.md`
- `tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/ApiDiagnostics.kt`
- `tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/ApiObservation.kt`
- `tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/TradovateBroker.kt`
- `tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/TradovateSocket.kt`
- `tradovate-broker/src/commonMain/kotlin/com/unitrading/tradovate/TradovateTransport.kt`
- `tradovate-broker/src/commonTest/kotlin/com/unitrading/tradovate/ApiDiagnosticsTest.kt`
- `tradovate-broker/src/commonTest/kotlin/com/unitrading/tradovate/HistoryPreloadTest.kt`

## 持仓限制和按需数量试算

启用原有诊断开关后，`RISK_CONFIG` 单列三个可选读取路由 `userAccountPositionLimit/deps`、`userAccountPositionLimit/ldeps` 和 `userAccountRiskParameter/deps`。报告不含查询参数。此来源与风控余额检查 `RISK` 分开。

数量统计按最近 60 秒、最近 3600 秒和本次诊断会话累计展示。

- `CONFIG_HIT` 表示需求命中可匹配的父限制，不表示已知可下单数量。`CONFIG_STALE` 记录返回时已有目标版本失效的响应。
- `CONFIG_DENIED` 只计明确且可定位的拒绝。`CONFIG_401`、`CONFIG_403_UNKNOWN` 分别记录认证或访问范围不明和未能确认原因的 403。
- `CONFIG_FALLBACK` 统计开始搜索时已知配置拒绝的原有按需搜索。若拒绝晚于开始时间，不追溯计入，不重启搜索。
- `SINGLE_CHECK` 统计获准进入单笔校验流程的次数，`SINGLE_SHARED` 统计加入相同数量及相同上下文在途校验的次数。单笔校验不进入最大值搜索的每轮发送统计。
- `ENTRY` 是单笔及最大值逻辑入口，`CAPACITY_SHARED` 是加入已有同上下文任务的次数，`SEARCH` 是实际开始的搜索轮数。`RESERVED` 记录本地扣额，`SENT` 记录试算实发。一轮边界确认通常包含两次发送，完整搜索可包含多次。


### 下单面板与实发量

开关 `UNITRADING_TDV_DIAGNOSTICS` 保持默认关闭。对比时分别保存登录、打开面板、连续操作和手动确认后的脱敏汇总。记录账户数量、打开面板数、操作时间范围与操作次数即可，不要附登录材料、账户名称或订单。以 REST 传输和 `SENT` 判断网络请求，勿把 `CONFIG_HIT`、`ENTRY` 或界面上的历史提示计作发送。

配置读取独立于最大值搜索。普通持仓和订单推送只参与本地更新。明确拒绝之后首次使用可有一轮兜底，同一方向不会因拒绝记忆到期或推送而持续重试。最大值仍按上限边界复核，单笔校验只检查用户指定数量。两者共用 400 次滚动小时额度及最小 1000 ms 间隔。额度预留后排队取消可能使 `RESERVED` 大于 `SENT`。

## 本地滚动小时预警

交易界面的 API 数字独立于诊断开关。程序内可读取 `TradovateBroker.apiUsage` 的 `rest`、`ws`、`total`、`pressure` 与 `showNotice`。同一环境、同一用户跨实例共享本地预算。合并 REST 和 WS 仅用于本地预警。诊断报告仍按通道和来源拆分。多个实例合并的诊断、启用时间不同的报告、逻辑请求和排队预留数都可能与此数字不同。

从 3500、4000、4500 次开始依次进入黄色、橙色、红色。预警线单独设为 4000，超过时才提示。GlobalWarningCount 统计实际提醒次数。4500 次以上仍记录实际发送。被本地策略暂停的可选任务不会计作 HTTP 429 或 WS 429。手动校验与自动搜索共用独立的 `order/dryrun` 400 次滚动小时预留上限。排队取消的预留不退还。

每个预算槽只显示匿名序号。GlobalRequests1s、GlobalRequests60s 和 GlobalRequests3600s 是当前窗口。GlobalRestRequests 与 GlobalWsRequests 是一小时实际业务发送。DryrunUsed 是未过期预留。QuotaPersistenceStatus 显示内存、恢复或保存状态。优先级、预警、真实 429、迟到、恢复、阻止和推迟计数为预算实例生命周期累计，重启只恢复保护需要的窗口和等待。

diagnosticTotals 为诊断启用后的累计值。LOGICAL 是 API 意图，RESERVED 是试算预留，SENT 是实际业务发送。SUCCESS、FAILED、TIMEOUT、CANCELLED 描述已发请求。QUEUE_CANCELLED 记录队列取消和资格失效。MERGED 统计数量与余额可识别的合并调用。RETRY 统计有明确重试标记的发送。BLOCKED 记录各槽在发送前被预算门禁拒绝的次数。top10_60 和 top10_3600 按通道及规范化接口排序。未启用诊断或有 lost、truncated 时不能用诊断总量冲抵本地计数。

排查限流时，先核对 HTTP_429 或 WS_429 的原始状态，再看 Global429Count 与 GlobalCooldownRemainingMs。两项全局指标反映客户端按登录执行的保护，含范围无法判定时的保守暂停。接口惩罚仅限制同一登录和路径。消息文字、普通风控拒绝、本地额度和图表同时打开限制不触发用户级冷却。受到券商限制时，请立即在官方平台核对持仓和保护单。
