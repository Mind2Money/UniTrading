# Tradovate K 线与 Pine 调用链审计

审计基线为 PR #38 的 `f4c21945`，源码树 `7fbde650`。缓存检查使用本地源码和模拟券商，账本文件与历史价格测试使用合成数据。

| 环节 | 基线仓库路径和入口 | 观察结果 |
| --- | --- | --- |
| 历史请求与实时接收 | `TradovateBroker.datedHistoricalRange`、`preloadPage`、`chartEvent`、`ChartLoad` | `md/getChart` 的历史和实时订阅 ID 分开绑定。普通图表支持锚点追补和分页。自建连续合约的历史请求原来使用月份名称，月份缓存已有数值 ID 但键里缺少行情端点和产品、到期身份。 |
| 磁盘 | `CandleCache`、`SnapshotCandleCacheStore`、平台 `SnapshotStore` | 实际使用按键保存的 JSON 快照。桌面端用临时文件替换，移动端使用各自平台实现。普通图表、RTH、Range、Replay 各有命名空间。 |
| 旧数据 | `CrossAccountCandleCacheStore`、`CandleCacheSettings` | 普通同环境图表缓存保留已有共享逻辑。自建连续月份 v1 快照只有环境、月份名、合约 ID、周期和覆盖区间。显式清理要同时更新原始缓存写入会话，避免后台写回。 |
| 日期和复权 | `TradovateNativeHistory`、`FuturesRollLedger`、`NativeFuturesHistory.project` | 账本已经持久化。历史快照保存原价和复权两个内存列表。活跃合约先于图表重建发布，视图以前只验证路由代次。历史价格修订、模式切换和换月依赖需单独追踪。 |
| 切页和多周期 | `TradingScreen.displayedChartHistory`、`ChartPineState`、`ChartLoad` | 图表页持有各自的历史加载器与 Pine worker。同一券商实例按活跃订阅周期共享行情。Pine 的额外请求被加入图表订阅列表。 |
| Pine 状态 | `PineRealtimeSession`、`PineTargetCache`、`PineWorkers`、`PineRuntime` | 运行时、Series、checkpoint 和脚本绘图保存在进程内。已收线状态与形成柱的 `varip` 状态分开。源码、参数和用户设置走应用已有配置存储。 |
| Pine MTF | `PineRuntime`、`PineSecurityContext`、`PineRealtimeSession.securityUpdate` | 支持 `request.security`、`request.security_lower_tf`、嵌套和动态目标。原先整张图表用跨品种版本表参与 worker 键，等待数据时还可能复用旧输入。 |
| Replay | `ReplayHistoryCache.load`、`NativeReplayPlan`、`HistoricalReplayDialog` | 自建序列走真实月份历史并在回放中按时点投影。回放业务记录使用原有存储，实时和 Replay 的 Pine worker 分离。 |

本轮沿用 Tradovate 文档支持的数值合约 ID 建立月份历史订阅。文档和代码审计未对真实 Demo 行情可用性作验收。[Tradovate Market Data API](https://api.tradovate.com/)
