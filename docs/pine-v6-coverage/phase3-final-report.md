# Pine v6 Phase 3 总验收

Phase 3A 建立了官方重载、稳定 ID 和证据分层。3B 修复原生 API 与绑定缺口。3C 验证限定符、对象引用、盘中回滚和 Worker 隔离。3D 补齐 TA 数值参考与 MTF、CME 和 Footprint 的本地验证。3E 将 TA 声明级证据并入矩阵，复现并修复回放测试的结算等待，加入 MTF 检查点预算，验证跨品种高周期增量路径，并把节假日规则移入可更新日历。[3A](phase3a-report.md) · [3B](phase3b-report.md) · [3C-Final](phase3c-final-report.md) · [3D](phase3d-report.md) · [3E](phase3e-report.md)

| 验收 | 判定及依赖 |
| --- | --- |
| 本地工程 | Pine 434 项、Python 21 项、回放和切页 226 项通过。两种 Android 调试构建通过。券商模块复跑 210 项通过，保留 Rithmic 首轮 1 项偶发失败。 |
| TradingView 一致性 | 整体验收待真实日志。已有静态 Math 样本和 TA 本地数值证据分别记录。 |
| CME 历史行情 | 已验证范围为现有 IQFeed 股指连续合约存档。正式 RTH 假日、不同年度和实际合约样本待补。 |
| Tradovate、Rithmic 真实会话 | 待具备经授权的只读会话。两家的既有本地重连证据单列。 |
| 性能和长期稳定性 | 20,000 根场景的单次未收线更新 P95 从 50.461 ms 降至 1.384 ms。全历史 P50、长时间订阅回收和实际行情冲击仍待复核。 |
| 平台 | Android 两种调试构建和在 Linux 上的桌面测试可审查。Windows、Android、iOS 真机及 Windows、macOS、iOS 目标 runner 结果需补齐。 |
| 生产发布 | 待平台、数据和长时运行所列的验收条件完成。 |

本地候选具备代码评审条件。生产发布需要真实 TradingView 对照、券商和设备证据，以及 Rithmic 断线边界和长时间资源回收的复验。PR #36 的现有 Draft 状态继续保留。

[可验证范围与已知限制](known-limitations.md) · [后续验收顺序](phase4-backlog.md)
