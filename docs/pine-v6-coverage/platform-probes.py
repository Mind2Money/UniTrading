"""Generate independent Pine v6 Editor probes for unresolved Phase 3C bindings."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
from pathlib import Path


TABLE_ARGUMENTS = {
    "bgcolor": "color.blue",
    "height": "18",
    "text": '"AFTER"',
    "text_color": "color.red",
    "text_halign": "text.align_left",
    "text_valign": "text.align_top",
    "tooltip": '"AFTER TOOLTIP"',
    "width": "25",
}
DEFAULT_ARGUMENTS = {
    "id": "a", "table_id": "a", "index": "1", "value": "77.0",
    "index_from": "1", "index_to": "2", "column": "0", "row": "0",
    "plot1": "a", "plot2": "b", "hline1": "a", "hline2": "b",
    "top_value": "65.0", "bottom_value": "35.0", "top_color": "color.lime",
    "bottom_color": "color.fuchsia", "color": "color.new(color.blue, 50)",
    "title": '"Binding output"', "display": "display.all", "fillgaps": "false",
    "editable": "true", "show_last": "100", "timeframe": '"60"', **TABLE_ARGUMENTS,
}
TABLE_SETUP = """var table a = table.new(position.top_right, 2, 1, border_width=1)
if barstate.islast
    table.cell(a, 0, 0, "BEFORE", width=12, height=10, bgcolor=color.orange, text_color=color.black, text_halign=text.align_right, text_valign=text.align_bottom, tooltip="BEFORE TOOLTIP")
    table.cell(a, 1, 0, "CONTROL", width=12, height=10, bgcolor=color.gray, text_color=color.white)
"""


def render(case: dict, signature: dict) -> str:
    api = case["name"]
    mode = case["mode"]
    method = case["kind"] == "method"
    args = [DEFAULT_ARGUMENTS[arg] for arg in case["arguments"]]
    if mode.endswith("_named") or mode.startswith("omit_"):
        args = [f"{key}={value}" for key, value in zip(case["arguments"], args)]
    name = "a." + api.split(".")[1] if method else api
    invocation = f"{name}({', '.join(args)})"
    if api.startswith("table."):
        body = TABLE_SETUP + f"    {invocation}\nplot(close, display=display.none)"
    elif api == "array.insert":
        body = (
            f"a = array.from(11.0, 22.0, 33.0)\n{invocation}\n"
            'if barstate.islastconfirmedhistory\n    log.info("Array after insert: {0}", str.tostring(a))\n'
            'plot(array.size(a), "Array size")'
        )
    elif api == "array.slice":
        body = (
            f"a = array.from(11.0, 22.0, 33.0)\nsliced = {invocation}\n"
            "if sliced.size() > 0\n    sliced.set(0, 99.0)\n"
            'if barstate.islastconfirmedhistory\n    log.info("Original: {0} | View: {1}", str.tostring(a), str.tostring(sliced))\n'
            'plot(sliced.size(), "View size")'
        )
    elif api == "fill":
        if "hline1" in signature["signature"]:
            setup = "a = hline(45)\nb = hline(55)"
        else:
            setup = "center = 50.0 + 5.0 * math.sin(bar_index * 0.35)\na = plot(center + 4.0)\nb = plot(center - 4.0)"
        body = f"{setup}\n{invocation}"
    elif api == "timeframe.change":
        body = (
            f"changed = {invocation}\n"
            'plot(changed ? 1 : 0, "Tested period transition")\n'
            'plot(timeframe.change(timeframe.period) ? 0.75 : 0, "Explicit chart period")\n'
            'plot(timeframe.change("60") ? 0.5 : 0, "Explicit 60 minutes")'
        )
    else:
        raise ValueError(f"Missing fixture for {api}")
    title = api + " " + case["kind"] + " " + mode
    return f'//@version=6\nindicator("{title}", overlay=false)\n// {case["id"]}\n{body}\n'


def load_csv(directory: Path, name: str) -> list[dict]:
    with (directory / name).open(encoding="utf-8-sig", newline="") as source:
        return list(csv.DictReader(source))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("coverage", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    root = args.coverage
    report = json.loads((root / "plan.json").read_text(encoding="utf-8"))
    planned = {probe["id"]: probe for probe in report["probes"]}
    controls = {probe["overload_id"]: probe for probe in planned.values()
                if probe["intent"] == "positive" and probe["mode"] == "all_named"}
    signatures = {item["overload_id"]: item for item in load_csv(root, "overloads.csv")}
    divergences = [row for row in load_csv(root, "differences.csv")
                   if row["classification"] in {"binding_shape_gap", "needs_review"}]
    args.output.mkdir(parents=True, exist_ok=True)
    emitted = {}

    def emit(case: dict) -> str:
        identity = case["id"]
        if identity not in emitted:
            overload = signatures[case["overload_id"]]
            leaf = f'{case["name"].replace(".", "-")}-{case["kind"]}-{case["overload_id"].split("/")[-1][:9]}-{case["mode"]}.pine'
            body = render(case, overload).encode()
            path = args.output / leaf
            path.write_bytes(body)
            emitted[identity] = (leaf, hashlib.sha256(body).hexdigest())
        return emitted[identity][0]

    manifest = []
    for row in divergences:
        overload = row["overload_id"]
        control = emit(controls[overload])
        probe = row["case_id"]
        manifest.append({
            **{k: row[k] for k in ("classification", "api", "kind", "overload_id", "case_id")},
            "test_script": emit(planned[probe]) if probe else "",
            "control_script": control,
            "tradingview_status": "pending",
        })

    empty_period = {
        "id": "manual/timeframe.change/explicit-empty", "name": "timeframe.change",
        "kind": "function", "mode": "explicit_empty", "arguments": [],
    }
    declared_timeframe = next(signature for signature in signatures.values() if signature["api"] == "timeframe.change")
    empty_period_text = render(empty_period, declared_timeframe).replace(
        'changed = timeframe.change()', 'changed = timeframe.change("")', 1
    ).encode()
    leaf = "timeframe-change-explicit-empty.pine"
    (args.output / leaf).write_bytes(empty_period_text)
    emitted[empty_period["id"]] = (leaf, hashlib.sha256(empty_period_text).hexdigest())

    payload = {
        "observations": manifest,
        "source_files": [
            {"probe_id": identity, "file": path, "sha256": checksum}
            for identity, (path, checksum) in sorted(emitted.items())
        ],
    }
    (args.output / "manifest.json").write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f'{len(divergences)} linked differences and {len(emitted)} standalone Pine scripts')


if __name__ == "__main__":
    main()
