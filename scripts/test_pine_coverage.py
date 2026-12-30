"""Regression tests for the evidence and classification rules of the Pine audit."""

from pathlib import Path
from tempfile import TemporaryDirectory
import os
import subprocess
import sys
import unittest

from pine_coverage.evidence import (RUN_FILES, assert_same_inputs, hash_file, read_json, read_junit, validate_artifacts,
                                    validate_references, validate_results)
from pine_coverage.known import LOCAL_TESTS
from pine_coverage.phase3b import disposition, read_audit, trace_differences
from pine_coverage.phase3d import ta_declarations
from pine_coverage.probes import make_plan
from pine_coverage.registry import compare_signatures, index_reference, index_native, observed_type
from pine_coverage.report import TA_REFERENCE_TESTS, check_arguments, classify_probe, combine, declaration_numeric_evidence, platform_evidence, test_status


ROOT = Path(__file__).resolve().parent.parent


def param(name, required=True, kind="series int"):
    return {"name": name, "required": required, "type": kind, "allowed": []}


def api(kind, name, parameters=(), returns=("series int",)):
    return {
        "kind": kind, "name": name, "scope": "indicator",
        "declarations": [{"id": f"{kind}/{name}/signature", "parameters": list(parameters), "returns": list(returns)}],
    }


def native(name, parameters, required=1, **extra):
    return {"name": name, "parameters": parameters, "required": required, "unsupported": [], **extra}


def fixture():
    abs_api = api("function", "math.abs", [param("number")])
    smoke_only = api("constant", "math.pi", returns=("const float",))
    missing_api = api("function", "default_missing", [param("x")])
    snapshot = {"entries": [abs_api, smoke_only, missing_api]}
    plan = {"probes": make_plan(snapshot["entries"])}
    registry = {
        "signatures": [native("math.abs", ["number"])], "methods": [],
        "variables": [], "constants": ["math.pi", "math.e", "color.blue", "color.green"],
        "types": [], "fields": [], "argumentAliases": {}, "taProbes": [],
    }
    results = {}
    for q in plan["probes"]:
        status = "passed"
        if q["intent"] == "negative":
            category, compiled, executed = "expected_compile_rejection", "rejected_as_expected", "not_run"
        elif q["name"] == "default_missing":
            category, compiled, executed, status = "compile_rejection", "failed", "not_run", "failed"
        else:
            category, compiled, executed = "smoke", "passed", "passed"
        results[q["id"]] = {"id": q["id"], "status": status, "category": category,
                            "compile": compiled, "execute": executed, "behavior": "not_run"}
    captures = {"math": {"availability": "no_reference", "expressions": ["math.pi"], "test": "Golden#math"},
                "ta": {"availability": "no_reference", "captures": []}}
    receipt = {
        "identity": {"tested_commit": "contract-test"}, "tests": {"passed": 1, "failed": 0, "skipped": 1},
        "test_cases": {"Golden#math": "passed"}, "probes": {"passed": 1},
    }
    return snapshot, plan, registry, results, receipt, captures


