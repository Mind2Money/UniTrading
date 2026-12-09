# TradingView 参数对照脚本

81 个独立 Pine v6 脚本随 Phase 3C-Final 证据包提供，也可从同一兼容性矩阵生成。

```bash
python3 docs/pine-v6-coverage/platform-probes.py docs/pine-v6-coverage build/pine-platform-probes
```

`manifest.json` 将 56 个探针差异连接到独立的待验证脚本，并将 24 条参数绑定差异连接到全参数对照。另有一个显式空周期脚本。每个文件的哈希、原始用例 ID 和证据状态随清单保存。

1. 先将该重载的 `control_script` 单独粘贴到 Pine Editor，保存编译诊断及实际输出。
2. 将 `test_script` 在相同品种、周期和设置下独立运行。保留脚本、时间戳、诊断源码行、截图或日志。
3. Table 比较首个单元格和对照单元格的文字、宽高、颜色、对齐或提示。Fill 比较两个边界之间的颜色、渐变和可见区域。Array 查 Pine Logs 里的原数组、视图与修改后的数值。Timeframe 使用分钟图逐柱对照显式图表周期、60 分钟和空字符串。
4. `array.insert` 的两个纯位置省略用例无法隔离中间索引。两个仅传出两个 plot ID 的渐变用例也无法区分普通填充。它们用于记录原探针限制。判断省略行为时使用能锁定目标形参或重载的命名脚本。
5. 以重载 ID、用例 ID 和脚本哈希录入实测结果。固定参考快照中的参数标志与文档说明不一致时，保留原矩阵差异及平台记录。

均为待运行的平台对照。当前参考证据仍由 `evidence.json` 管理。
