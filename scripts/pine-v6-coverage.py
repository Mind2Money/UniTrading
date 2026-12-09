#!/usr/bin/env python3
"""Build reproducible Pine probes and combine observed results with the pinned reference."""
import argparse
import csv
import json
import re
from collections import Counter, defaultdict
from pathlib import Path
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[1]
REFERENCE = ROOT / "docs/pine-v6-coverage/reference.json"
CALLABLE = {"function", "constructor", "method"}
AUDITED_NAMESPACES = {"request", "footprint", "volume_row", "syminfo", "session"}
SCRIPT = '//@version=6\nindicator("Local API probe")\n'

SYNTAX = {
    "and": "value = true and false", "or": "value = false or true", "not": "value = not false",
    "if": "value = if close > open\n    1\nelse\n    0", "else": "value = if false\n    1\nelse\n    2",
    "switch": "value = switch\n    close > open => 1\n    => 0",
    "for": "for i = 0 to 2\n    x = i + 1", "to": "for i = 0 to 2\n    x = i + 1",
    "by": "for i = 0 to 4 by 2\n    x = i + 1", "while": "int i = 0\nwhile i < 2\n    i += 1",
    "for...in": "for x in array.from(1, 2)\n    y = x + 1", "in": "for x in array.from(1, 2)\n    y = x + 1",
    "break": "for i = 0 to 2\n    break", "continue": "for i = 0 to 2\n    continue",
    "var": "var int x = 0\nx += 1", "varip": "varip int x = 0\nx += 1",
    "enum": "enum Mode\n    first\nvalue = Mode.first",
    "type": "type Sample\n    int value = 1\na = Sample.new()",
    "method": "method twice(int self) => self * 2\nint sample = 2\nx = sample.twice()",
}
FIXTURES = {
    "array": "a = array.from(1.0, 2.0, 3.0)",
    "map": 'a = map.new<string, float>()\na.put("key", 1.0)',
    "matrix": "a = matrix.new<float>(2, 2, 0.0)\na.set(0, 0, 1.0)\na.set(1, 1, 2.0)",
    "line": "a = line.new(0, 500, 10, 501)",
    "label": 'a = label.new(0, close, "sample")',
    "box": "a = box.new(0, 555, 10, 545)",
    "table": 'var a = table.new(position.top_left, 2, 2)\ntable.cell(a, 0, 0, "Sample")',
    "linefill": "l1 = line.new(0, 549, 10, 550)\nl2 = line.new(0, 551, 10, 552)\na = linefill.new(l1, l2, color.red)",
    "chart.point": "a = chart.point.from_index(bar_index, close)",
    "polyline": "points = array.from(chart.point.from_index(0, 550), chart.point.from_index(1, 552))\na = polyline.new(points)",
    "footprint": "a = request.footprint(1)",
    "volume_row": "fp = request.footprint(1)\na = fp.poc()",
}
VALUES = {
    "symbol": "syminfo.tickerid", "tickerid": "syminfo.tickerid", "ticker": '"MESZ6"', "prefix": '"CME_MINI"',
    "from_tickerid": "syminfo.tickerid", "timeframe": '"15"', "timeframes": '""', "session": '"0930-1600"',
    "title": '"Sample"', "shorttitle": '"S"', "group": '"G"', "inline": '"A"', "tooltip": '"Sample"',
    "text": '"Sample"', "char": '"A"', "source": "close", "source1": "close", "source2": "open",
    "string": '"Alpha:Beta:"', "separator": '":"', "regex": '"[A-Z]+"', "target": '"A"', "replacement": '"x"',
    "message": '"Sample"', "formatString": '"Sample {0}"', "format": "format.price", "timezone": '"UTC"',
    "order": "order.ascending", "location": "location.abovebar", "xloc": "xloc.bar_index", "yloc": "yloc.price",
    "display": "display.all", "position": "position.top_left", "extend": "extend.none",
    "text_halign": "text.align_center", "text_valign": "text.align_center",
    "text_font_family": "font.family_default", "text_formatting": "text.format_none", "text_size": "size.small",
    "textalign": "text.align_center", "line_style": "line.style_solid", "border_style": "line.style_solid",
    "high": "high", "low": "low", "open": "open", "close": "close", "time": "time",
    "expression": "close", "precision": "2", "offset": "0", "show_last": "10", "length": "3", "width": "1",
    "column": "0", "row": "0", "index": "0", "start": "0", "end": "1",
    "index_from": "0", "index_to": "2", "id": "a", "table_id": "a", "id1": "a",
    "gaps": "barmerge.gaps_off", "lookahead": "barmerge.lookahead_off", "currency": '"USD"',
}
SPECIAL = {
    "str.match": {"source": '"ABC:123"'},
    "str.split": {"source": '"A:B"', "string": '"A:B"'},
    "str.format_time": {"format": '"HH:mm"'},
    "str.substring": {"begin_pos": "1", "end_pos": "3"},
    "str.tostring": {"format": 'format.mintick'},
    "str.tonumber": {"string": '"42.5"'},
    "timestamp": {"dateString": '"1 Dec 2026 09:00 -0600"', "year": "2026", "month": "12", "day": "1"},
    "input.time": {"defval": 'timestamp("2026-12-01T15:00:00Z")'},
    "input.price": {"defval": "5500.25"},
    "input.session": {"defval": '"0930-1600"'},
    "input.timeframe": {"defval": '"5"', "options": '["5", "15"]'},
    "input.color": {"defval": "color.red"},
    "input.source": {"defval": "close"},
    "ticker.new": {"session": "session.regular", "adjustment": "adjustment.none"},
    "ticker.modify": {"session": "session.extended", "adjustment": "adjustment.none"},
    "fill": {"plot1": "a", "plot2": "b", "hline1": "a", "hline2": "b"},
    "request.security_lower_tf": {"timeframe": '"1"'},
    "ta.pivot_point_levels": {"type": '"Traditional"', "anchor": "barstate.isfirst"},
    "plotarrow": {"series": "close - open", "minheight": "5", "maxheight": "40"},
    "plotshape": {"style": "shape.triangleup"},
    "plot": {"style": "plot.style_line", "linestyle": "plot.linestyle_solid"},
    "hline": {"linestyle": "hline.style_solid"},
    "matrix.reshape": {"rows": "4", "columns": "1"},
    "request.footprint": {"ticks_per_row": "4", "va_percent": "70", "imbalance_percent": "300"},
    "footprint.get_row_by_price": {"price": "close"},
}
STRING_OVERLOADS = {"str.match", "ticker.new", "ticker.modify", "ticker.inherit", "ticker.standard"}
PARTIAL = {
    "str.match": "Engine regex dialect and work bounds are local. TradingView regex edge cases remain unverified.",
    "plotbar": "OHLC rendering and drawing visibility work. Full TradingView style editor and Data Window parity are unverified.",
    "plotarrow": "Relative scaling uses the available bar series. Pixel-level TradingView normalization and style editing are unverified.",
    "input.time": "Chart picking and editable timestamps work. Complex active expressions and TradingView-specific point management are limited.",
    "input.price": "Chart picking and floating-point overrides work. Complex active expressions and TradingView-specific point management are limited.",
    "ticker.new": "Supported broker sessions for known futures. Corporate actions, daily settlement toggles and continuous adjustments depend on data.",
    "ticker.standard": "Strips UniTrading ticker modifiers. Non-standard TradingView chart data is outside this engine.",
    "ticker.inherit": "Preserves supported session and pricing modifiers. No non-standard chart feed or cross-currency conversion.",
    "ticker.modify": "Selects real supported broker sessions. Unavailable adjustment and daily settlement series are rejected.",
    "request.security": "Supported timeframes, instruments and broker histories only. Currency conversion and unsupported target data are rejected.",
    "request.security_lower_tf": "Requires lower-period data and supported instrument contexts. Currency conversion is unavailable.",
    "request.footprint": "Real live trades when coverage permits, lower-period reconstruction otherwise. Historical TradingView footprint parity is unverified.",
    "session.ispremarket": "CME futures model. This flag returns false, without equity premarket session data.",
    "session.ispostmarket": "CME futures model. This flag returns false, without equity postmarket session data.",
    "session.islastbar": "Requires a bar that reaches the known session end. Calendar and missing-last-bar behavior depend on the feed.",
    "session.islastbar_regular": "Requires a bar that reaches the known regular session end. Holidays and shortened sessions depend on the feed.",
    "syminfo.mincontract": "Uses broker futures specifications when available. Unknown product metadata returns na.",
    "syminfo.pointvalue": "Uses broker futures specifications when available. Unknown product metadata returns na.",
    "syminfo.prefix": "Uses the broker exchange and configured futures catalog.",
    "syminfo.tickerid": "Uses the active UniTrading broker symbol, without all TradingView feed modifiers.",
    "syminfo.main_tickerid": "Uses the original UniTrading chart symbol, without all TradingView feed modifiers.",
    "syminfo.timezone": "Exchange zone is available for recognized contracts. Other products depend on mapped metadata.",
    "syminfo.session": "CME regular and us_regular mapped. Other exchange-specific sessions depend on the feed.",
    "ask": "Requires a TradingView 1T chart, which is unavailable here.",
    "bid": "Requires a TradingView 1T chart, which is unavailable here.",
    "alert": "The local runtime validates the call and has no alert dispatcher.",
}
UNAVAILABLE = {
    "request.earnings": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.dividends": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.splits": "Registered signature. Runtime rejects it because brokers do not supply the data.",
    "request.currency_rate": "No foreign-exchange conversion feed.",
    "request.economic": "No economic data feed.",
    "request.financial": "No financial statements feed.",
    "request.quandl": "No Nasdaq Data Link feed.",
    "request.seed": "No Pine Seeds data feed.",
}


