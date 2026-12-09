"""Trace every baseline discrepancy through version-bound Phase 3B audit receipts."""

from collections import Counter
from pathlib import Path
import argparse

from .evidence import hash_file, read_json, write_json
from .report import read_csv, write_csv


PASS = {"smoke", "behavior", "expected_compile_rejection", "expected_runtime_exception"}
MANUAL = "https://www.tradingview.com/pine-script-reference/v6/"
SCOPE = {"compiler_defect", "binding_shape_gap", "probe_defect", "needs_review", "missing_data", "no_evidence"}


def read_audit(directory, plan_path=None):
    def index(file, key):
        rows = read_csv(directory / file)
        keyed = {key(row): row for row in rows}
        if len(keyed) != len(rows):
            raise ValueError(f"{directory / file} contains duplicate identities")
        return keyed

    plan = read_json(plan_path or directory / "plan.json")
    receipt = read_json(directory / "evidence.json")
    if receipt["identity"] != plan["identity"]:
        raise ValueError(f"{directory} report and test plan refer to different inputs")
    return {
        "matrix": index("matrix.csv", lambda row: (row["kind"], row["api"])),
        "overloads": index("overloads.csv", lambda row: row["overload_id"]),
        "probes": index("probe-results.csv", lambda row: row["case_id"]),
        "plan": {row["id"]: row for row in plan["probes"]},
        "differences": read_csv(directory / "differences.csv"),
        "receipt": receipt,
        "plan_sha256": hash_file(plan_path or directory / "plan.json"),
    }


def disposition(before, audit):
    overload = audit["overloads"].get(before["overload_id"], {})
    case = audit["probes"].get(before["case_id"])
    if before["case_id"]:
        if case is None:
            return "unpaired", "No final case with the same ID. Check the final plan and other modes on this overload."
        category = case["classification"]
        return category, case["detail"]
    if before["classification"] == "binding_shape_gap":
        if overload["shape_gap"] == "False" and overload["compilable"] in {"passed", "mixed"}:
            return "binding_matched", "The native candidate matches this shape and a positive form compiled."
        if overload["shape_gap"] == "False":
            return "no_evidence", "A candidate shape matches. No accepted positive call was observed."
    row = next((item for item in audit["differences"]
                if item["classification"] == before["classification"] and item["overload_id"] == before["overload_id"]
                and item["kind"] == before["kind"] and item["api"] == before["api"] and not item["case_id"]), None)
    if row:
        return row["classification"], row["detail"]
    observed = {row["classification"] for row in audit["probes"].values() if row["overload_id"] == before["overload_id"]}
    return "no_evidence", "Overload evidence: " + ", ".join(sorted(observed)) if observed else "No matching probe outcome"


def root_cause(before, category, changed_probe):
    original = before["classification"]
    if original == "binding_shape_gap":
        return "The official and native candidates differ in argument name, position, arity, or optionality."
    if original == "missing_data" or category == "missing_data":
        return "Execution requires data that the audit fixture or current broker interface cannot supply."
    if original == "compiler_defect" and category == "expected_compile_rejection":
        return ("The original negative control admitted an invalid call. The revised fixture now demonstrates a rejection."
                if changed_probe else "The same negative call is now rejected after its positive control compiles.")
    if original == "compiler_defect" and category in PASS:
        return "The baseline rejected a documented positive form. The current positive form compiles."
    if original == "compiler_defect":
        return "A controlled baseline mismatch remains unresolved. Inspect the original call intent and final evidence."
    if original == "probe_defect":
        return ("The baseline probe had an invalid or mismatched fixture or diagnostic. Source or control changed."
                if changed_probe else "The baseline fixture or diagnostic was mismatched. Compare the two observed results.")
    if original == "no_evidence":
        return "The baseline did not contain an observable outcome for this declaration."
    return "The preliminary audit could not attribute this outcome. See the exact diagnostic and call trace."


