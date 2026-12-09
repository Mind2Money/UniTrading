"""Reproduce the Phase 3C evidence comparison at stable API, declaration and case IDs."""

import argparse
from collections import Counter
from pathlib import Path

from .phase3b import PASS, disposition, indicators, read_audit, tally
from .report import read_csv, write_csv


REMAINING = {"binding_shape_gap", "needs_review", "no_evidence"}
HISTORICAL = {"compiler_defect", "probe_defect"}
MANUAL = "https://www.tradingview.com/pine-script-reference/v6/"
DOCUMENTATION = "https://www.tradingview.com/pine-script-docs/language/script-structure/"


def explanation(before, outcome):
    api = before["api"]
    if api.startswith("@"):
        return ("platform_unobservable", "编辑器提示或发布元数据需要可观察的 TradingView 平台证据。", DOCUMENTATION)
    if api == "once" and outcome in PASS | {"local_full"}:
        return ("language_fixed", "新增官方语法与状态提交。历史计数及未收线回滚各有断言。", MANUAL + "#kw_once")
    if api == "math.random" and outcome in PASS:
        return ("type_fixed", "seed 支持官方 series int。动态种子的 TradingView 序列尚无对照。", MANUAL + "#fun_math.random")
    if api == "indicator" and outcome in PASS:
        return ("probe_fixed", "省略 overlay 或 timeframe 时，构造满足官方参数依赖的调用。", MANUAL + "#fun_indicator")
    if api == "ta.vwap" and outcome == "expected_compile_rejection":
        return ("probe_fixed", "带 stdev_mult 的重载需要 anchor，保留原用例 ID 及有效对照。", MANUAL + "#fun_ta.vwap")
    if api == "table.cell_set_text_size" and outcome in PASS | {"binding_matched"}:
        return ("binding_fixed", "官方说明省略大小时采用 size.normal（14），数值与实时回滚均有断言。", MANUAL + "#fun_table.cell_set_text_size")
    if outcome in {"binding_shape_gap", "needs_review"} and (
            api.startswith("table.cell_set_") or api in {"array.insert", "array.slice", "fill", "timeframe.change"}):
        anchor = "method" if before["kind"] == "method" else "fun"
        return ("default_unconfirmed", "官方参数标记与本地签名存在差异。尚缺明确的省略值和平台行为证据。",
                MANUAL + f"#{anchor}_{api}")
    if outcome == "missing_data":
        return ("external_data", "需要受支持的实际行情、换算数据或市场元数据。", MANUAL)
    if outcome in PASS | {"binding_matched"}:
        return ("confirmed", "对应的最终探针通过，保留原源码与对照哈希。", MANUAL)
    return ("evidence_required", "查阅对应诊断和重载，补充直接行为对照。", MANUAL)


def ledger_row(group, old, category, detail, baseline, final, original=""):
    case_id = old.get("case_id", "")
    previous = baseline["probes"].get(case_id, {})
    current = final["probes"].get(case_id, {})
    classification, reason, source = explanation(old, category)
    return {
        "group": group, **{key: old.get(key, "") for key in ("namespace", "kind", "api", "overload_id", "case_id")},
        "phase3a_classification": original, "phase3b_classification": old["classification"],
        "phase3c_classification": category,
        "phase3b_tested_sha": baseline["receipt"]["identity"]["tested_commit"],
        "phase3c_tested_sha": final["receipt"]["identity"]["tested_commit"],
        "phase3b_case_sha256": previous.get("probe_sha256", ""),
        "phase3c_case_sha256": current.get("probe_sha256", ""),
        "phase3b_source_sha256": previous.get("source_sha256", ""),
        "phase3c_source_sha256": current.get("source_sha256", ""),
        "phase3b_diagnostic": old.get("detail", previous.get("detail", "")),
        "phase3c_diagnostic": detail,
        "disposition": classification, "reason": reason, "official_reference": source,
    }