def read_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def namespace(name):
    if name.startswith("chart.point."):
        return "chart.point"
    return name.split(".", 1)[0] if "." in name and "..." not in name else "(global)"


def sample_type(types, param, name):
    kinds = " ".join(types)
    if "footprint" in kinds:
        return "a" if name.startswith("footprint.") else None
    if "volume_row" in kinds:
        return "a" if name.startswith("volume_row.") else None
    if "array" in kinds:
        if "chart.point" in kinds:
            return "array.from(chart.point.from_index(0, close), chart.point.from_index(1, open))"
        if "string" in kinds:
            return 'array.from("A", "B")'
        if "bool" in kinds:
            return "array.from(true, false)"
        if "array<float>" in kinds:
            return "array.from(1.0, 2.0)"
        return "array.from(1, 2)"
    if "chart.point" in kinds:
        return "chart.point.from_index(1, close)"
    if "map" in kinds:
        return "a" if name.startswith("map.") else None
    if "matrix" in kinds:
        return "a" if name.startswith("matrix.") else None
    if "backadjustment" in kinds:
        return "backadjustment.inherit"
    if "settlement" in kinds:
        return "settlement_as_close.inherit"
    if "plot_display" in kinds:
        return "display.all"
    if "text_format" in kinds:
        return "text.format_none"
    if "bool" in kinds:
        return "close > open" if "series bool" in kinds else "true"
    if "color" in kinds:
        return "color.red"
    if "string" in kinds:
        return '"Sample"'
    if "int" in kinds or "float" in kinds:
        return "1"
    return None


