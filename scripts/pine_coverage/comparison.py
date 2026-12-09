"""Phase 3A deliverable layered on the reproducible coverage tables."""

from collections import Counter, defaultdict
import json
from pathlib import Path

from .evidence import hash_file, read_junit, write_json
from .report import STATES, read_csv, totals_for


def api_key(row):
    return row["kind"], row["api"]


def historical_class(new, old_key):
    kinds = json.loads(new["probe_classifications"])
    if old_key == ("function", "runtime.error") and kinds.get("expected_runtime_exception"):
        return "预期异常已识别"
    if kinds.get("compiler_defect") or kinds.get("runtime_defect"):
        return "实现差异"
    if kinds.get("missing_data"):
        return "缺少数据"
    if kinds.get("probe_defect") or kinds.get("control_rejected"):
        return "探针问题"
    if new["executable"] in {"passed", "mixed"} or new["status"] == "local_smoke":
        return "已获得有效运行证据"
    if kinds.get("needs_review"):
        return "需最小化复现"
    return "缺乏验证证据"


def tables_for_phase3b(differences):
    grouped = defaultdict(list)
    for row in differences:
        if row["classification"] in {"compiler_defect", "runtime_defect"} and row["scope"] == "indicator":
            grouped[row["namespace"]].append(row)
    priorities = ("table", "array", "matrix", "map", "line", "label", "box", "chart.point", "input", "ta", "math")
    return sorted(grouped.items(), key=lambda item: (priorities.index(item[0]) if item[0] in priorities else len(priorities), item[0]))


def render_comparison(directory, baseline, baseline_junit, baseline_sha, receipt):
    prior = read_csv(baseline / "matrix.csv")
    present = read_csv(directory / "matrix.csv")
    new = {api_key(row): row for row in present}
    if len(new) != len(present) or {api_key(row): row["scope"] for row in prior} != {
            api_key(row): row["scope"] for row in present}:
        raise ValueError("Comparison changed the API universe or indicator/strategy scope.")
    _, base_tests, _ = read_junit(baseline_junit)
    old_stats, new_stats = totals_for(prior, True), totals_for(present, True)
    diffs = read_csv(directory / "differences.csv")
    all_old_unverified = [row for row in prior if row["status"] == "unverified"]
    counts = Counter(historical_class(new[api_key(row)], api_key(row)) for row in all_old_unverified)
    tests = receipt["tests"]
    own = receipt.get("audit_tests", {})
    lines = [
        "# Pine v6 Semantic Conformance Phase 3A", "",
        "## 基线与验证版本", "",
        f"- PR #36 基线 `{baseline_sha}`。以该版本实际重跑 Phase 2 探针与测试生成对照矩阵。",
        f"- Phase 3A 最终被测源码 `{receipt['identity']['tested_commit']}`。本报告由随后提交的生成文件承载。",
        f"- Phase 2 重生成矩阵 SHA-256 `{hash_file(baseline / 'matrix.csv')}`。",
        f"- JVM 基线 {base_tests['passed']} 通过、{base_tests['failed']} 失败、{base_tests['skipped']} 跳过。"
        f"Phase 3A {tests['passed']} 通过、{tests['failed']} 失败、{tests['skipped']} 跳过。",
        f"- Python 审计工具测试 {own.get('passed', 0)} 通过、{own.get('failed', 0)} 失败、{own.get('skipped', 0)} 跳过。",
        f"- JVM 环境 {receipt['environment']['os.name']} {receipt['environment']['os.arch']}，"
        f"Java {receipt['environment']['java.version']}。",
        "",
        "## 审计规则与覆盖率", "",
        "- 保留官方分类和完整分母。重载使用内容标识。方法接收者由实际解析器记录，函数与方法分别比较。",
        "- 逐原生签名记录形参、可省略项、位置、参数名及接收者。探针核对编译器返回的类型和限定符。",
        "- 正向运行、受控拒绝、参数边界与对象状态断言分别记录。正常的预期异常计入通过。",
        "- 注册、编译、执行、行为证据和 TradingView 对照单独报告。只有指定重载完整通过必要检查且有行为断言才计本地完整。",
        "- Math Golden 仅覆盖已有参考样本。TA 在缺少参考输入时显式跳过。可核验的哈希与证据见 [evidence.json](evidence.json)。",
        "",
        "| 指标范围 | Phase 2 重跑 | Phase 3A |",
        "| --- | ---: | ---: |",
    ]
    for name in ("items", "declarations", "registered", *STATES):
        lines.append(f"| {name} | {old_stats[name]} | {new_stats[name]} |")
    lines += ["", "统计变化同时反映探针修复和证据分级。两版完整验证的门槛在上文列出。", ""]
    lines += [
        "## 确认差异与 Phase 3B 待办", "",
        "优先处理有有效正向对照的拒绝错误、遗漏的类型校验和独立断言失败。逐探针包含可回找的声明标识、实测类型和诊断。",
        "", "| 命名空间 | 已确认差异探针数 | 首批可复现接口 |", "| --- | ---: | --- |",
    ]
    for family, rows in tables_for_phase3b(diffs):
        candidates = list(dict.fromkeys(f"`{row['api']}`（{row['kind']}，{row['case_id'].rsplit('/',1)[-1]}）" for row in rows))
        lines.append(f"| {family} | {len(rows)} | {'、'.join(candidates[:5])} |")
    lines += [
        "",
        "实施时可从 [differences.csv](differences.csv) 筛选 `compiler_defect` / `runtime_defect`，"
        "再按 `case_id` 查看 [probe-results.csv](probe-results.csv) 和生成的 `plan.json`。"
        "先修复并通过该重载用例，再重新运行 Pine 回归。",
        "",
        "## 探针缺陷与待复核证据", "",
        "类型不匹配、无效正向对照和无法归因的诊断留在差异清单。以下数量以探针计。",
        "", "| 分类 | 探针数量 |", "| --- | ---: |",
    ]
    classified = Counter(row["classification"] for row in diffs if row["case_id"])
    for category in ("probe_defect", "missing_data", "needs_review"):
        lines.append(f"| {category} | {classified[category]} |")
    lines += [
        "", "## Phase 2 历史未验证条目", "",
        f"实际基线共 {len(all_old_unverified)} 项。"
        + "，".join(f"{key} {value} 项" for key, value in sorted(counts.items())) + "。",
        "",
        "| 分类 | API | Phase 3A 状态 | 实测证据 |", "| --- | --- | --- | --- |",
    ]
    for row in all_old_unverified:
        key = api_key(row)
        updated = new[key]
        outcome = historical_class(updated, key)
        status = updated["status"]
        evidence = f"编译 {updated['compilable']}，执行 {updated['executable']}，{updated['probe_count']} 个探针"
        lines.append(f"| {outcome} | `{row['api'].replace('|', '&#124;')}`（{row['kind']}） | {status} | {evidence} |")
    (directory / "phase3a-report.md").write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    write_json(directory / "phase3a-baseline.json", {
        "revision": baseline_sha, "matrix_sha256": hash_file(baseline / "matrix.csv"), "tests": base_tests,
        "indicator_totals": old_stats, "historical_unverified": [list(api_key(row)) for row in all_old_unverified],
    })
