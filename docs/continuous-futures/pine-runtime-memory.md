# Pine 运行时和重启恢复

用户配置保存脚本源码、库、输入与图表布局。`PineRuntime`、`PineRealtimeSession` 和 `PineTargetCache` 由每个指标 worker 在内存里创建。Series、可变引用对象、`var`、`varip`、绘图和跨周期 checkpoint 随 worker 生命周期回收。

启动后先读取当前有效合约目录和持久账本。图表由实际月份历史重建，Pine 重新读配置和预热行情，完成一次完整历史执行后进入原有实时增量路径。普通 Tick 使用已收线 checkpoint 加形成柱回滚。重启后 `varip` 从新可用的实际 Tick 开始积累。

打开的图表页保留自己的内存 worker，切换标签或临时隐藏指标仍能延续有效的盘中状态。移除指标、删除图表或修改对应参数会取消拥有旧状态的任务。跨周期缓存保留原有 8 个目标条目和 8 MiB checkpoint 预算。回放拥有单独的图表实例、截止时钟和月份账本视图。

图表在数据换版期间隐藏旧指标输出。Pine 的历史执行、绘图及 `alertcondition` 标志写入本次指标结果。该处理链与 Tradovate 订单网关及账户状态独立。