def sample_value(name, parameter):
    role = parameter["name"]
    types = parameter.get("allowed") or [parameter.get("type", "")]
    description = " ".join(types)
    if role in SPECIAL.get(name, {}):
        return SPECIAL[name][role]
    if role == "source" and name.startswith("str."):
        return '"Alpha:Beta:"'
    if role == "style" and name.startswith(("line.", "box.")):
        return "line.style_solid"
    if role == "style" and name.startswith("label."):
        return "label.style_label_up"
    if role == "initial_value" and ("<type>" in name or name == "matrix.new"):
        return "1.0"
    if role == "defval":
        return sample_type(types, role, name)
    if role == "options":
        if name.endswith(".int"):
            return "[1, 2]"
        if name.endswith(".float"):
            return "[1.0, 2.0]"
        if name.endswith(".string"):
            return '["Sample", "Other"]'
        return None
    if role == "series" and "bool" not in description:
        return "close"
    if role == "key":
        return '"key"'
    if role == "id2":
        return "a"
    if role == "price" and not name.startswith("hline"):
        return "close"
    if role == "size" and "string" in description:
        return "size.small"
    if role in VALUES:
        return VALUES[role]
    if role == "var":
        return "close"
    return sample_type(types, role, name)


def call_probe(entry, declaration, full):
    kind, name = entry["kind"], entry["name"]
    if name in {"library", "strategy"} or name.startswith("strategy."):
        return None
    family = namespace(name)
    prefix = ""
    if family in FIXTURES and (kind == "method" or kind == "function" or name == "chart.point.copy"):
        prefix = FIXTURES[family] + "\n"
    if family == "array" and name in {"array.every", "array.some"}:
        prefix = "a = array.from(true, false)\n"
    if name == "fill":
        levels = any(arg["name"] == "hline1" for arg in declaration.get("parameters", []))
        prefix = "a = hline(1)\nb = hline(2)\n" if levels else "a = plot(close)\nb = plot(open)\n"
    if kind == "method":
        if family not in FIXTURES:
            return None
        name_to_call = "a." + name.rsplit(".", 1)[-1]
    else:
        name_to_call = name.replace("<type,type>", "<string,float>").replace("<type>", "<float>")
    if name == "map.put_all":
        prefix += 'other = map.new<string, float>()\nother.put("next", 2.0)\n'
    arguments = []
    selected = [p for p in declaration.get("parameters", []) if p["required"] or full]
    if any("..." in p["name"] for p in selected):
        if name == "array.from":
            arguments = ["1", "2"]
        elif name in {"math.min", "math.max", "math.avg"}:
            arguments = ["1", "2"]
        elif name.startswith("log.") or name == "str.format":
            arguments = ['"Sample {0}"', "close"]
        else:
            return None
    else:
        for param in selected:
            role = param["name"]
            if not re.fullmatch(r"[a-zA-Z_][a-zA-Z_0-9]*", role):
                return None
            sample = "other" if name == "map.put_all" and role == "id2" else sample_value(name, param)
            if sample is None:
                return None
            if name in STRING_OVERLOADS and param["type"] == "series string":
                sample = f'(bar_index % 2 == 0 ? {sample} : {sample})'
            arguments.append(f"{role}={sample}")
    call = f"{name_to_call}({', '.join(arguments)})"
    if name == "indicator":
        return f"//@version=6\n{call}\nplot(close)\n"
    if name in STRING_OVERLOADS:
        qualifier = "series" if "series string" in declaration.get("returns", []) else "simple"
        if qualifier == "series" and not any("bar_index" in argument for argument in arguments):
            return None
        call = f"{qualifier} string probe = {call}"
    if name == "table.new":
        call = f"var t = {call}"
    if name in {"input.time", "input.price"}:
        call = f"{'int' if name == 'input.time' else 'float'} anchor = {call}"
    return SCRIPT + prefix + call + "\nplot(0)\n"


