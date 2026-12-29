"""Run the audit with fresh evidence and reject receipts from different inputs."""

from collections import Counter
from datetime import datetime, timezone
from hashlib import sha256
from pathlib import Path
import json
import os
import re
import shlex
import subprocess
import unittest
from xml.etree import ElementTree

from .probes import make_plan
from .registry import canonical, fingerprint


SCHEMA = 3
DOC_DIR = "docs/pine-v6-coverage/"
REFERENCE_PATH = DOC_DIR + "reference.json"
MATH_PATH = "composeApp/src/desktopTest/resources/pine-v6/math-tradingview-v6.txt"
RUN_FILES = ("plan.json", "jvm/run.json", "jvm/registry.json", "jvm/probes.json", "jvm/tradingview.json")
TEST_FILTERS = ("*Pine*", "com.unitrading.ui.IndicatorPickerUiTest", "com.unitrading.app.IndicatorSettingsTest")


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, value):
    Path(path).write_bytes(canonical(value) + b"\n")


def hash_file(path):
    return sha256(Path(path).read_bytes()).hexdigest()


def git(root, *args):
    return subprocess.check_output(("git", *args), cwd=root)


def source_identity(root):
    """Hash tracked inputs at a clean revision. Generated coverage outputs can differ."""
    revision = git(root, "rev-parse", "HEAD").decode().strip()
    # Record each stage independently, so a changed probe or test invalidates the old result.
    parts = {"source": [], "tests": [], "tools": []}
    tracked = git(root, "ls-tree", "-r", "-z", revision)
    for item in tracked.split(b"\0"):
        if not item:
            continue
        header, path = item.decode("utf-8").split("\t", 1)
        if path.startswith(DOC_DIR):
            continue
        if path.startswith("scripts/pine_coverage/") or path in {"scripts/pine-v6-coverage.py", "scripts/extract-pine-v6-reference.mjs"}:
            part = "tools"
        elif re.search(r"/src/[^/]+Test/", path) or path == "scripts/test_pine_coverage.py":
            part = "tests"
        else:
            part = "source"
        parts[part].append((path, header))
    dirty = subprocess.run(("git", "status", "--porcelain", "--untracked-files=all", "--", ".",
                            ":(exclude)docs/pine-v6-coverage/*", ":(exclude,glob)**/__pycache__/**"),
                           cwd=root, check=True, text=True, capture_output=True).stdout
    dirty_reference = git(root, "status", "--porcelain", "--", REFERENCE_PATH)
    if dirty or dirty_reference:
        raise ValueError("Commit the audited source, test, and reference inputs before recording evidence.")
    return {
        "tested_commit": revision,
        **{f"{part}_sha256": fingerprint(sorted(rows)) for part, rows in parts.items()},
        "reference_sha256": hash_file(root / REFERENCE_PATH),
    }


def capture_inputs(root):
    paths = [Path(path.strip()) for path in os.environ.get("UNITRADING_TA_TRADINGVIEW_LOG", "").split(os.pathsep) if path.strip()]
    archive_name = os.environ.get("UNITRADING_PINE_CME_ARCHIVE", "").strip()
    archive = root / archive_name if archive_name else None
    return {
        "math_sha256": hash_file(root / MATH_PATH) if (root / MATH_PATH).is_file() else None,
        "ta": [
            {"sha256": hash_file(path if path.is_absolute() else root / path)}
            if (path if path.is_absolute() else root / path).is_file() else {"availability": "unreadable"}
            for path in paths
        ],
        "ta_chart_minutes": os.environ.get("UNITRADING_TA_CHART_MINUTES", "1440"),
        "cme_archive": {"sha256": hash_file(archive)} if archive is not None and archive.is_file()
        else {"availability": "unreadable" if archive is not None else "no_reference"},
    }


def create_plan(root, reference=None):
    snapshot = reference or read_json(root / REFERENCE_PATH)
    return {"schema": SCHEMA, "identity": source_identity(root), "external_fixture": "synthetic-v1",
            "probes": make_plan(snapshot["entries"])}


def read_junit(directory):
    case_statuses = {}
    totals = Counter()
    artifacts = {}
    for report in sorted(directory.glob("TEST-*.xml")):
        for test in ElementTree.parse(report).getroot().iter("testcase"):
            base = test.attrib["name"].split("[", 1)[0].removesuffix("()")
            key = f"{test.attrib['classname']}#{base}"
            status = ("failed" if test.find("failure") is not None or test.find("error") is not None
                      else "skipped" if test.find("skipped") is not None else "passed")
            totals[status] += 1
            case_statuses.setdefault(key, set()).add(status)
        artifacts[f"junit/{report.name}"] = hash_file(report)
    if not totals:
        raise ValueError("No fresh JUnit test cases. The audit cannot certify a regression run.")
    statuses = {key: (next(iter(values)) if len(values) == 1 else "mixed") for key, values in case_statuses.items()}
    return statuses, {status: totals[status] for status in ("passed", "failed", "skipped")}, artifacts


def validate_results(plan, observed):
    expected = {row["id"] for row in plan["probes"]}
    by_id = {row["id"]: row for row in observed}
    if len(expected) != len(plan["probes"]) or len(by_id) != len(observed) or expected != set(by_id):
        raise ValueError("Probe results do not match the unique case IDs in the current plan.")
    for row in by_id.values():
        if row.get("status") not in {"passed", "failed", "skipped"}:
            raise ValueError(f"Invalid result status for {row['id']}")
    return by_id


