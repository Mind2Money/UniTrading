# Tradovate 只读历史验证

运行需要在 Windows 已保存的、授权访问对应行情的 Tradovate Demo 会话。在执行环境缺少该会话时，真实 ES1! 左拖与其他品种行情保持 BLOCKED。

从本分支根目录运行以下命令。诊断在独立内存缓存中查询 2026 年 12 月 7 至 10 日，访问 ES1!、NQ1!、GC1!、CL1! 的实际月份原始历史，并比较显式标记的结算价覆盖。请求端禁用订单写入。

```powershell
.\gradlew.bat :composeApp:tradovateReadOnlyLoginProbe -PconfirmTradovateReadOnly=true -PprobeNativeV2HistoryReadOnly=true
```

输出 `NATIVE_V2_HISTORY` 记录品种、数值合约、请求区间、最早最晚柱、原价及复权柱数、缓存柱数、下载柱数、请求次数、时段范围、换月与结算记录数、缺失区间和分页状态。对照真实响应区分连接重试、缺少授权、没有返回相关月份、日历范围、没有已核实结算价和应用上限。原价早于 12 月 8 日的柱、来源和范围须逐项核对。测试输出只保留公开产品标识和结果，不收录账号及凭据。

本轮离线证据使用独立构造的日线和虚拟时钟。结果不能判定 Tradovate 保存了多少过期合约历史。