def syntax_probe(entry):
    kind, name = entry["kind"], entry["name"]
    if kind in {"constant", "variable"}:
        return f"sample = {name}" if name != "na" else "float sample = na"
    if kind == "field":
        return "point = chart.point.from_index(bar_index, close)\nsample = point." + name.rsplit(".", 1)[-1]
    if kind == "type":
        if name in {"const", "simple", "series"}:
            return f"{name} int sample = 1"
        type_name = {"array": "array<float>", "matrix": "matrix<float>", "map": "map<string,float>"}.get(name, name)
        value = {"int": "1", "float": "1.0", "bool": "false", "string": '""', "color": "color.red"}.get(name, "na")
        return f"{type_name} sample = {value}"
    if kind == "keyword":
        return SYNTAX.get(name)
    if kind == "operator":
        if name in ("+", "-", "*", "/", "%", "==", "!=", "<", "<=", ">", ">="):
            return f"value = 3 {name} 2"
        if name in (":=", "+=", "-=", "*=", "/=", "%="):
            return f"float value = 3\nvalue {name} 2"
        return {"[]": "sample = close[1]", "=": "sample = 1", "=>": "f() => 1\nsample = f()", "?:": "value = close > open ? 1 : 2"}.get(name)
    if name == "@version=":
        return "sample = 1"
    return None