class PineCoverageToolTest(unittest.TestCase):
    def test_ta_numeric_evidence_remains_unverified_if_any_reference_scene_was_not_run(self):
        snapshot = read_json(ROOT / "docs/pine-v6-coverage/reference.json")
        entries, _ = index_reference(snapshot)
        # Build a registry fixture directly from declarations, without a platform reference.
        reference = []
        for entry in entries.values():
            if not entry["name"].startswith("ta."):
                continue
            docs = entry["declarations"]
            variants = {}
            for index, declaration in enumerate(docs):
                if len(docs) == 1:
                    key = "single"
                elif len({len(row["parameters"]) for row in docs}) == len(docs):
                    key = "arity:" + str(len(declaration["parameters"]))
                else:
                    key = "result:" + declaration["returns"][0].split()[-1]
                variants[key] = [index]
            reference.append({"api": entry["name"] + ("()" if entry["kind"] == "function" else ""),
                              "variants": variants, "outputs": ["fixture"] * len(docs), "output_offset": 0})
        registry = {"taReferenceProbes": reference}
        tests = dict.fromkeys(TA_REFERENCE_TESTS, "passed")
        verified = declaration_numeric_evidence(entries, registry, tests)
        self.assertEqual(84, len(verified))
        self.assertTrue(all(row["status"] == "passed" for row in verified.values()))
        tests[TA_REFERENCE_TESTS[-1]] = "skipped"
        self.assertTrue(all(row["status"] == "skipped" for row in declaration_numeric_evidence(entries, registry, tests).values()))

    def test_overload_candidates_cannot_borrow_parameters_from_each_other(self):
        declaration = {"parameters": [param("x"), param("y"), param("z", required=False)]}
        primary = native("sample", ["x", "y"], required=2, id="primary")
        alternate = native("sample", ["x", "z"], required=1, id="alternate")
        matches = compare_signatures(declaration, [primary, alternate], {})
        self.assertEqual({("z",), ("y",)}, {tuple(row["missing"]) for row in matches})
        self.assertEqual("primary", matches[0]["id"])

    def test_missing_optional_parameters_and_required_locally_are_reported(self):
        declaration = {"parameters": [param("x"), param("limit", required=False), param("extra", required=False)]}
        found = native("sample", ["x", "limit"], required=2, id="only")
        row, = compare_signatures(declaration, [found], {})
        self.assertEqual(["extra"], row["missing"])
        self.assertEqual(["limit"], row["required_locally"])
        self.assertEqual(1, row["reference_min"])
        self.assertEqual(2, row["native_min"])

    def test_types_qualifiers_and_generic_receiver_members_are_checked(self):
        self.assertFalse(observed_type(["simple int"], "series int"))
        self.assertFalse(observed_type(["const float"], "const bool"))
        self.assertTrue(observed_type(["simple float"], "input int"))
        self.assertFalse(observed_type(["series float"], "series int", result=True))
        self.assertTrue(observed_type(["array<int/float>"], "series array<float>"))
        self.assertFalse(observed_type(["array<int>"], "series array<float>"))
        self.assertTrue(observed_type(["series int/float/array<int/float>/matrix<int/float>"], "series array<float>"))
        self.assertFalse(observed_type(["series int/float/array<int/float>/matrix<int/float>"], "series array<string>"))

    def test_generic_map_checks_key_value_and_receiver_independently(self):
        entry = api("method", "map.put", [param("key", kind="series <type of the map's elements>"),
                                          param("value", kind="series <type of the map's elements>")])
        declaration = entry["declarations"][0]
        declaration["receiver"] = ["map<>"]
        row = {"arguments": ["key", "value"]}
        call = {"method": True, "name": "map.put", "arguments": ["series map<string,float>", "const string", "series float"]}
        self.assertEqual((True, True, ""), check_arguments(entry, declaration, row, call))
        for actual in (["series map<string,float>", "const string", "series bool"],
                       ["series map<string,float>", "const int", "series float"],
                       ["series array<float>", "const string", "series float"]):
            with self.subTest(arguments=actual):
                self.assertFalse(check_arguments(entry, declaration, row, {**call, "arguments": actual})[0])

    def test_smoke_and_missing_registration_do_not_report_full_support(self):
        matrix, *_ = combine(*fixture())
        by_name = {row["api"]: row for row in matrix}
        self.assertEqual("local_smoke", by_name["math.abs"]["status"])
        self.assertEqual("not_verified", by_name["math.pi"]["behavior_verified"])
        self.assertEqual("no_reference", by_name["math.pi"]["tradingview_verified"])
        self.assertEqual("unsupported", by_name["default_missing"]["status"])

    def test_expected_runtime_exception_is_valid_behavior_not_failure(self):
        entry = api("function", "runtime.error", [param("message", kind="series string")], returns=("void",))
        declaration = entry["declarations"][0]
        probe = next(row for row in make_plan([entry]) if row["mode"] == "expected_runtime_exception")
        result = {"status": "passed", "category": "expected_runtime_exception", "compile": "passed",
                  "execute": "expected_exception", "behavior": "passed",
                  "observed_call": {"method": False, "arguments": ["const string"], "result": "const void"}}
        self.assertEqual("expected_runtime_exception", classify_probe(entry, declaration, probe, result, [{}], False)[0])

    def test_wrong_fixture_types_are_distinct_from_a_type_check_defect(self):
        entry = api("function", "sample", [param("number")])
        declaration = entry["declarations"][0]
        case = {"intent": "positive", "mode": "minimum_positional", "arguments": ["number"], "trust": "generated"}
        result = {"status": "passed", "category": "smoke", "execute": "passed",
                  "observed_call": {"method": False, "arguments": ["series bool"], "result": "series int"}}
        self.assertEqual("probe_defect", classify_probe(entry, declaration, case, result, [{}], False)[0])

    def test_stale_inputs_and_stale_case_lists_are_rejected(self):
        stamp = {"source_sha256": "source", "tests_sha256": "tests", "tools_sha256": "tools", "reference_sha256": "ref"}
        assert_same_inputs(stamp, {**stamp, "tested_commit": "report-only"})
        for key in stamp:
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "Stale"):
                assert_same_inputs(stamp, {**stamp, key: "changed"})
        snapshot, plan, registry, evidence, *_ = fixture()
        with self.assertRaisesRegex(ValueError, "case IDs"):
            validate_results(plan, list(evidence.values())[:-1])

    def test_missing_reference_cannot_be_a_platform_pass(self):
        references = {"math": {"availability": "no_reference"}, "ta": {"captures": [{"status": "passed"}]}}
        with self.assertRaisesRegex(ValueError, "capture hash"):
            validate_references({"math_sha256": None, "ta": [{"availability": "unreadable"}]}, references)

    def test_platform_checks_need_a_passing_junit_case_and_reference_hash(self):
        with TemporaryDirectory() as scratch:
            directory = Path(scratch)
            (directory / "TEST-Goldens.xml").write_text(
                '<testsuite><testcase classname="Goldens" name="math()[desktop]"/>'
                '<testcase classname="Goldens" name="ta"><skipped/></testcase></testsuite>',
                encoding="utf-8",
            )
            tests, totals, _ = read_junit(directory)
            self.assertEqual({"passed": 1, "failed": 0, "skipped": 1}, totals)
            math = {"availability": "available", "sha256": "reference", "expressions": ["math.abs(-2)"], "test": "Goldens#math"}
            capture = {"math": math, "ta": {"availability": "no_reference", "captures": []}}
            result = platform_evidence(capture, tests)
            self.assertEqual("passed", result[("function", "math.abs")][0])
            self.assertEqual({("function", "math.abs")}, set(result))
            math["test"] = "Goldens#ta"
            self.assertEqual("skipped", platform_evidence(capture, tests)[("function", "math.abs")][0])
            del math["sha256"]
            self.assertEqual("no_reference", platform_evidence(capture, tests)[("function", "math.abs")][0])

    def test_existing_regressions_require_the_actual_test_suite(self):
        expected = LOCAL_TESTS[("function", "map.put_all")]
        unrelated = "example.UnrelatedTest#" + expected[0].split("#")[1]
        self.assertEqual("not_observed", test_status({unrelated: "passed"}, expected))
        self.assertEqual("passed", test_status({expected[0]: "passed"}, expected))
        self.assertNotIn(("function", "footprint.delta"), LOCAL_TESTS)

    def test_receipt_rejects_modified_data_and_incomplete_artifact_list(self):
        with TemporaryDirectory() as scratch:
            directory = Path(scratch)
            for name in RUN_FILES:
                path = directory / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"sealed")
            junit = {"junit/TEST-test.xml": "same"}
            sealed = {name: hash_file(directory / name) for name in RUN_FILES} | junit
            validate_artifacts(directory, sealed, junit)
            with self.assertRaisesRegex(ValueError, "complete artifact set"):
                validate_artifacts(directory, {name: digest for name, digest in sealed.items() if name != "plan.json"}, junit)
            (directory / "jvm" / "probes.json").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "jvm/probes.json"):
                validate_artifacts(directory, sealed, junit)

    def test_pinned_inventory_preserves_count_and_separate_unary_binary_operators(self):
        snapshot = read_json(ROOT / "docs/pine-v6-coverage/reference.json")
        entries, declarations = index_reference(snapshot)
        self.assertEqual(1171, len(entries))
        self.assertEqual(1459, len(declarations))
        self.assertEqual(4, snapshot["source"]["prose_overloads"])
        cases = make_plan([entries[("operator", name)] for name in ("+", "-")])
        self.assertEqual(4, len({row["overload_id"] for row in cases}))
        self.assertEqual({-2, 1, 2, 5}, {row["assertion"]["plot"] for row in cases})
        self.assertEqual(4, len({row["source"] for row in cases}))

    def test_official_prose_reconciles_omissions_without_collapsing_distinct_returns(self):
        reference = read_json(ROOT / "docs/pine-v6-coverage/reference.json")
        entries, _ = index_reference(reference)
        alma = entries[("function", "ta.alma")]["declarations"][0]
        self.assertEqual(("floor", True, False, "false"), tuple(alma["parameters"][-1][key] for key in
                         ("name", "required_in_bundle", "required", "default_literal")))
        highest = entries[("function", "ta.highestbars")]["declarations"]
        explicit, implicit = highest
        self.assertNotEqual(explicit["id"], implicit["id"])
        self.assertEqual(["length"], [p["name"] for p in implicit["parameters"]])
        self.assertEqual("high", implicit["from_remarks"]["source"])
        rounded = entries[("function", "math.round")]["declarations"]
        self.assertEqual(4, sum(len(declaration["parameters"]) == 1 for declaration in rounded))
        self.assertTrue(all(d["parameters"][1]["required"] for d in rounded if len(d["parameters"]) == 2))

    def test_omission_controls_preserve_conditional_official_arguments(self):
        reference = read_json(ROOT / "docs/pine-v6-coverage/reference.json")
        entries = [entry for entry in reference["entries"] if entry["name"] in {"indicator", "ta.vwap"}]
        probes = {(item["name"], item["mode"]): item for item in make_plan(entries)}
        overlay = probes["indicator", "omit_overlay"]
        self.assertNotIn("overlay", overlay["arguments"])
        self.assertIn("scale=scale.right", overlay["source"])
        timeframe = probes["indicator", "omit_timeframe"]
        self.assertNotIn("timeframe", timeframe["arguments"])
        self.assertNotIn("timeframe_gaps", timeframe["arguments"])
        anchored = probes["ta.vwap", "omit_anchor"]
        self.assertEqual("negative", anchored["intent"])
        self.assertIn("anchor=", anchored["control"])
        self.assertNotIn("anchor", anchored["arguments"])
        self.assertIn("stdev_mult", anchored["arguments"])

    def test_positional_calls_keep_optional_slots_before_the_last_required_argument(self):
        sample = api("function", "sample", [param("first", False), param("second"), param("tail", False)])
        cases = {q["mode"]: q for q in make_plan([sample])}
        self.assertEqual(["first", "second"], cases["minimum_positional"]["arguments"])
        self.assertEqual(["second"], cases["minimum_named"]["arguments"])
        self.assertEqual(cases["minimum_positional"]["source"], cases["unknown_named"]["control"])

        entries = read_json(ROOT / "docs/pine-v6-coverage/reference.json")["entries"]
        for entry in (item for item in entries if item["name"] == "array.insert"):
            cases = {q["mode"]: q for q in make_plan([entry])}
            receiver = ["id"] if entry["kind"] == "function" else []
            self.assertEqual(receiver + ["index", "value"], cases["minimum_positional"]["arguments"])
            self.assertEqual(receiver + ["value"], cases["minimum_named"]["arguments"])
            self.assertIn("-1, 2.0)", cases["minimum_positional"]["source"])
            self.assertNotEqual(cases["minimum_positional"]["source"], cases["all_positional"]["source"])
            self.assertEqual("negative", cases["arity_below_min"]["intent"])
            self.assertIn("value=2.0", cases["minimum_named"]["source"])

    def test_market_probes_use_domain_values_in_positive_calls_and_negative_controls(self):
        entries = read_json(ROOT / "docs/pine-v6-coverage/reference.json")["entries"]
        samples = {
            "request.earnings": {"ticker": "NASDAQ:AAPL"},
            "request.dividends": {"ticker": "NASDAQ:AAPL"},
            "request.splits": {"ticker": "NASDAQ:AAPL"},
            "request.financial": {"symbol": "NASDAQ:AAPL", "financial_id": "TOTAL_REVENUE", "period": "FY"},
            "request.quandl": {"ticker": "CFTC/SB_FO_ALL"},
            "request.seed": {"source": "seed_crypto_santiment", "symbol": "BTC_SENTIMENT_POSITIVE_TOTAL"},
            "request.currency_rate": {"from": "USD", "to": "EUR"},
            "request.economic": {"country_code": "US", "field": "GDPQQ"},
            "ticker.renko": {"style": "ATR", "source": "OHLC"},
            "ticker.pointfigure": {"style": "ATR", "source": "hl"},
            "ticker.kagi": {"style": "ATR"},
        }
        cases = make_plan([entry for entry in entries if entry["name"] in samples])
        self.assertEqual(set(samples), {q["name"] for q in cases})
        controls = {(q["overload_id"], q["source"]) for q in cases if q["intent"] == "positive"}
        for case in cases:
            with self.subTest(probe=case["id"]):
                if case["intent"] == "negative":
                    self.assertIn((case["overload_id"], case["control"]), controls)
                    continue
                self.assertNotIn('"Sample"', case["source"])
                self.assertNotIn("line.style_solid", case["source"])
                for name, value in samples[case["name"]].items():
                    if name in case["arguments"]:
                        self.assertIn(f'"{value}"', case["source"])

    def test_currency_and_annotation_probes_do_not_share_evidence_levels(self):
        entries = read_json(ROOT / "docs/pine-v6-coverage/reference.json")["entries"]
        relevant = [row for row in entries if row["name"].startswith("currency.") or
                    row["kind"] == "annotation" and row["name"] != "@version="]
        probes = make_plan(relevant)
        currencies = [probe for probe in probes if probe["mode"] == "currency_value"]
        self.assertEqual(56, len(currencies))
        self.assertEqual(56, len({probe["overload_id"] for probe in currencies}))
        for probe in currencies:
            self.assertEqual({"plot": 1.0}, probe["assertion"])
            self.assertIn(f'const string value = {probe["name"]}', probe["source"])
        documentation = [probe for probe in probes if probe["mode"] == "documentation_attachment"]
        self.assertEqual(8, len(documentation))
        self.assertTrue(all("unobservable" in probe["expectation"] and not probe.get("assertion")
                            for probe in documentation))

    def test_disappearing_negative_does_not_resolve_a_historical_compiler_defect(self):
        from pine_coverage.report import render

        with TemporaryDirectory() as scratch:
            directory = Path(scratch)
            snap, plan, registry, result, receipt, captures = fixture()
            plan["identity"] = receipt["identity"]
            row = next(sample for sample in plan["probes"] if sample["name"] == "math.abs" and sample["intent"] == "negative")
            result[row["id"]].update(status="failed", compile="passed", category="invalid_call_accepted")
            render(directory, snap, plan, registry, result, receipt, captures)
            baseline = read_audit(directory)
            self.assertEqual("compiler_defect", next(x["classification"] for x in baseline["differences"]
                                                     if x["case_id"] == row["id"]))
            final = {**baseline, "probes": {key: item for key, item in baseline["probes"].items() if key != row["id"]}}
            transition = next(x for x in trace_differences(baseline, final) if x["case_id"] == row["id"])
            self.assertEqual("unpaired", transition["phase3b_classification"])
            self.assertEqual("", transition["phase3b_first_reproduced_commit"])
            self.assertNotEqual("", transition["phase3a_case_sha256"])
            self.assertIn("No resolution", transition["remaining"])
            self.assertEqual("unpaired", disposition(transition, final)[0])

    def test_ta_trace_requires_each_official_declaration_and_output_column_once(self):
        official = [{"namespace": "ta", "kind": "function", "api": f"ta.test{i}",
                     "signature": f"ta.test{i}(series float source) → series float", "overload_id": f"test{i}/single"}
                    for i in range(69)]
        probes = [{"api": f"ta.test{i}()", "outputs": [f"ta.test{i}(close)"], "variants": {"single": [0]},
                   "output_offset": i} for i in range(69)]
        for i in range(15):
            official.append({**official[i], "overload_id": f"test{i}/two",
                             "signature": f"ta.test{i}(series float source, simple int length) → series float"})
            probes[i]["outputs"].append(f"ta.test{i}(close, 5)")
            probes[i]["variants"] = {"arity:1": [0], "arity:2": [1]}
        manifest = {"probes": probes}
        self.assertEqual(84, len(ta_declarations(official, manifest)))
        with self.assertRaisesRegex(ValueError, "Missing or duplicate reference for"):
            ta_declarations(official + [official[-1]], manifest)
        probes[0]["variants"]["arity:2"] = [0]
        with self.assertRaisesRegex(ValueError, "Missing or duplicate reference columns"):
            ta_declarations(official, manifest)

    def test_same_inputs_generate_byte_identical_reports(self):
        with TemporaryDirectory() as scratch:
            first, second = Path(scratch) / "first", Path(scratch) / "second"
            script = ("from pathlib import Path; import sys; from test_pine_coverage import fixture; "
                      "from pine_coverage.report import render; render(Path(sys.argv[1]), *fixture())")
            for seed, directory in (("1", first), ("2", second)):
                subprocess.run((sys.executable, "-c", script, str(directory)), cwd=ROOT / "scripts",
                               env={**os.environ, "PYTHONHASHSEED": seed}, check=True)
            self.assertEqual({p.name: p.read_bytes() for p in first.iterdir()},
                             {p.name: p.read_bytes() for p in second.iterdir()})

    def test_same_name_function_method_and_constant_keep_separate_identities(self):
        snapshot = {"entries": [api(kind, "same") for kind in ("function", "method", "constant")]}
        entries, overloads = index_reference(snapshot)
        self.assertEqual(3, len(entries))
        self.assertEqual(3, len(overloads))
        with self.assertRaisesRegex(ValueError, "Duplicate API"):
            index_reference({"entries": snapshot["entries"] + snapshot["entries"][:1]})
        binding = native("same", [])
        reg = {"signatures": [binding, binding], "methods": [binding], "variables": [], "types": [], "fields": [],
               "constants": ["same", "same"]}
        self.assertEqual({("function", "same"), ("method", "same"), ("constant", "same")}, set(index_native(reg)))
        self.assertTrue(all(len(rows) == 1 for rows in index_native(reg).values()))


if __name__ == "__main__":
    unittest.main()
