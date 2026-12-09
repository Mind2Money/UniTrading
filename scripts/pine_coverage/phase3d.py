"""Prepare the original platform probes and trace Phase 3D evidence by declaration."""

import argparse
import csv
import json
import re
from collections import Counter, defaultdict
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile

from .evidence import hash_file, read_json, write_json


def read_rows(path):
    with path.open(encoding="utf-8-sig", newline="") as source:
        return list(csv.DictReader(source))


def write_rows(path, rows):
    with path.open("w", encoding="utf-8-sig", newline="") as destination:
        writer = csv.DictWriter(destination, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def verified_bytes(archive, name, expected):
    data = archive.read(name)
    if sha256(data).hexdigest() != expected:
        raise ValueError(f"Wrong evidence checksum for {name}")
    return data


def prepare_platform(archive_path, destination):
    destination.mkdir(parents=True, exist_ok=True)
    rows = []
    plan = []
    with ZipFile(archive_path) as archive:
        checksums = {}
        for entry in archive.read("SHA256SUMS").decode().splitlines():
            digest, name = entry.split("  ", 1)
            if name in checksums:
                raise ValueError(f"Duplicate baseline evidence entry {name}")
            checksums[name] = digest

        def original(name):
            return verified_bytes(archive, name, checksums[name])

        parameters = json.loads(original("platform/parameters/manifest.json"))
        intrabar = json.loads(original("platform/intrabar/manifest.json"))
        controls = {item["id"]: item for item in json.loads(original("local-controls/plan.json"))["probes"]}

        for group, scripts in (("parameters", parameters["source_files"]), ("intrabar", intrabar)):
            directory = destination / group
            directory.mkdir(exist_ok=True)
            for item in scripts:
                filename = item["file"]
                if Path(filename).name != filename:
                    raise ValueError(f"Invalid fixture filename {filename}")
                name = f"platform/{group}/{filename}"
                data = original(name)
                if sha256(data).hexdigest() != item["sha256"]:
                    raise ValueError(f"Baseline fixture changed {name}")
                (directory / filename).write_bytes(data)
                content = data.decode()
                source_id = item.get("probe_id", item.get("case"))
                key = f"{group}/{filename}"
                control = controls.get(source_id)
                if control is not None:
                    if control["source"] != content:
                        raise ValueError(f"Explicit control source changed for {name}")
                    probe = {**control, "id": key}
                else:
                    probe = {"id": key, "name": "indicator", "target_line": 2, "source": content, "intent": "positive"}
                if filename == "forbidden-drawing-collection.pine":
                    line = next(i for i, text in enumerate(content.splitlines(), 1) if text.startswith("varip "))
                    probe.update(intent="negative", target_line=line, name="varip",
                                 expectation={"diagnostic": "wrong_type"},
                                 control=original("platform/intrabar/permitted-reference-elements.pine").decode())
                rows.append({"id": key, "path": name, "source_id": source_id, "sha256": item["sha256"],
                             "tradingview_status": "pending_reference"})
                plan.append(probe)
    if len(rows) != 95 or len({row["id"] for row in rows}) != 95 or len(parameters["observations"]) != 80:
        raise ValueError("Expected the original 95 scripts and 80 binding review entries")
    write_json(destination / "plan.json", {"schema": 3, "probes": plan})
    write_json(destination / "source.json", {"baseline_zip_sha256": hash_file(archive_path), "scripts": rows,
                                              "observations": parameters["observations"]})


def ta_declarations(official, manifest):
    by_api = defaultdict(list)
    for row in official:
        if row["namespace"] == "ta":
            suffix = "()" if row["kind"] == "function" else ""
            by_api[row["api"] + suffix].append(row)
    if len(by_api) != 69 or set(by_api) != {item["api"] for item in manifest["probes"]}:
        raise ValueError("TA declarations do not match the pinned inventory")
    rows = []
    for item in manifest["probes"]:
        api = item["api"]
        variants = item["variants"]
        if sorted(column for columns in variants.values() for column in columns) != list(range(len(item["outputs"]))):
            raise ValueError(f"Missing or duplicate reference columns for {api}")
        definitions = by_api[api]
        seen = set()
        for row in definitions:
            signature = row["signature"]
            if len(definitions) == 1:
                selector = "single"
            elif any(key.startswith("result:") for key in variants):
                selector = "result:" + signature.rpartition("→")[2].strip().split()[-1]
            else:
                params = re.search(r"\(([^()]*)\)", signature)
                if params is None:
                    raise ValueError(f"Cannot parse {signature}")
                selector = "arity:" + str(len(params[1].split(",")) if params[1] else 0)
            if selector not in variants or selector in seen:
                raise ValueError(f"Missing or duplicate reference for {row['overload_id']}")
            seen.add(selector)
            columns = variants[selector]
            rows.append({"overload_id": row["overload_id"], "api": api, "signature": signature,
                         "selector": selector, "columns": " ".join(str(item["output_offset"] + column) for column in columns),
                         "expressions": " | ".join(item["outputs"][column] for column in columns)})
        if seen != variants.keys():
            raise ValueError(f"Unmatched local reference fixture for {api}")
    if len(rows) != 84 or len({row["overload_id"] for row in rows}) != 84:
        raise ValueError("Expected 84 stable TA declaration IDs")
    return rows


def summarize(coverage, audit, golden, platform, observed, destination):
    destination.mkdir(parents=True, exist_ok=True)
    receipt = read_json(audit / "manifest.json")
    tests = receipt["test_cases"]
    test_names = {
        "historical": "everyNativeNameMatchesTheIndependentReference",
        "ties_zero_volume": "everyDeclarationMatchesWithTiesAndZeroVolumeWithoutMissingSources",
        "higher_timeframe": "everyNativeNameMatchesInAHigherTimeframeRequest",
        "intrabar_and_commit": "everyNativeNameRollsBackOpenUpdatesAndCommitsTheClose",
    }
    test_status = {field: tests.get(f"com.unitrading.chart.pine.PineTaConformanceTest#{test}", "not_run")
                   for field, test in test_names.items()}
    slots = ta_declarations(read_rows(coverage / "overloads.csv"), read_json(golden / "manifest.json"))
    ta_platform = read_json(audit / "jvm/tradingview.json")["ta"]
    platform_status = "pending_reference" if ta_platform["availability"] == "no_reference" else "see_imported_csv_receipt"
    # API-level platform evidence is kept in the standard matrix. The local
    # manifest alone cannot certify any of the platform overloads.
    write_rows(destination / "phase3d-ta-declarations.csv", [
        {**row, **test_status, "tradingview_status": platform_status}
        for row in slots
    ])

    original = read_json(platform / "source.json")
    audit_run = read_json(observed / "run.json")
    if audit_run["plan_sha256"] != hash_file(platform / "plan.json"):
        raise ValueError("The platform smoke receipt does not match the restored plan")
    results = {item["id"]: item for item in read_json(observed / "probes.json")}
    if results.keys() != {row["id"] for row in original["scripts"]}:
        raise ValueError("The platform smoke receipt does not contain all original scripts")
    rows = []
    for source in original["scripts"]:
        result = results[source["id"]]
        rows.append({**source, **{f"local_{key}": result.get(key, "") for key in
                                  ("status", "compile", "execute", "behavior", "category", "detail")}})
    write_rows(destination / "phase3d-platform-scripts.csv", rows)
    by_case = {(row["classification"], row["overload_id"], row["case_id"]): row for row in original["observations"]}
    binds = []
    for row in read_rows(coverage / "phase3c-final-binding-review.csv"):
        case = by_case[(row["classification"], row["overload_id"], row["case_id"])]
        test = results.get(f"parameters/{case['test_script']}", {})
        control = results[f"parameters/{case['control_script']}"]
        binds.append({**row, "local_recheck": test.get("category", "no_separate_probe"),
                      "local_recheck_diagnostic": test.get("detail", ""), "explicit_control_recheck": control["category"]})
    if len(binds) != 80:
        raise ValueError("Baseline binding review scope changed")
    write_rows(destination / "phase3d-binding-trace.csv", binds)
    write_json(destination / "phase3d-evidence-summary.json", {
        "tested_source": receipt["identity"]["tested_commit"],
        "ta_declarations": len(slots), "ta_jvm_status": test_status,
        "platform_script_results": dict(Counter(row["local_category"] for row in rows)),
        "tradingview_ta": ta_platform,
    })


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare-platform")
    for name in ("baseline_evidence", "destination"):
        prepare.add_argument(name, type=Path)
    summary = commands.add_parser("summarize")
    for name in ("coverage", "audit", "golden", "platform", "observed", "destination"):
        summary.add_argument(name, type=Path)
    args = parser.parse_args()
    if args.command == "prepare-platform":
        prepare_platform(args.baseline_evidence, args.destination)
    else:
        summarize(args.coverage, args.audit, args.golden, args.platform, args.observed, args.destination)


if __name__ == "__main__":
    main()
