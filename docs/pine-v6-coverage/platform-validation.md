# Phase 3E 跨平台验证

| 平台或测试 | 当前候选的执行方式 | 验收边界 |
| --- | --- | --- |
| Pine JVM 和 Python 审计 | Linux x86-64、Temurin 21，使用 JUnit 及审计收据。 | [回归结果](phase3e-report.md) |
| 回放、切页、双击手势 | Compose Desktop 在 Xvfb 上运行。包含桌面、平板和 Pine 绘图设置手势路径。 | [本地测试内容](production-validation.md) |
| Android Standard | 构建 `assembleStandardDebug`，检查 APK ZIP、Manifest、classes.dex 和 SHA-256。 | Debug 构建。Android 真机待验证。 |
| Android GeckoView | 构建 `assembleGeckoDebug`，检查 APK ZIP、Manifest、classes.dex 和 SHA-256。 | Debug 构建。Android 真机待验证。 |
| Windows Pine CI、桌面打包及真机 | 当前本地候选无 Windows runner 运行。 | 三项均待验证。 |
| macOS | 本地 Linux 执行器无 macOS 工具链。 | 构建待验证。 |
| iOS Kotlin/Native、真机 | 尝试 `:composeApp:compileKotlinIosArm64`，离线工具链未能解析 Kotlin/Native 发行包。本机也无 Xcode。 | 编译与真机待验证。 |
| iOS Candle Cache Verification | 已有 run 的 job 取消。当前候选未进入 GitHub Actions。 | 等待同一候选 SHA 上的 macOS runner。 |
| Tradovate、Rithmic | 本地重连夹具，检验补柱、缓存和绘图。 | 实际只读会话待验证。 |

远端读取显示 PR #36 仍为开放的 Draft，HEAD 为 `460451b75aaf17253b133db346f8ad6e99b17973`。本次开发使用已校验的本地 3D 完整历史。用户授权范围为本地开发与提交，CI 状态保留原样。旧的 Windows 构建或设备验证收据只对应其原 SHA。[PR #36](https://github.com/Mind2Money/UniTrading/pull/36) · [较早的 iOS run](https://github.com/Mind2Money/UniTrading/actions/runs/48320997611)
