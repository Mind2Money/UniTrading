# Pine v6 引用、集合及用户类型

- Array、Map、Matrix 校验各自的泛型元素。Map 用基本类型或枚举作键。集合可经由 UDT 字段间接包含集合。函数调用同时校验实际集合类型，方法调用由接收者解析。
- Map 的 `for [key, value] in map` 按插入顺序读取，Matrix 循环每次取得一行数组并重新读取行数。当前 Map 循环入口保存键列表，在循环体内插入或删除键的完整行为仍需对照。
- UDT 字段默认值校验字面量及兼容的内置变量。可在构造器中显式传入集合、其他 UDT 或图形引用。普通字段和 `varip` 字段分别管理盘中提交。
- 对象图回归用两个数组引用同一 Box，再通过 UDT 浅复制、Map 和第二层 UDT 共享子对象。测试依次修改、删除、替换、回滚和收线，通过图形坐标、历史输出和两个独立别名确认身份。
- 枚举和 UDT 的库导出、实例化、方法及集合语义有独立测试。本地复核覆盖合法 `varip` 集合中的坐标对象、字段符合要求的递归 UDT，以及 `footprint` 和 `volume_row` 元素的类型检查和空容器。实际市场数据引用仍需数据源验证。绘图对象及含不合规字段的 UDT 在 `varip` 集合中产生类型诊断。普通集合和独立 `varip` UDT 的类型规则保持各自的兼容范围。
- 首个未收线柱内新建且经引用集合保留的双向循环，使用同一对 UDT 身份恢复。仍需通过 TradingView 实时对照确认首次引用保留前的复杂普通字段编辑、绘图对象存续及独立切片结构编辑。

[TradingView Type System](https://www.tradingview.com/pine-script-docs/language/type-system/) · [Objects](https://www.tradingview.com/pine-script-docs/language/objects/) · [Maps](https://www.tradingview.com/pine-script-docs/language/maps/) · [Matrices](https://www.tradingview.com/pine-script-docs/language/matrices/)