def unresolved_reason(before, after, final):
    if after in PASS or after == "binding_matched":
        return ""
    name = before["api"]
    if after == "binding_shape_gap" and name in {"array.insert", "array.slice", "fill", "timeframe.change"}:
        return "The bundle marks slot optionality differently from the local signature. No verified omitted-value behavior."
    if after == "binding_shape_gap" and name.startswith("table.cell_set_"):
        return "The bundle omits a required marker, and the public setter entry does not give a verified omitted-value default."
    if name.startswith("@") and after == "no_evidence":
        return "Comment placement can compile. Pine Editor tooltips and publishing metadata are unavailable."
    if after == "missing_data":
        key = before["kind"], name
        return final["matrix"][key].get("notes") or "Provision the missing real feed and rerun the corresponding case."
    if after == "unpaired":
        return "The current plan has no same-ID case. No resolution inferred from case removal or deduplication."
    return "Retain for review until the positive and negative controls or an independent behavioral trace establish the outcome."


def trace_differences(baseline, final, stages=()):
    if baseline["overloads"].keys() != final["overloads"].keys() or baseline["matrix"].keys() != final["matrix"].keys():
        raise ValueError("The official API or overload identities changed between the two audits")
    rows = []
    for before in baseline["differences"]:
        case_id = before["case_id"]
        original = baseline["probes"].get(case_id, {})
        probe = final["probes"].get(case_id, {})
        original_plan = baseline["plan"].get(case_id, {})
        final_plan = final["plan"].get(case_id, {})
        category, detail = disposition(before, final)
        evidence = final["overloads"].get(before["overload_id"]) or final["matrix"][(before["kind"], before["api"])]
        case_changed = (bool(original and probe) and
                        (original["source_sha256"] != probe["source_sha256"] or
                         original_plan.get("control") != final_plan.get("control")))
        proved = ""
        if category in PASS or category == "binding_matched":
            for label, stage in (*stages, ("final", final)):
                observed, _ = disposition(before, stage)
                if observed in PASS or observed == "binding_matched":
                    proved = f"{label} {stage['receipt']['identity']['tested_commit']}"
                    break
        rows.append({
            **{key: before[key] for key in ("namespace", "kind", "api", "scope", "overload_id", "case_id")},
            "phase3a_classification": before["classification"], "phase3b_classification": category,
            "phase3a_diagnostic": before["detail"], "phase3b_diagnostic": detail,
            "phase3a_source_sha256": original.get("source_sha256", ""),
            "phase3b_source_sha256": probe.get("source_sha256", ""),
            "phase3a_case_sha256": original.get("probe_sha256", ""),
            "phase3b_case_sha256": probe.get("probe_sha256", ""),
            "phase3a_mode": original.get("mode", ""),
            "phase3b_mode": probe.get("mode", ""),
            "phase3a_intent": original.get("intent", ""),
            "phase3b_intent": probe.get("intent", ""),
            "phase3a_compile": original.get("compile", ""),
            "phase3b_compile": probe.get("compile", evidence["compilable"]),
            "phase3b_execute": probe.get("execute", evidence["executable"]),
            "phase3b_behavior": probe.get("behavior", evidence["behavior_verified"]),
            "phase3b_default_checks": evidence.get("observed_defaults", ""),
            "phase3b_negative_checks": evidence.get("negative_passed", ""),
            "official_reference": MANUAL,
            "changed_source_or_control": case_changed,
            "phase3b_first_reproduced_commit": proved,
            "test": case_id or evidence.get("behavior_evidence", "") or before["overload_id"],
            "root_cause": root_cause(before, category, case_changed),
            "remaining": unresolved_reason(before, category, final),
        })
    return rows


def indicators(audit):
    return [row for row in audit["matrix"].values() if row["scope"] == "indicator"]


def tally(rows, field, value):
    return sum(row[field] == value for row in rows)


