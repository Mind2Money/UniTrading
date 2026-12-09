# Pine v6 引用、集合及用户类型

- Array、Map、Matrix 校验各自的泛型元素。Map 用基本类型或枚举作键。集合可经由 UDT 字段间接包含集合。函数调用同时校验实际集合类型，方法调用由接收者解析。
- Map 的 `for [key, value] in map` 按插入顺序读取，Matrix 循环每次取得一行数组并重新读取行数。当前 Map 循环入口保存键列表，在循环体内插入或删除键的完整行为仍需对照。
- UDT 字段默认值校验字面量及兼容的内置变量。可在构造器中显式传入集合、其他 UDT 或图形引用。普通字段和 `varip` 字段分别管理盘中提交。
- 对象图回归用两个数组引用同一 Box，再通过 UDT 浅复制、Map 和第二层 UDT 共享子对象。测试依次修改、删除、替换、回滚和收线，通过图形坐标、历史输出和两个独立别名确认身份。
- 枚举和 UDT 的库导出、实例化、方法及集合语义有独立测试。复杂泛型、盘中新分配的多层引用图和历史对象字段的特定限定符组合仍有待办。

[TradingView Type System](https://www.tradingview.com/pine-script-docs/language/type-system/) · [Objects](https://www.tradingview.com/pine-script-docs/language/objects/) · [Maps](https://www.tradingview.com/pine-script-docs/language/maps/) · [Matrices](https://www.tradingview.com/pine-script-docs/language/matrices/)
