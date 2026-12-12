# 外部数据、Demo 与原生桌面

| 项目 | 状态 | 缺失证据 |
| --- | --- | --- |
| Tradovate 真实月份输入 | BLOCKED | 已授权的只读行情会话或核实的月份导出数据。 |
| Tradovate Demo 订单 | BLOCKED | 独立明确授权、可用 Demo 账户及对应实际行情。 |
| 实际换月观察 | BLOCKED | 授权会话下真实新旧月份同步数据和交易日历。 |
| Windows 原生桌面 | BLOCKED | 实际可运行的 Windows 环境。 |
| macOS 原生桌面 | BLOCKED | 实际可运行的 macOS 环境。 |

本轮运行 Linux 和 Mock。只有合成月份合约、用户提供的 TradingView 对照以及本地回放。合成验证分别使用 ES、MES、NQ、MNQ 的月份身份和自带参考价，检查两次累计换月、两个重叠时间戳、早收时段的参考日期、跨夜 ETH 和 OHLCV 归属。真实 ETH/RTH 口径和供应商节日样本仍待验证。其他产品的换月规则需另核实。

## 真实月份数据接入

将真实 Tradovate 数值合约身份和 CME 对应时段表作为输入。下载同一来源的原始月份 OHLCV、重叠范围和两腿参考价。只有可靠证据时才记录市场公布时间。字段见 `VerifyTradovateMonths.java` 和合成 CSV 示例。

```sh
python3 docs/continuous-futures/verification/verify_dated_fixtures.py "$JAVA_HOME/bin/java" desktop-test-classpath.txt /tmp/pr38-synthetic
"$JAVA_HOME/bin/java" -cp "$(cat desktop-test-classpath.txt)" docs/continuous-futures/verification/VerifyTradovateMonths.java /path/to/verified-months ES 60 2026-12-15T00:00:00Z /tmp/pr38-es
```

`VerifyTradovateMonths` 从月合约原价、交易日历和经核实的两腿独立求差，导出原价及 B-ADJ。随后用同品种、同周期、同时间戳的 TradingView 导出逐项比较。记录换月规则、供应商、时间戳、ETH/RTH、收盘与结算、成交量及软件实现的差异。保留已收线标记和原始数据，相关证据不得携带账户信息。

用户的两份 ES1! 60 分钟导出重验得到 3,699 根共同已收线柱、14,796 项 OHLC，在该配对样本中原价与 B-ADJ 双向误差项均为零。EMA(20) 最大绝对误差为 `3.63797880709e-12`。一个未收线时间戳及 812 个只在复权文件中的时间戳单列。此配对验证使用 CSV 已观察到的价差，独立核实 Tradovate 原始月份价格和券商政策的工作仍待执行。

## 原生桌面

在 macOS 使用 `./gradlew`，在 Windows PowerShell 使用 `./gradlew.bat`，按 [性能复现命令](performance-baseline.md#本轮复现命令) 生成测试类路径并运行进程恢复脚本。测试用全新目录及已有原始缓存副本。核对冷启动、原始缓存恢复、迁移、文件锁、连续历史和 Pine 重建、页签切换、应用正常退出后重启。查验交易所时区、跨午夜和提前收盘。网络测试使用有权限的行情连接，记录断线、重连和资源释放。实际订单需要单独 Demo 授权。把原生日志及失败情况附到验收记录。

Windows 上可从 PowerShell 运行同一进程探针。

```powershell
$verify = "docs/continuous-futures/verification"
$cpFile = Join-Path $PWD "desktop-test-classpath.txt"
.\gradlew.bat -I "$verify/desktop-classpath.gradle" "-PhardeningClasspathFile=$cpFile" :composeApp:hardeningDesktopClasspath
python "$verify/verify_process_recovery.py" (Join-Path $Env:JAVA_HOME "bin/java.exe") $cpFile (Join-Path $Env:TEMP "unitrading-pr38-restore")
```