def compare(baseline, final, history):
    if baseline["overloads"].keys() != final["overloads"].keys() or baseline["matrix"].keys() != final["matrix"].keys():
        raise ValueError("Official inventory changed. Compare audits with the same versioned reference.")
    results = []
    for row in baseline["differences"]:
        if row["scope"] == "indicator" and row["classification"] in REMAINING:
            category, detail = disposition(row, final)
            results.append(ledger_row("phase3b_remaining", row, category, detail, baseline, final))
    for row in indicators(baseline):
        if row["status"] == "unverified":
            current = final["matrix"][row["kind"], row["api"]]
            results.append(ledger_row("phase3b_unverified", {**row, "classification": "unverified"},
                                      current["status"], current["notes"], baseline, final))
    for row in history:
        original = row["phase3a_classification"]
        if original not in HISTORICAL:
            continue
        case_id = row["case_id"]
        previous = baseline["probes"][case_id]
        current = final["probes"].get(case_id)
        status = current["classification"] if current else "unpaired"
        detail = current["detail"] if current else "最终计划中未找到相同用例 ID。"
        results.append(ledger_row("phase3b_fixed_replay", {**row, "classification": previous["classification"]},
                                  status, detail, baseline, final, original))
    previous = {(r["classification"], r["overload_id"], r["case_id"]) for r in baseline["differences"]}
    for row in final["differences"]:
        if row["scope"] != "indicator" or (row["classification"], row["overload_id"], row["case_id"]) in previous:
            continue
        results.append(ledger_row("phase3c_new_difference", {**row, "classification": "", "detail": ""},
                                  row["classification"], row["detail"], baseline, final))
    return results


def summary(baseline, final, ledger):
    before, after = indicators(baseline), indicators(final)
    out = ["| 指标范围 | Phase 3B 基线 | Phase 3C |", "| --- | ---: | ---: |"]
    for label, field, value in [
        ("原生注册", "registered", "yes"), ("编译通过", "compilable", "passed"),
        ("执行通过", "executable", "passed"), ("有行为证据", "behavior_verified", "passed"),
        ("TradingView 对照通过", "tradingview_verified", "passed"),
        *((status, "status", status) for status in ("local_full", "local_smoke", "partial", "unverified", "unsupported")),
    ]:
        out.append(f"| {label} | {tally(before, field, value)} / {len(before)} | {tally(after, field, value)} / {len(after)} |")
    out += ["", "| 审计差异 | Phase 3B 基线 | Phase 3C |", "| --- | ---: | ---: |"]
    for kind in ("binding_shape_gap", "needs_review", "compiler_defect", "probe_defect", "runtime_defect"):
        out.append(f"| {kind} | {tally(baseline['differences'], 'classification', kind)} | "
                   f"{tally(final['differences'], 'classification', kind)} |")
    out += ["", "| 3B 已修复用例 | 总数 | Phase 3C 重跑通过 | 未通过或未配对 |",
            "| --- | ---: | ---: | ---: |"]
    for group in sorted(HISTORICAL):
        rows = [row for row in ledger if row["group"] == "phase3b_fixed_replay" and row["phase3a_classification"] == group]
        passed = sum(row["phase3c_classification"] in PASS for row in rows)
        out.append(f"| {group} | {len(rows)} | {passed} | {len(rows) - passed} |")
    dispositions = Counter(row["disposition"] for row in ledger if row["group"] == "phase3b_remaining")
    out += ["", "3B 剩余声明及探针差异逐项归因 " +
            "、".join(f"`{key}` {value} 条" for key, value in sorted(dispositions.items())) + "。"]
    return "\n".join(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("final", type=Path)
    parser.add_argument("--history", required=True, type=Path)
    parser.add_argument("--ledger", required=True, type=Path)
    args = parser.parse_args()
    baseline, final = read_audit(args.baseline), read_audit(args.final)
    rows = compare(baseline, final, read_csv(args.history))
    write_csv(args.ledger, rows)
    print(summary(baseline, final, rows))


if __name__ == "__main__":
    main()
