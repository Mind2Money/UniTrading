"""Combine independent registry, compiler, runtime and regression evidence."""

from collections import Counter, defaultdict
import csv
from hashlib import sha256
import json

from .evidence import write_json
from .known import LOCAL_TESTS, PARTIAL, UNAVAILABLE
from .phase3d import ta_declarations
from .registry import (CALLABLE, PARSER_KINDS, compare_signatures, contract_parameters, index_native,
                       fingerprint, generic_arguments, index_reference, namespace, native_key, observed_type,
                       resolve_generic, return_contract)


STATES = ("local_full", "local_smoke", "partial", "unverified", "unsupported")
TA_TESTS = ("everyNativeNameMatchesTheIndependentReference", "everyNativeNameMatchesInAHigherTimeframeRequest",
            "everyNativeNameRollsBackOpenUpdatesAndCommitsTheClose")
TA_REFERENCE_TESTS = tuple(f"com.unitrading.chart.pine.PineTaConformanceTest#{name}" for name in
                           (*TA_TESTS, "everyDeclarationMatchesWithTiesAndZeroVolumeWithoutMissingSources"))
DIFFERENCE_FIELDS = ("classification", "kind", "namespace", "api", "scope", "overload_id", "case_id", "detail")


def write_csv(path, rows, fields=None):
    with path.open("w", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=fields or list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def read_csv(path):
    with path.open(newline="", encoding="utf-8-sig") as source:
        return list(csv.DictReader(source))


def semicolon(values):
    return "; ".join(str(value) for value in values)


def positive_stage(values, compiled):
    states = set(values)
    passing = {"passed"} if compiled else {"passed", "expected_exception"}
    failures = states & {"failed", "mixed"}
    ran = bool(states & (passing | {"mixed"}))
    if ran and failures:
        return "mixed"
    if ran:
        return "passed"
    if failures:
        return "failed"
    return "data_unavailable" if "data_unavailable" in states else "not_verified"


def test_status(cases, names):
    observed = [cases.get(name, "not_observed") for name in names]
    if not observed:
        return "not_attributed"
    if all(state == "passed" for state in observed):
        return "passed"
    if any(state in {"failed", "mixed"} for state in observed):
        return "failed"
    return "skipped" if "skipped" in observed else "not_observed"


def platform_evidence(captures, tests):
    result = {}
    math = captures["math"]
    availability = math["availability"]
    status = test_status(tests, [math["test"]]) if availability == "available" and math.get("sha256") else "no_reference"
    for expression in math["expressions"]:
        name, sep, _ = expression.partition("(")
        key = "function" if sep else "constant", name
        row = result.setdefault(key, [status, [], math.get("sha256", "")])
        if expression not in row[1]:
            row[1].append(expression)
    ta = captures["ta"]
    for file in ta["captures"]:
        if not file.get("sha256"):
            continue
        for api, errors in file.get("apis", {}).items():
            key = ("function", api[:-2]) if api.endswith("()") else ("variable", api)
            row = result.setdefault(key, ["passed", [], ""])
            if errors or file["status"] == "failed" and not file.get("confirmed"):
                row[0] = "failed"
            row[1].append(f"{file['mode']} with {file['confirmed']} confirmed values")
            hashes = (row[2].split("; ") if row[2] else []) + [file["sha256"]]
            row[2] = semicolon(sorted(set(hashes)))
    return result


def check_arguments(entry, declaration, row, observed):
    method = entry["kind"] == "method"
    if method != observed["method"]:
        return False, False, "wrong call form"
    actual = observed["arguments"]
    receiver = None
    if method:
        supported_receivers = declaration.get("receiver", [])
        if not actual:
            return False, False, "missing observed receiver"
        receiver = observed_type(supported_receivers, actual[0])
        if receiver is False:
            return False, False, "receiver type " + actual[0]
        actual = actual[1:]
    arguments = row["arguments"]
    if len(arguments) != len(actual):
        return None, None, ""
    params = {parameter["name"]: parameter for parameter in contract_parameters(declaration)}
    generic = generic_arguments(entry, observed)
    constraints = []
    for name, value in zip(arguments, actual, strict=True):
        if name not in params:
            return None, None, ""
        param = params[name]
        # Displayed types describe the overload discriminator; the allowed IDs include weaker qualifiers.
        display = resolve_generic(param["type"], name, generic)
        if entry["name"] == "map.put_all" and name == "id2" and generic:
            display = f"series map<{','.join(generic[1])}>"
        match = observed_type([display], value)
        if match is False:
            allowed = observed_type(param.get("allowed", []), value)
            if allowed is not True or display != param["type"]:
                return False, receiver, f"{name} expects {display}, fixture was {value}"
        constraints.append(match)
    return (True if all(c is True for c in constraints) else None), receiver, ""


def alternative_result(entry, declaration, row, observed):
    for alternate in entry["declarations"]:
        if alternate["id"] == declaration["id"]:
            continue
        names = {p["name"]: p for p in contract_parameters(alternate)}
        if not set(row["arguments"]) <= names.keys() or any(
                p["required"] and p["name"] not in row["arguments"] for p in names.values()):
            continue
        parameters_ok, _, _ = check_arguments(entry, alternate, row, observed)
        returns = return_contract(alternate, generic_arguments(entry, observed))
        if parameters_ok and observed_type(returns, observed["result"], result=True) is True:
            return True
    return False


def classify_probe(entry, declaration, row, result, native, minimum_omission_supported):
    """Return explanation, separating valid evidence from generator or fixture errors."""
    category = result["category"]
    observed = result.get("observed_call")
    detail = result.get("detail", "")
    trusted = row["trust"] == "contract"
    type_status = receiver_status = return_status = "not_verified"
    if observed and row["intent"] == "positive" and row["mode"] not in {"state_assertion", "boundary"} and not row.get("defaults"):
        good_arguments, good_receiver, note = check_arguments(entry, declaration, row, observed)
        receiver_status = "passed" if good_receiver and entry["kind"] == "method" else "not_verified"
        if good_arguments is False:
            return "probe_defect", note + (f" | {detail}" if detail else ""), "fixture_mismatch", receiver_status, return_status
        if good_arguments:
            type_status = "passed"
            returns = return_contract(declaration, generic_arguments(entry, observed))
            matches = observed_type(returns, observed["result"], result=True)
            if matches is True:
                return_status = "passed"
            elif matches is False:
                if alternative_result(entry, declaration, row, observed):
                    return_status = "alternate_overload"
                elif trusted and result["status"] == "passed":
                    return ("compiler_defect", f"Return type {observed['result']} differs from {' / '.join(returns)}",
                            type_status, receiver_status, "failed")
                else:
                    return_status = "needs_review"
    if category in {"smoke", "behavior", "expected_compile_rejection", "expected_runtime_exception", "missing_data", "no_evidence"}:
        return category, detail, type_status, receiver_status, return_status
    if not native and entry["kind"] not in PARSER_KINDS and category in {"compile_rejection", "control_rejected"}:
        return "unimplemented", detail, type_status, receiver_status, return_status
    if entry["name"] in UNAVAILABLE and result["execute"] == "failed":
        return "missing_data", detail, type_status, receiver_status, return_status
    if category in {"control_rejected", "wrong_compile_diagnostic"}:
        return "probe_defect", detail, type_status, receiver_status, return_status
    if category == "invalid_call_accepted":
        expectation = row.get("expectation", {})
        if expectation.get("diagnostic") in {"wrong_type", "wrong_qualifier"}:
            parameter = expectation.get("argument")
            if parameter in row["arguments"]:
                if observed is None:
                    return "needs_review", "The accepted call has no type trace", type_status, receiver_status, return_status
                index = row["arguments"].index(parameter) + int(observed["method"])
                if index >= len(observed["arguments"]):
                    return "needs_review", "The accepted argument is missing from the type trace", type_status, receiver_status, return_status
                actual = observed["arguments"][index]
                specs = [p["type"] for p in contract_parameters(declaration) if p["name"] == parameter]
                constraint = observed_type(specs, actual)
                if constraint is True:
                    return "probe_defect", f"The negative fixture supplied compatible {actual}", type_status, receiver_status, return_status
                if constraint is None:
                    return "needs_review", f"The official type constraint could not be resolved for {actual}", type_status, receiver_status, return_status
        return "compiler_defect", f"Accepted {row['mode']} after its valid compile control passed", type_status, receiver_status, return_status
    if category in {"assertion_mismatch", "missing_expected_exception", "runtime_exception"} and trusted:
        return "runtime_defect", detail or category, type_status, receiver_status, return_status
    if category in {"compile_rejection", "compiler_exception"}:
        omitted = [p for p in contract_parameters(declaration) if not p["required"] and p["name"] not in row["arguments"]]
        documented_omission = bool(omitted) and all(p.get("optional_in_prose") or p.get("default_literal") is not None
                                                   for p in omitted)
        if (trusted and result.get("failure_line") == row["target_line"] and minimum_omission_supported and
                documented_omission and
                ("缺少参数" in detail or "没有匹配的方法" in detail) and "positional" not in row["mode"]):
            return "compiler_defect", detail, type_status, receiver_status, return_status
        return "needs_review", detail, type_status, receiver_status, return_status
    return "needs_review", detail, type_status, receiver_status, return_status


def overload_summary(entry, number, declaration, native, aliases, observations, numeric=None):
    shapes = compare_signatures(declaration, native, aliases) if entry["kind"] in CALLABLE else []
    best = shapes[0] if shapes else {}
    observed_all_named = any(row["mode"] in {"all_named", "minimum_named"} and result["compile"] == "passed"
                             and set(row["arguments"]) == {p["name"] for p in contract_parameters(declaration)}
                             for row, result in observations)
    observed_all_positional = any(row["mode"] in {"all_positional", "minimum_positional"} and result["compile"] == "passed"
                                  and row["arguments"] == [p["name"] for p in contract_parameters(declaration)]
                                  for row, result in observations)
    declared_default_gap = bool(best.get("required_locally")) and observed_all_named
    cases = []
    for row, result in observations:
        verdict, detail, types, receiver, returns = classify_probe(entry, declaration, row, result, native, declared_default_gap)
        cases.append({
            "case_id": row["id"], "overload_id": declaration["id"], "kind": entry["kind"], "api": entry["name"],
            "mode": row["mode"], "intent": row["intent"], "status": result["status"],
            "compile": result["compile"], "execute": result["execute"], "behavior": result["behavior"],
            "classification": verdict, "parameters": types, "receiver": receiver, "return_type": returns,
            "observed_inputs": semicolon(result.get("observed_call", {}).get("arguments", [])),
            "observed_result": result.get("observed_call", {}).get("result", ""),
            "detail": detail, "source_sha256": sha256(row["source"].encode()).hexdigest(),
            "probe_sha256": fingerprint(row),
        })
    positive = [c for c in cases if c["intent"] == "positive" and c["classification"] != "probe_defect"]
    behavior_evidence = [c["case_id"] for c in positive if c["behavior"] == "passed" and c["classification"] in {
        "behavior", "expected_runtime_exception",
    }]
    defects = [c for c in cases if c["classification"] in {"compiler_defect", "runtime_defect"}]
    required_names = {p["name"] for p in contract_parameters(declaration) if p["required"]}
    optional_names = {p["name"] for p in contract_parameters(declaration) if not p["required"]}
    verified_omissions = set()
    verified_defaults = set()
    for row, verdict in zip((row for row, _ in observations), cases, strict=True):
        if verdict["intent"] != "positive" or verdict["classification"] == "probe_defect":
            continue
        if verdict["classification"] == "behavior":
            verified_defaults.update(row.get("defaults", []))
        if verdict["compile"] == "passed" and row["mode"] not in {"state_assertion", "boundary"} and not row.get("defaults"):
            names = set(row["arguments"])
            if required_names <= names:
                verified_omissions.update(optional_names - names)
    shape_gap = (bool(best.get("receiver_mismatch"))
                 or bool(best.get("variadic_mismatch"))
                 or bool(best.get("position_mismatch")) and not observed_all_positional
                 or bool(best.get("missing") or best.get("required_locally"))
                 and not (observed_all_named and verified_omissions == optional_names))
    positive_compiled = positive_stage((c["compile"] for c in positive), True)
    positive_executed = positive_stage((c["execute"] for c in positive), False)
    required_overload_checks = any(c["parameters"] == c["return_type"] == "passed" for c in positive)
    if optional_names:
        required_overload_checks &= (observed_all_named and verified_omissions == optional_names and
                                     verified_defaults == optional_names)
    if entry["kind"] == "method":
        required_overload_checks &= any(c["receiver"] == "passed" for c in positive)
    if entry["kind"] not in CALLABLE:
        required_overload_checks = bool(behavior_evidence)
    negative_passed = sum(c["classification"] == "expected_compile_rejection" for c in cases)
    locally_numeric = numeric is not None and numeric["status"] == "passed"
    full = (required_overload_checks and positive_compiled == positive_executed == "passed" and not defects and not shape_gap
            and (bool(behavior_evidence) or locally_numeric and (entry["kind"] not in CALLABLE or negative_passed > 0)))
    signature = " / ".join("\n".join(line.rstrip() for line in statement.splitlines())
                           for statement in declaration.get("syntax", []))
    return {
        "kind": entry["kind"], "namespace": namespace(entry["name"]), "api": entry["name"], "scope": entry["scope"],
        "declaration": number, "overload_id": declaration["id"],
        "signature": signature, "official_type_or_return": (
            declaration.get("type", "") or " | ".join(return_contract(declaration, None))),
        "official_receiver": " | ".join(declaration.get("receiver", [])),
        "official_parameters": semicolon(f"{p['name']} {p['type']}{'' if p['required'] else ' (optional)'}"
                                        for p in declaration.get("parameters", [])),
        "documented_defaults": semicolon(f"{p['name']}={p['default_literal']}" for p in declaration.get("parameters", [])
                                         if not p["required"] and p.get("default_literal") is not None),
        "implicit_parameters": json.dumps(declaration.get("from_remarks", {}), sort_keys=True),
        "native_candidates": semicolon(c["id"] for c in shapes), "candidate_differences": json.dumps(shapes, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
        "missing_parameters": semicolon(best.get("missing", [])) if shape_gap else "",
        "required_locally": semicolon(best.get("required_locally", [])) if shape_gap else "",
        "position_mismatch": semicolon(best.get("position_mismatch", [])) if shape_gap else "",
        "receiver_mismatch": bool(best.get("receiver_mismatch")),
        "variadic_mismatch": bool(best.get("variadic_mismatch")),
        "observed_omissions": semicolon(sorted(verified_omissions)),
        "observed_defaults": semicolon(sorted(verified_defaults)),
        "compilable": positive_compiled, "executable": positive_executed,
        "argument_types": "passed" if any(c["parameters"] == "passed" for c in positive) else "not_verified",
        "receiver_types": "passed" if any(c["receiver"] == "passed" for c in positive) else "not_verified",
        "return_types": "passed" if any(c["return_type"] == "passed" for c in positive) else "not_verified",
        "behavior_verified": "passed" if behavior_evidence or locally_numeric else "not_verified",
        "behavior_evidence": semicolon(behavior_evidence),
        "local_numeric_status": numeric["status"] if numeric else "not_attributed",
        "local_numeric_columns": numeric["columns"] if numeric else "",
        "local_numeric_expressions": numeric["expressions"] if numeric else "",
        "local_numeric_evidence": semicolon(TA_REFERENCE_TESTS) if numeric else "",
        "negative_passed": negative_passed,
        "behavior_full": full, "shape_gap": shape_gap,
        "case_counts": json.dumps(Counter(c["classification"] for c in cases), sort_keys=True),
        "probe_count": len(cases),
    }, cases


def declaration_numeric_evidence(entries, registry, test_cases):
    reference = registry.get("taReferenceProbes")
    if reference is None:
        return {}
    declarations = [{"namespace": "ta", "api": entry["name"], "kind": entry["kind"],
                     "overload_id": declaration["id"], "signature": " / ".join(declaration.get("syntax", []))}
                    for entry in entries.values() if namespace(entry["name"]) == "ta"
                    for declaration in entry["declarations"]]
    rows = ta_declarations(declarations, {"probes": reference})
    status = test_status(test_cases, TA_REFERENCE_TESTS)
    return {row["overload_id"]: {**row, "status": status} for row in rows}


def combine(snapshot, plan, registry, results, receipt, captures):
    entries, declarations = index_reference(snapshot)
    registers = index_native(registry)
    grouped = defaultdict(list)
    for probe in plan["probes"]:
        if probe["overload_id"] not in declarations:
            raise ValueError(f"Unrecognized official declaration: {probe['overload_id']}")
        grouped[probe["overload_id"]].append((probe, results[probe["id"]]))
    platform = platform_evidence(captures, receipt["test_cases"])
    numeric = declaration_numeric_evidence(entries, registry, receipt["test_cases"])
    matrix, overloads, probes, differences = [], [], [], []
    matched = set()
    for key, entry in entries.items():
        kind, name = key
        native = registers.get(native_key(kind, name), [])
        matched.add(native_key(kind, name))
        aliases = registry["argumentAliases"].get(name, {})
        details, cases = [], []
        for number, declaration in enumerate(entry["declarations"], 1):
            detail, case_rows = overload_summary(entry, number, declaration, native, aliases, grouped[declaration["id"]],
                                                 numeric.get(declaration["id"]))
            details.append(detail)
            cases.extend(case_rows)
        overloads.extend(details)
        probes.extend(cases)
        category_counts = Counter(c["classification"] for c in cases)
        for sample in cases:
            classification = sample["classification"]
            if classification in {"smoke", "behavior", "expected_runtime_exception", "expected_compile_rejection", "unimplemented"}:
                continue
            differences.append({**{k: sample[k] for k in ("classification", "kind", "api", "overload_id", "case_id", "detail")},
                                "namespace": namespace(name), "scope": entry["scope"]})
        weak = PARTIAL.get(name, "") if native else ""
        if namespace(name) in {"footprint", "volume_row", "log"} and native:
            weak = "Venue data or log retention is implementation-dependent."
        missing = [d for d in details if d["shape_gap"]]
        for d in missing:
            differences.append({
                "classification": "binding_shape_gap", "kind": kind, "namespace": namespace(name), "api": name,
                "scope": entry["scope"], "overload_id": d["overload_id"], "case_id": "",
                "detail": (f"Missing {d['missing_parameters'] or '—'} | Required locally {d['required_locally'] or '—'}"
                           f" | Position {d['position_mismatch'] or '—'} | Receiver {d['receiver_mismatch']}"
                           f" | Variadic {d['variadic_mismatch']}"),
            })
        compiled = positive_stage([d["compilable"] for d in details], True)
        executed = positive_stage([d["executable"] for d in details], False)
        verified_status, platform_cases, reference_hash = platform.get(key, ("no_reference", [], ""))
        ta_key = name + "()" if kind == "function" else name
        ta_cases = ([f"com.unitrading.chart.pine.PineTaConformanceTest#{test}" for test in TA_TESTS]
                    if kind in {"function", "variable"} and ta_key in registry["taProbes"] else [])
        if any(d["local_numeric_status"] != "not_attributed" for d in details):
            ta_cases = list(TA_REFERENCE_TESTS)
        regression_cases = [*LOCAL_TESTS.get(key, ()), *ta_cases]
        regression = test_status(receipt["test_cases"], regression_cases)
        behavior = any(d["behavior_verified"] == "passed" for d in details) or regression == "passed" or verified_status == "passed"
        unimplemented = (not native and kind not in PARSER_KINDS and compiled not in {"passed", "mixed"})
        if entry["scope"] == "strategy" or name in UNAVAILABLE or unimplemented:
            status = "unsupported"
        elif weak or missing or category_counts["compiler_defect"] or category_counts["runtime_defect"]:
            status = "partial"
        elif not native and kind not in PARSER_KINDS:
            status = "partial"
        elif all(d["behavior_full"] for d in details):
            status = "local_full"
        elif executed in {"passed", "mixed"}:
            status = "local_smoke"
        else:
            status = "unverified"
        if status == "unsupported" or not cases:
            classification = ("strategy_out_of_scope" if entry["scope"] == "strategy" else "unimplemented"
                              if status == "unsupported" and name not in UNAVAILABLE else "missing_data"
                              if name in UNAVAILABLE else "no_evidence")
            differences.append({
                "classification": classification, "kind": kind, "namespace": namespace(name), "api": name,
                "scope": entry["scope"], "overload_id": "", "case_id": "",
                "detail": UNAVAILABLE.get(name, ""),
            })
        matrix.append({
            "kind": kind, "namespace": namespace(name), "api": name, "scope": entry["scope"],
            "official_declarations": len(details),
            "registered": "yes" if native else "parser" if kind in PARSER_KINDS else "no",
            "native_signatures": len(native), "compilable": compiled, "executable": executed,
            "behavior_verified": "passed" if behavior else "not_verified", "tradingview_verified": verified_status,
            "status": status, "regression": regression, "regression_evidence": semicolon(regression_cases),
            "tradingview_evidence": semicolon(platform_cases), "tradingview_reference_sha256": reference_hash,
            "probe_count": len(cases), "probe_classifications": json.dumps(category_counts, sort_keys=True),
            "notes": "Strategy engine outside scope." if entry["scope"] == "strategy" else UNAVAILABLE.get(name, weak),
        })
    extras = [{"kind": kind, "api": name} for kind, name in sorted(registers.keys() - matched)]
    return matrix, overloads, probes, differences, extras


def totals_for(matrix, indicators_only=False):
    rows = [r for r in matrix if not indicators_only or r["scope"] == "indicator"]
    statuses = Counter(row["status"] for row in rows)
    return {
        "items": len(rows),
        "declarations": sum(int(row["official_declarations"]) for row in rows),
        "registered": sum(row["registered"] == "yes" for row in rows),
        **{status: statuses[status] for status in STATES},
    }


def summary_text(matrix, probes, receipt, captures):
    all_rows, indicator = (totals_for(matrix, group) for group in (False, True))
    lines = [
        "# Pine v6 API 兼容性审计", "",
        f"被测提交 `{receipt['identity']['tested_commit']}`。",
        f"官方条目 {all_rows['items']} 个，声明 {all_rows['declarations']} 条。指标 {indicator['items']} 个，策略 {all_rows['items'] - indicator['items']} 个。",
        f"原生注册 {all_rows['registered']} 个。实际运行 {len(probes)} 个探针，其中 {receipt['probes'].get('passed', 0)} 项通过、"
        f"{receipt['probes'].get('failed', 0)} 项失败、{receipt['probes'].get('skipped', 0)} 项跳过。",
        f"JVM 回归 {receipt['tests']['passed']} 项通过、{receipt['tests']['failed']} 项失败、{receipt['tests']['skipped']} 项跳过。",
        "", "| 分类 | 全部 | 指标范围 |", "| --- | ---: | ---: |",
    ]
    lines += [f"| {name} | {all_rows[name]} | {indicator[name]} |" for name in STATES]
    math = [row for row in matrix if row["namespace"] == "math" and row["tradingview_verified"] == "passed"]
    ta = [row for row in matrix if row["namespace"] == "ta" and row["tradingview_verified"] == "passed"]
    attributed = sum(row["regression"] == "passed" for row in matrix)
    lines += ["", f"有独立回归归属并通过的 API 共 {attributed} 项。",
              f"TradingView 样本对照通过 Math {len(math)} 项、TA {len(ta)} 项。",
              f"Math 参考状态 `{captures['math']['availability']}`。TA 参考状态 `{captures['ta']['availability']}`。",
              "", "| 命名空间 | 官方条目 | 原生注册 | 注册率 | 本地完整 | 本地烟测 | 部分支持 | 待验证 | 不支持 |",
              "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    grouped = defaultdict(list)
    for row in matrix:
        grouped[row["namespace"]].append(row)
    for name, rows in sorted(grouped.items()):
        totals = totals_for(rows)
        counts = " | ".join(str(totals[key]) for key in ("local_full", "local_smoke", "partial", "unverified", "unsupported"))
        lines.append(f"| {name} | {totals['items']} | {totals['registered']} | {totals['registered'] / totals['items']:.1%} | {counts} |")
    return "\n".join(lines) + "\n"


def render(destination, snapshot, plan, registry, results, receipt, captures):
    matrix, overloads, probes, differences, extras = combine(snapshot, plan, registry, results, receipt, captures)
    destination.mkdir(parents=True, exist_ok=True)
    for file, rows, fields in (
        ("matrix.csv", matrix, None), ("overloads.csv", overloads, None), ("probe-results.csv", probes, None),
        ("differences.csv", differences, DIFFERENCE_FIELDS), ("unitrading-only.csv", extras, ("kind", "api")),
    ):
        write_csv(destination / file, rows, fields)
    by_id = index_native(registry)
    write_json(destination / "registry.json", {**registry, "source": receipt["identity"], "official_source": snapshot.get("source"),
                                                "native_index": [s for rows in by_id.values() for s in rows]})
    write_json(destination / "plan.json", plan)
    write_json(destination / "evidence.json", {**receipt, "platform": captures})
    (destination / "summary.md").write_text(summary_text(matrix, probes, receipt, captures), encoding="utf-8", newline="\n")
    return totals_for(matrix, True)