def assert_same_inputs(expected, current):
    # A later report-only commit is allowed to carry results from its exact audited inputs.
    keys = ("source_sha256", "tests_sha256", "tools_sha256", "reference_sha256")
    different = [key for key in keys if not expected.get(key) or expected.get(key) != current.get(key)]
    if different:
        raise ValueError("Stale evidence for " + ", ".join(different))


def collect(root, destination, gradle, reference=None):
    plan = create_plan(root, reference)
    destination.mkdir(parents=True, exist_ok=False)
    (destination / "junit").mkdir()
    write_json(destination / "plan.json", plan)
    inputs = capture_inputs(root)
    suite = unittest.defaultTestLoader.discover(str(root / "scripts"), pattern="test_pine_coverage.py")
    self_tests = unittest.TextTestRunner(verbosity=2).run(suite)
    self_failed = len(self_tests.failures) + len(self_tests.errors)
    if not self_tests.wasSuccessful() or not self_tests.testsRun:
        raise ValueError("Audit tool self-tests did not pass.")
    own_tests = {"passed": self_tests.testsRun - self_failed - len(self_tests.skipped),
                 "failed": self_failed, "skipped": len(self_tests.skipped)}
    gradle_cmd = shlex.split(gradle) if gradle else [str(root / ("gradlew.bat" if os.name == "nt" else "gradlew"))]
    gradle_cmd += [f"-PpineAuditJunitDir={destination / 'junit'}", ":composeApp:desktopTest"]
    for selector in TEST_FILTERS:
        gradle_cmd += ["--tests", selector]
    probe_args = " ".join(f'"{path.as_posix()}"' for path in (destination / "plan.json", destination / "jvm"))
    gradle_cmd += ["--rerun", ":composeApp:pineV6Coverage", f"--args={probe_args}", "--continue"]
    started = datetime.now(timezone.utc).isoformat(timespec="seconds")
    status = subprocess.run(gradle_cmd, cwd=root, check=False).returncode
    current = source_identity(root)
    if plan["identity"] != current or inputs != capture_inputs(root):
        raise ValueError("The audited revision or reference input changed during Gradle execution.")
    case_statuses, tests, junit_files = read_junit(destination / "junit")
    run = read_json(destination / "jvm/run.json")
    if run["plan_sha256"] != hash_file(destination / "plan.json"):
        raise ValueError("The JVM executed a different probe plan.")
    probes = validate_results(plan, read_json(destination / "jvm/probes.json"))
    fixtures = read_json(destination / "jvm/tradingview.json")
    validate_references(inputs, fixtures)
    receipt = {
        "schema": SCHEMA, "identity": current, "started_utc": started,
        "environment": run["environment"], "fixtures": {"synthetic_sha256": run["fixture_sha256"], **inputs},
        "tests": tests, "test_cases": case_statuses, "test_filters": TEST_FILTERS,
        "audit_tests": own_tests,
        "probes": dict(Counter(row["status"] for row in probes.values())), "gradle_exit_code": status,
        "artifacts": {**{name: hash_file(destination / name) for name in RUN_FILES}, **junit_files},
    }
    write_json(destination / "manifest.json", receipt)
    print(f"Captured {len(probes)} probes and {sum(tests.values())} JVM tests in {destination}")
    return status


def validate_references(inputs, reference_results):
    math = reference_results["math"]
    if math.get("sha256") != inputs["math_sha256"]:
        raise ValueError("Math Golden fixture does not match its repository bytes.")
    ta = reference_results["ta"]
    if len(inputs["ta"]) != len(ta["captures"]):
        raise ValueError("Missing TradingView capture results.")
    for expected, observed in zip(inputs["ta"], ta["captures"], strict=True):
        if expected.get("sha256") != observed.get("sha256") or (
                observed["status"] == "passed" and not observed.get("sha256")):
            raise ValueError("TradingView capture hash does not match the comparison input.")


def validate_artifacts(directory, sealed, junit_files):
    if set(sealed) != set(RUN_FILES) | junit_files.keys():
        raise ValueError("Evidence manifest does not enumerate its complete artifact set.")
    for name, digest in sealed.items():
        path = directory / name
        actual = junit_files.get(name) if name in junit_files else hash_file(path) if path.is_file() else None
        if actual is None or actual != digest:
            raise ValueError(f"Evidence file changed or is missing: {name}")


def load_evidence(root, directory):
    receipt = read_json(directory / "manifest.json")
    if receipt.get("schema") != SCHEMA:
        raise ValueError("Unsupported evidence schema. Run the current audit.")
    assert_same_inputs(receipt["identity"], source_identity(root))
    cases, tests, junit_files = read_junit(directory / "junit")
    validate_artifacts(directory, receipt["artifacts"], junit_files)
    plan = read_json(directory / "plan.json")
    run = read_json(directory / "jvm/run.json")
    if plan["identity"] != receipt["identity"] or run["plan_sha256"] != hash_file(directory / "plan.json"):
        raise ValueError("Evidence and probe-plan identities disagree.")
    if cases != receipt["test_cases"] or tests != receipt["tests"]:
        raise ValueError("Recorded regression outcomes differ from their JUnit evidence.")
    probes = validate_results(plan, read_json(directory / "jvm/probes.json"))
    captures = read_json(directory / "jvm/tradingview.json")
    validate_references(receipt["fixtures"], captures)
    return receipt, plan, read_json(directory / "jvm/registry.json"), probes, captures