def make_plan(entries):
    plan = []
    for entry in entries:
        name, kind = entry["name"], entry["kind"]
        if kind not in CALLABLE:
            snippet = syntax_probe(entry)
            sources = [(0, "syntax", SCRIPT + snippet + "\nplot(0)\n")] if snippet else []
        else:
            sources = []
            for number, declaration in enumerate(entry["declarations"]):
                minimal = call_probe(entry, declaration, False)
                full = call_probe(entry, declaration, True)
                if minimal:
                    sources.append((number, "required", minimal))
                if full and full != minimal:
                    sources.append((number, "named", full))
        for number, variant, source in sources:
            plan.append({"id": f"{kind}/{name}/{number}/{variant}", "kind": kind, "name": name,
                         "overload": number + 1, "mode": variant, "source": source})
    return plan


def regression_tests(path):
    names = set()
    counts = Counter()
    for report in sorted(path.glob("TEST-*.xml")):
        for test in ElementTree.parse(report).getroot().findall("testcase"):
            if test.find("failure") is not None or test.find("error") is not None:
                counts["failed"] += 1
            elif test.find("skipped") is not None:
                counts["skipped"] += 1
            else:
                counts["passed"] += 1
                names.add(test.attrib["name"].split("[")[0])
    return names, counts


def test_evidence(name, kind, ta, tests):
    cases = {
        "str.split": ["splitAcceptsReferenceNamesAndPreservesEmptyFieldsOnTicks"],
        "str.match": ["matchReturnsFirstMatchOrEmptyAndRejectsInvalidPatterns"],
        "map.put_all": ["putAllOverwritesExistingKeysAndRollsBackTheMapOnTicks"],
        "log.info": ["logsKeepSeverityFormattingAndSpeculativeUpdates"],
        "log.warning": ["logsKeepSeverityFormattingAndSpeculativeUpdates"],
        "log.error": ["logsKeepSeverityFormattingAndSpeculativeUpdates"],
        "plotbar": ["visualBarsAndArrowsHandleClippingDisplayAndRealtimeRollback"],
        "plotarrow": ["visualBarsAndArrowsHandleClippingDisplayAndRealtimeRollback"],
        "input.time": ["timeAndPriceInputsPairAndReloadAcrossAnAnchorEdit",
                       "selectingFromTheChartPersistsBothAnchorsAndUpdatesTheChart", "importingAnIndicatorPromptsForItsConfirmedAnchorsInOrder"],
        "input.price": ["timeAndPriceInputsPairAndReloadAcrossAnAnchorEdit",
                        "selectingFromTheChartPersistsBothAnchorsAndUpdatesTheChart", "importingAnIndicatorPromptsForItsConfirmedAnchorsInOrder"],
        "ticker.new": ["tickerRoutesMatchTheSessionAndKeepReplayCutoffs", "unavailablePriceModifiersDoNotReadUnmodifiedDailyBars"],
        "ticker.modify": ["tickerRoutesMatchTheSessionAndKeepReplayCutoffs", "unavailablePriceModifiersDoNotReadUnmodifiedDailyBars"],
        "ticker.standard": ["tickerRoutesMatchTheSessionAndKeepReplayCutoffs"],
        "ticker.inherit": ["tickerRoutesMatchTheSessionAndKeepReplayCutoffs"],
        "request.security": ["confirmedHistoryAndGapsAlignAtHigherBarClose"],
        "request.security_lower_tf": ["sameFrameIntrabarsUseTheAppendedChartSourceAfterImplicitClose"],
        "request.footprint": ["originalFootprintHistogramAndRowsUseOnlyClosedIntrabarVolume",
                              "realtimeFootprintUpdatesFromTradesWithoutAChangedCandle"],
        "syminfo.session": ["prefixedRthContractKeepsTheSubsessionAndItsShortFinalHour"],
    }.get(name, [])
    if kind == "variable" and name in {"syminfo.ticker", "syminfo.tickerid", "syminfo.prefix", "syminfo.root",
                                       "syminfo.type", "syminfo.mintick", "syminfo.minmove", "syminfo.pricescale",
                                       "syminfo.mincontract", "syminfo.pointvalue"}:
        cases = ["futuresMetadataAndQualifiers"]
    if name == "syminfo.main_tickerid":
        cases = ["mainContextRemainsStableInCrossSymbolRequests"]
    if kind == "constant" and name in {"session.regular", "session.extended"}:
        cases = ["futuresMetadataAndQualifiers"]
    if name in {"footprint.buy_volume", "footprint.sell_volume", "footprint.total_volume", "footprint.poc",
                "footprint.vah", "footprint.val", "footprint.get_row_by_price", "footprint.rows",
                "volume_row.up_price", "volume_row.down_price", "volume_row.total_volume", "volume_row.has_buy_imbalance"}:
        cases = ["originalFootprintHistogramAndRowsUseOnlyClosedIntrabarVolume"]
    if name in {"footprint.delta"}:
        cases = ["realtimeFootprintUpdatesFromTradesWithoutAChangedCandle"]
    if (name + "()" if kind == "function" else name) in ta and kind in {"function", "variable"}:
        cases = ["everyNativeNameMatchesTheIndependentReference", "everyNativeNameMatchesInAHigherTimeframeRequest",
                 "everyNativeNameRollsBackOpenUpdatesAndCommitsTheClose"]
    if not cases:
        return "not_attributed", ""
    missing = [case for case in cases if case not in tests]
    return ("passed" if not missing else "not_observed", "; ".join(case for case in cases if case in tests))