def render_transition(base, final, stage_receipts, base_sha, directory):
    trace = trace_differences(base, final, tuple(stage_receipts))
    write_csv(directory / "phase3b-difference-ledger.csv", trace)
    write_json(directory / "phase3b-baseline.json", {
        "pr36_head": base_sha,
        "fresh_baseline": base["receipt"],
        "plan_sha256": base["plan_sha256"],
        "historical_difference_counts": Counter(row["classification"] for row in base["differences"]),
    })
    before, after = indicators(base), indicators(final)
    format_coverage = lambda value, count: f"{value} / {count} ({value / count:.1%})"
    out = [
        "## 可复现的审计差分", "",
        f"PR #36 基线为 `{base_sha}`。复跑基线所用源码树的提交为 `{base['receipt']['identity']['tested_commit']}`。",
        f"最终被测源码为 `{final['receipt']['identity']['tested_commit']}`。生成报告的提交以此提交为直接父提交。",
        f"官方清单共有 {len(final['matrix'])} 个条目及 {len(final['overloads'])} 条声明。",
        f"指标范围包含 {len(after)} 个条目及 {sum(row['scope'] == 'indicator' for row in final['overloads'].values())} 条声明。",
        "", "| 指标范围 | Phase 3A | Phase 3B |", "| --- | ---: | ---: |",
    ]
    for label, field, value in [
        ("原生注册", "registered", "yes"),
        ("编译通过", "compilable", "passed"),
        ("编译结果混合", "compilable", "mixed"),
        ("执行通过", "executable", "passed"),
        ("执行结果混合", "executable", "mixed"),
        ("有行为断言通过", "behavior_verified", "passed"),
        ("TradingView 对照通过", "tradingview_verified", "passed"),
        *((classification, "status", classification) for classification in (
            "local_full", "local_smoke", "partial", "unverified", "unsupported")),
    ]:
        out.append(f"| {label} | {format_coverage(tally(before, field, value), len(before))} | "
                   f"{format_coverage(tally(after, field, value), len(after))} |")
    out += ["", "| JVM 审计批次 | 被测提交 | 通过 | 失败 | 跳过 | 探针通过 | 探针失败 | 探针跳过 |",
            "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for label, audit in (("基线", base), *stage_receipts, ("最终", final)):
        receipt = audit["receipt"]
        tests, probes = receipt["tests"], receipt["probes"]
        out.append(f"| {label} | `{receipt['identity']['tested_commit'][:12]}` | {tests['passed']} | {tests['failed']} | "
                   f"{tests['skipped']} | {probes.get('passed', 0)} | {probes.get('failed', 0)} | {probes.get('skipped', 0)} |")
    out += ["", "| 原差异 | 原数量 | 最终各分类及数量 |", "| --- | ---: | --- |"]
    for original in sorted(SCOPE):
        rows = [row for row in trace if row["phase3a_classification"] == original]
        counts = Counter(row["phase3b_classification"] for row in rows)
        outcomes = "、".join(f"`{label}` {count}" for label, count in sorted(counts.items()))
        out.append(f"| `{original}` | {len(rows)} | {outcomes} |")
    out += ["", "| 命名空间（指标范围） | 条目 | 3A 注册 | 3B 注册 | 3A 完整 | 3B 完整 |",
            "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for name in sorted({row["namespace"] for row in after}):
        previous = [row for row in before if row["namespace"] == name]
        current = [row for row in after if row["namespace"] == name]
        out.append(f"| {name} | {len(current)} | {format_coverage(tally(previous, 'registered', 'yes'), len(previous))} | "
                   f"{format_coverage(tally(current, 'registered', 'yes'), len(current))} | "
                   f"{tally(previous, 'status', 'local_full')} | {tally(current, 'status', 'local_full')} |")

    added = [row for row in after if row["registered"] == "yes" and
             base["matrix"][(row["kind"], row["api"])]["registered"] != "yes"]
    counts = Counter(row["namespace"] for row in added)
    out += ["", f"新增原生注册 {len(added)} 项。"]
    for name, count in sorted(counts.items()):
        names = "、".join(f"`{row['api']}`" for row in added if row["namespace"] == name)
        out.append(f"- {name}（{count}） {names}")
    old_gold = {(row["kind"], row["api"]) for row in before if row["tradingview_verified"] == "passed"}
    new_gold = {(row["kind"], row["api"]) for row in after if row["tradingview_verified"] == "passed"}
    out += ["", f"现有 TradingView 参考数据重跑通过 {len(old_gold & new_gold)} 项。"
            f"新增 TradingView 通过证据 {len(new_gold - old_gold)} 项，旧有证据中本轮未通过 {len(old_gold - new_gold)} 项。"]
    return "\n".join(out) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("baseline_plan", type=Path)
    parser.add_argument("final", type=Path)
    parser.add_argument("--base-sha", required=True)
    parser.add_argument("--stage", nargs=3, metavar=("LABEL", "REPORT_DIR", "PLAN"), action="append", default=[])
    args = parser.parse_args()
    stages = [(label, read_audit(Path(path), Path(plan))) for label, path, plan in args.stage]
    print(render_transition(read_audit(args.baseline, args.baseline_plan), read_audit(args.final), stages,
                            args.base_sha, args.final), end="")


if __name__ == "__main__":
    main()