def summarize_stage(rows, stage):
    if not rows:
        return "not_run"
    states = {row[stage] for row in rows}
    if states == {"passed"}:
        return "passed"
    if "passed" in states:
        return "mixed"
    if "failed" in states:
        return "failed"
    return "data_unavailable" if "data_unavailable" in states else "not_run"


def write_csv(path, rows):
    with path.open("w", encoding="utf-8-sig", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def report(entries, plan, registry, observed, captures, test_results, output):
    tests, test_counts = test_results
    results = {item["id"]: item for item in observed}
    if len(results) != len(observed) or results.keys() != {probe["id"] for probe in plan}:
        raise ValueError("Probe evidence and plan must contain the same unique IDs. Run pineV6Coverage for the current plan.")
    signatures = defaultdict(list)
    for item in registry["signatures"]:
        signatures[("function", item["name"])].append(item)
    for item in registry["methods"]:
        signatures[("method", item["name"])].append(item)
    for kind in ("variable", "constant", "type", "field"):
        for name in registry[{"variable": "variables", "constant": "constants", "type": "types", "field": "fields"}[kind]]:
            signatures[(kind, name)].append({})
    grouped = defaultdict(list)
    evidence_rows = []
    for probe in plan:
        grouped[(probe["kind"], probe["name"], probe["overload"])].append(probe | results[probe["id"]])
    matrix = []
    official_keys = set()
    for entry in entries:
        kind, name = entry["kind"], entry["name"]
        key = ("function" if kind == "constructor" else kind, name)
        official_keys.add(key)
        native = signatures[key]
        aliases = registry["argumentAliases"].get(name, {})
        accepted = {arg for variant in native for arg in variant.get("parameters", []) if arg not in variant["unsupported"]}
        missing = set()
        missing_defaults = set()
        probes = []
        verified_declarations = 0
        for number, declaration in enumerate(entry["declarations"], 1):
            variant = grouped[(kind, name, number)]
            probes.extend(variant)
            params = declaration.get("parameters", [])
            # The method receiver is recorded separately by the official manual.
            gaps = [arg["name"] for arg in params if native and "..." not in arg["name"] and
                    aliases.get(arg["name"], arg["name"]) not in accepted]
            required_locally = set()
            for row in variant:
                if row["mode"] != "required" or row["compile"] != "failed":
                    continue
                match = re.search(r"缺少参数 (\w+)", row["detail"])
                if match and any(arg["name"] == match[1] and not arg["required"] for arg in params):
                    required_locally.add(match[1])
            missing.update(gaps)
            missing_defaults.update(required_locally)
            executed = summarize_stage(variant, "execute")
            if executed == "passed" and (all(arg["required"] for arg in params) or any(row["mode"] == "named" for row in variant)):
                verified_declarations += 1
            evidence_rows.append({
                "kind": kind, "namespace": namespace(name), "api": name, "declaration": number,
                "signature": " / ".join(declaration.get("syntax", [])),
                "type_or_return": declaration.get("type", "") or " | ".join(declaration.get("returns", [])),
                "receiver": " | ".join(declaration.get("receiver", [])),
                "parameters": " | ".join(f"{arg['name']} {arg['type']}{'' if arg['required'] else ' (optional)'}" for arg in params),
                "missing_parameters": "; ".join(gaps),
                "required_locally": "; ".join(sorted(required_locally)),
                "probe_modes": "; ".join(row["mode"] for row in variant),
                "compile": summarize_stage(variant, "compile"), "execute": executed,
                "diagnostic": " | ".join(f"{row['mode']}: {row['detail']}" for row in variant if "detail" in row),
            })
        partial = PARTIAL.get(name, "") if native else ""
        if kind in {"function", "method"} and namespace(name) in {"footprint", "volume_row"} and native:
            partial = "Depends on available live trades or lower-period reconstruction. TradingView values are unverified."
        if namespace(name) == "log":
            partial = "Bounded chart logs across local live updates. TradingView log panel, nested request logging and retention differ."
        compile_status = summarize_stage(probes, "compile")
        execute_status = summarize_stage(probes, "execute")
        regression, case = test_evidence(name, kind, registry["taProbes"], tests)
        strategy = name in {"strategy", "@strategy_alert_message"} or name.startswith("strategy.")
        ta_key = name + "()" if kind == "function" else name
        platform_runs = [capture for capture in captures if ta_key in capture["apis"] and
                         ta_key in registry["taProbes"] and kind in {"function", "variable"}]
        platform_errors = [error for capture in platform_runs for error in capture["apis"][ta_key]]
        platform_status = ("no_reference" if not platform_runs else "failed" if platform_errors else "passed")
        if name in UNAVAILABLE or (not native and (kind in CALLABLE or kind in {"variable", "constant", "type", "field"})):
            status = "unsupported"
        elif strategy:
            status = "unsupported"
        elif partial or missing or missing_defaults:
            status = "partial"
        elif regression == "passed" and verified_declarations == len(entry["declarations"]):
            status = "local_full"
        elif compile_status == execute_status == "passed":
            status = "local_smoke"
        else:
            status = "unverified"
        matrix.append({"kind": kind, "namespace": namespace(name), "api": name, "scope": "strategy" if strategy else "indicator",
                       "official_declarations": len(entry["declarations"]), "probed_declarations": verified_declarations,
                       "registered": "yes" if native else ("parser" if kind in {"keyword", "operator", "annotation"} else "no"),
                       "native_signatures": len(native), "compile": compile_status, "execute": execute_status,
                       "regression": regression, "tradingview": platform_status, "status": status,
                       "missing_parameters": "; ".join(sorted(missing)), "required_locally": "; ".join(sorted(missing_defaults)),
                       "regression_evidence": case,
                       "tradingview_evidence": "; ".join(f"{capture['mode']} ({capture['confirmed']} closes, {capture['intrabar']} updates)"
                                                        for capture in platform_runs),
                       "tradingview_diagnostic": " | ".join(platform_errors),
                       "notes": ("Strategy engine outside scope." if strategy else UNAVAILABLE.get(name, partial)),
                       "probe_count": len(probes)})
    output.mkdir(parents=True, exist_ok=True)
    write_csv(output / "matrix.csv", matrix)
    write_csv(output / "overloads.csv", evidence_rows)
    write_csv(output / "differences.csv", [row for row in matrix if row["status"] in {"partial", "unsupported", "unverified"}])
    extras = [{"kind": kind, "api": name} for kind, name in sorted(set(signatures) - official_keys)
              if signatures[(kind, name)]]
    write_csv(output / "unitrading-only.csv", extras)
    summary = Counter(row["status"] for row in matrix)
    indicators = [row for row in matrix if row["scope"] == "indicator"]
    platform_passes = sum(row["tradingview"] == "passed" for row in matrix)
    compiled = Counter(row["compile"] for row in matrix)
    executed = Counter(row["execute"] for row in matrix)
    lines = ["# Pine v6 API 覆盖率", "", f"官方条目 {len(matrix)} 个，声明 {sum(row['official_declarations'] for row in matrix)} 条。",
             f"原生注册 {sum(row['registered'] == 'yes' for row in matrix)} 个，语法条目 {sum(row['registered'] == 'parser' for row in matrix)} 个。运行了 {len(plan)} 个本地样例。",
             f"编译全部通过 {compiled['passed']} 个、部分通过 {compiled['mixed']} 个。执行全部通过 {executed['passed']} 个、部分通过 {executed['mixed']} 个。",
             f"有明确归属并通过回归的 API 共 {sum(row['regression'] == 'passed' for row in matrix)} 个。",
             f"JVM 测试报告共 {sum(test_counts.values())} 项，通过 {test_counts['passed']} 项，失败 {test_counts['failed']} 项，跳过 {test_counts['skipped']} 项。",
             "", "| 状态 | 全部条目 | 指标范围 |", "| --- | ---: | ---: |"]
    indicator_counts = Counter(row["status"] for row in indicators)
    lines += [f"| {status} | {summary[status]} | {indicator_counts[status]} |"
              for status in ("local_full", "local_smoke", "partial", "unsupported", "unverified")]
    lines += [f"| TradingView 数值验证通过 | {platform_passes} | {platform_passes} |"]
    if not captures:
        lines += ["", "本轮没有可用于验证的 TradingView 导出。执行样例使用本地合成行情。"]
    lines += ["", "| 命名空间 | 官方条目 | 注册 | 注册覆盖率 | 本地完整 | 本地样例 | 部分支持 | 不支持 | 待验证 |",
              "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    by_namespace = defaultdict(list)
    for row in matrix:
        by_namespace[row["namespace"]].append(row)
    for group, members in sorted(by_namespace.items()):
        stats = Counter(row["status"] for row in members)
        registered = sum(row["registered"] == "yes" for row in members)
        lines.append(f"| {group} | {len(members)} | {registered} | {registered / len(members):.1%} | " +
                     " | ".join(str(stats[status]) for status in ("local_full", "local_smoke", "partial", "unsupported", "unverified")) + " |")
    lines += ["", "## 专项审计", "", "| API | 状态 | 差异与数据条件 |", "| --- | --- | --- |"]
    for row in matrix:
        if row["namespace"] in AUDITED_NAMESPACES or row["api"] in {"footprint", "volume_row"}:
            details = " ".join(filter(None, [row["notes"], row["missing_parameters"]]))
            lines.append(f"| `{row['api']}` ({row['kind']}) | {row['status']} | {details} |")
    (output / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"{len(matrix)} official entries, {len(plan)} probes: {dict(summary)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    make = commands.add_parser("plan")
    make.add_argument("output", type=Path)
    combine = commands.add_parser("report")
    combine.add_argument("plan", type=Path)
    combine.add_argument("evidence", type=Path)
    combine.add_argument("test_results", type=Path)
    combine.add_argument("output", type=Path)
    args = parser.parse_args()
    entries = read_json(REFERENCE)["entries"]
    if args.command == "plan":
        plan = make_plan(entries)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(plan, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"{len(plan)} local probes")
    else:
        report(entries, read_json(args.plan), read_json(args.evidence / "registry.json"),
               read_json(args.evidence / "probes.json"), read_json(args.evidence / "tradingview.json"),
               regression_tests(args.test_results), args.output)


if __name__ == "__main__":
    main()
