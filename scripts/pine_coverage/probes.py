"""Construct independently runnable tests for particular official declarations."""

from dataclasses import dataclass
import re

from .fixtures import FIXTURES, SCRIPT, SPECIAL, VALUES, syntax_probe
from .registry import CALLABLE, contract_parameters, namespace, observed_type, parse_types, variadic


LIBRARY = {"Coverage/Audit/1": '//@version=6\nlibrary("Audit")\nexport plus(int x) => x + 1'}
LIBRARY_SOURCE = SCRIPT + "import Coverage/Audit/1 as audit\nplot(audit.plus(2))\n"
DOCUMENTATION_ANNOTATIONS = {
    "@description": '//@version=6\n//@description Library documentation\nlibrary("Audit")\nexport plus(int x) => x + 1',
    "@enum": "//@enum Execution modes\nenum AuditMode\n    first",
    "@field": "//@field value Point value\ntype AuditPoint\n    int value",
    "@function": "//@function Next value\nnext(int x) => x + 1",
    "@param": "//@param x Starting value\nnext(int x) => x + 1",
    "@returns": "//@returns Next value\nnext(int x) => x + 1",
    "@type": "//@type Single coordinate\ntype AuditPoint\n    int value",
    "@variable": "//@variable First sample\nint sample = 1",
}
STRICT_PREFIXES = ("table.cell_set_", "table.set_")
STRICT_NAMES = {"runtime.error", "timeframe.change", "chart.point.now", "array.get", "matrix.get", "map.put_all"}
DELETIONS = {"table.delete", "line.delete", "linefill.delete", "box.delete", "label.delete", "polyline.delete"}


@dataclass(frozen=True)
class Call:
    setup: str
    expression: str
    assigned_to: str = ""
    last_bar: bool = False

    def source(self):
        prefix = SCRIPT + self.setup
        statement = self.assigned_to + self.expression
        if self.last_bar:
            prefix += "if barstate.islast\n"
            statement = "    " + statement
        return prefix + statement + "\nplot(0)\n", len(prefix.splitlines()) + 1


def preferred_type(parameter, declaration):
    expected = parse_types(parameter["type"])
    results = [t for text in declaration.get("returns", []) for t in parse_types(text)]
    if not expected:
        expected = [t for text in parameter["allowed"] for t in parse_types(text)]
        if not expected:
            return None
    # Overloads such as math.abs have a float result when a float input selects the variant.
    if len(results) == 1:
        chosen = next((t for t in expected if t.kind == results[0].kind), None)
        if chosen is not None:
            return chosen
    return expected[0]


def value_for_kind(kind):
    if kind.startswith("array<"):
        element = kind[6:-1]
        if element == "chart.point":
            return "array.from(chart.point.from_index(0, 550.0), chart.point.from_index(2, 552.0))"
        return {
            "float": "array.from(1.0, 2.0)", "bool": "array.from(true, false)",
            "string": 'array.from("A", "B")',
        }.get(element, "array.from(1, 2)")
    if kind.startswith(("matrix<", "map<")):
        return "a"
    return {
        "string": '"Sample"', "int": "1", "float": "1.0", "bool": "true", "color": "color.red",
        "display": "display.all", "text_format": "text.format_none", "chart.point": "chart.point.from_index(1, close)",
        "footprint": "a", "volume_row": "a", "line": "a", "label": "a", "box": "a", "table": "a",
        "linefill": "a", "enum": "AuditMode.one",
    }.get(kind)


def receiver_setup(entry, declaration, use_sort_field):
    family = namespace(entry["name"])
    first = declaration.get("parameters", [])[:1]
    receiver = " ".join(declaration.get("receiver", [])) or (first[0]["type"] if first else "")
    if family == "array":
        if use_sort_field:
            return "type AuditItem\n    float rank\na = array.from(AuditItem.new(1.0), AuditItem.new(2.0), AuditItem.new(3.0))\n"
        if "bool" in receiver or entry["name"] in {"array.every", "array.some"}:
            return "a = array.from(true, false, true)\n"
        if "string" in receiver:
            return 'a = array.from("A", "B", "C")\n'
        if "array<int>" in receiver and "array<float>" not in receiver:
            return "a = array.from(1, 2, 3)\n"
    if family == "matrix":
        native_output = " ".join(declaration.get("returns", []))
        if use_sort_field:
            return ("type AuditItem\n    float rank\na = matrix.new<AuditItem>(2, 2, AuditItem.new(1.0))\n")
        if (("matrix<int>" in receiver and "matrix<float>" not in receiver) or
                native_output in {"matrix<int>", "array<int>"}):
            return "a = matrix.new<int>(2, 2, 0)\na.set(0, 0, 1)\na.set(1, 1, 2)\n"
    setup = FIXTURES.get(family)
    return setup + "\n" if setup else ""


def qualify(sample, spec):
    if spec is None or spec.kind not in {"int", "float", "bool", "string", "color"}:
        return sample
    if re.fullmatch(r"(?:xloc|yloc|extend|format|location|shape|splits|earnings|dividends|size|font|text|adjustment|backadjustment|settlement_as_close)\.\w+", sample):
        return sample
    if spec.kind == "float" and re.fullmatch(r"-?\d+", sample):
        sample += ".0"
    if spec.qualifier == "series":
        if sample in {"close", "open", "high", "low", "time", "bar_index", "close > open"}:
            return sample
        return f"(bar_index >= 0 ? {sample} : {sample})"
    if spec.qualifier == "simple":
        if sample.startswith("syminfo."):
            return sample
        return f"(timeframe.multiplier > 0 ? {sample} : {sample})"
    if spec.qualifier == "input":
        if spec.kind in {"int", "float", "bool", "string", "color"} and sample not in {"close", "time"}:
            return f"input.{spec.kind}({sample})"
    return sample


def argument_value(entry, declaration, parameter, setup):
    name, role = entry["name"], parameter["name"]
    family = namespace(name)
    spec = preferred_type(parameter, declaration)
    if role in SPECIAL.get(name, {}):
        sample = SPECIAL[name][role]
    elif role == "defval" and name == "input.enum":
        sample = "AuditMode.one"
    elif role == "defval" and name == "input" and spec and spec.qualifier == "series":
        sample = "close"
    elif role == "options":
        sample = {"input.int": "[1, 2]", "input.float": "[1.0, 2.0]", "input.string": '["Sample", "Other"]',
                  "input.session": '["0930-1600", "1800-1700"]',
                  "input.enum": "[AuditMode.one, AuditMode.two]"}.get(name)
    elif role == "defval":
        sample = value_for_kind(spec.kind) if spec else None
    elif role == "source" and name.startswith("str."):
        sample = '"Alpha:Beta:"'
    elif role == "size" and spec and spec.kind == "string":
        sample = "size.small"
    elif role == "style":
        sample = "label.style_label_up" if family == "label" else "line.style_solid"
    elif role in {"id", "id1", "table_id"} and setup:
        sample = "a"
    elif role == "id2" and name == "map.put_all":
        sample = "other"
    elif role == "id2" and family == "matrix" and spec:
        if spec.kind == "array<int>" and "matrix.new<float>" in setup:
            sample = "array.from(1.0, 2.0)"
        else:
            sample = value_for_kind(spec.kind)
    elif role == "replacement" and name == "nz" and spec:
        sample = value_for_kind(spec.kind)
    elif role == "key" and family == "map":
        sample = '"key"'
    elif role == "var" and name == "max_bars_back":
        sample = "close"
    elif role in {"line1", "line2"} and name == "linefill.new":
        sample = "l1" if role == "line1" else "l2"
    elif role in {"array_id", "new_row", "new_col"}:
        sample = "array.from(3, 4)" if "matrix.new<int>" in setup else "array.from(3.0, 4.0)"
    elif role in {"val", "value"} and family in {"array", "matrix", "map"}:
        if "AuditItem" in setup and role == "val":
            sample = "2.0"
        elif "AuditItem" in setup:
            sample = "AuditItem.new(4.0)"
        elif "array.from(true" in setup:
            sample = "true"
        elif "array.from(\"A" in setup:
            sample = '"B"'
        elif "array.from(1, " in setup or "matrix.new<int>" in setup:
            sample = "2"
        else:
            sample = "2.0"
    elif role == "sort_field":
        sample = '"rank"'
    elif role == "initial_value" and "<type>" in name:
        sample = "1.0"
    elif role == "initial_value" and spec and spec.kind in {"box", "label", "line", "linefill", "polyline", "table"}:
        sample = f"{spec.kind}(na)"
    elif role == "id2":
        sample = "a"
    elif role in {"source", "source1", "source2", "series", "replacement", "value"} and spec and spec.kind in {"bool", "color"}:
        sample = "close > open" if spec.kind == "bool" and spec.qualifier == "series" else value_for_kind(spec.kind)
    elif role in {"minval", "maxval", "step"} and name in {"input.int", "input.float"}:
        sample = {"minval": "0", "maxval": "9", "step": "1"}[role]
    elif role in {"price", "source", "series", "expression"} and spec and spec.kind in {"int", "float"}:
        sample = "bar_index" if spec.kind == "int" and spec.qualifier == "series" else (
            "close" if spec.kind == "float" and spec.qualifier == "series" else value_for_kind(spec.kind))
    elif role in VALUES:
        sample = VALUES[role]
    else:
        sample = value_for_kind(spec.kind) if spec else None
    if sample is None:
        return None
    # Reference objects are already series values. Literal-only visual parameters must stay literal.
    if sample == "a" or role in {"id", "id1", "id2", "table_id"} or name == "indicator":
        return sample
    if role == "defval" or role == "options":
        return sample
    return qualify(sample, spec)


def build_call(entry, declaration, chosen, style, overrides=None, extra=()):
    kind, name = entry["kind"], entry["name"]
    family = namespace(name)
    setup = receiver_setup(entry, declaration, any(p["name"] == "sort_field" for p in chosen))
    if name == "linefill":
        setup = FIXTURES["linefill"] + "\n"
    if name in {"line", "label", "box", "polyline", "table"} and kind == "function":
        setup = FIXTURES[name] + "\n"
    if kind == "constructor" and name != "linefill.new" and name != "chart.point.copy":
        setup = ""
    if kind == "method" and family not in FIXTURES:
        return None
    if name == "map.put_all":
        setup += 'other = map.new<string, float>()\nother.put("next", 2.0)\n'
    if name == "input.enum" or name == "str.tostring" and "const string" in declaration.get("returns", []):
        setup = "enum AuditMode\n    one\n    two\n" + setup
    if name == "fill":
        levels = any(p["name"] == "hline1" for p in chosen)
        setup = "a = hline(1)\nb = hline(2)\n" if levels else "a = plot(close)\nb = plot(open)\n"
    callee = "a." + name.rsplit(".", 1)[-1] if kind == "method" else (
        name.replace("<type,type>", "<string,float>").replace("<type>", "<float>"))
    values = []
    for parameter in chosen:
        role = parameter["name"]
        value = (overrides or {}).get(role)
        if value is None:
            value = argument_value(entry, declaration, parameter, setup)
        if value is None or not re.fullmatch(r"[a-zA-Z_][a-zA-Z0-9_]*", role):
            return None
        values.append(f"{role}={value}" if style == "named" else value)
    values.extend(extra)
    assignment = "var t = " if name == "table.new" else ""
    if name == "input" or name.startswith("input."):
        assignment = "auditInput = "
    return Call(setup, f"{callee}({', '.join(values)})", assignment, name in DELETIONS)


def record(entry, declaration, mode, source, target_line, *, intent="positive", arguments=(), expectation=None,
           trust="generated", control=None, libraries=None, assertion=None, defaults=()):
    row = {
        "id": f"{declaration['id']}/{mode}", "overload_id": declaration["id"], "kind": entry["kind"],
        "name": entry["name"], "mode": mode, "intent": intent, "source": source, "target_line": target_line,
        "arguments": list(arguments), "trust": trust,
    }
    if expectation is not None:
        row["expectation"] = expectation
    if assertion is not None:
        row["assertion"] = assertion
    if defaults:
        row["defaults"] = list(defaults)
    if control is not None:
        row["control"] = control
    if libraries is not None:
        row["libraries"] = libraries
    return row


def ordinary_record(entry, declaration, mode, call, arguments, **extra):
    source, line = call.source()
    if entry["name"] == "indicator":
        source, line = '//@version=6\n' + call.expression + "\nplot(close)\n", 2
    return record(entry, declaration, mode, source, line, arguments=arguments, **extra)


def variadic_case(entry, declaration):
    name = entry["name"]
    args = {"array.from": '1, 2', "math.avg": "1, 2", "math.max": "1, 2", "math.min": "1, 2",
            "str.format": '"Sample {0}", close'}.get(name)
    if name.startswith("log."):
        args = '"Sample {0}", close'
    if args is not None:
        floats = any("float" in x for x in declaration.get("returns", []))
        if floats and name in {"math.avg", "math.max", "math.min"}:
            args = "1.0, 2.0"
        # Ensure overloads which promise simple/series output receive that qualifier in the first input.
        target = next((s for r in declaration.get("returns", []) for s in parse_types(r)), None)
        first, sep, rest = args.partition(",")
        if target and name in {"math.min", "math.max", "math.avg"}:
            args = qualify(first, target) + sep + rest
        return record(entry, declaration, "variadic", SCRIPT + f"{name}({args})\nplot(0)\n", 3)
    return None


def negative_cases(entry, declaration, candidates, required, positive, chosen=None):
    if not positive or entry["name"] == "indicator":
        return []
    cases = []
    control, _ = positive.source()
    call_parameters = required if chosen is None else chosen
    trust = "contract"

    def add(mode, mutation, chosen, diagnostic, argument=None):
        if mutation:
            expectation = {"diagnostic": diagnostic}
            if argument is not None:
                expectation["argument"] = argument
            cases.append(ordinary_record(entry, declaration, mode, mutation, [p["name"] for p in chosen],
                                         intent="negative", expectation=expectation,
                                         control=control, trust=trust))

    add("unknown_named", build_call(entry, declaration, call_parameters, "named", extra=("zz_audit_argument=1",)),
        call_parameters, "unknown_parameter")
    if entry["kind"] == "method":
        wrong_receiver = Call(positive.setup + "int wrongReceiver = 1\n",
                              positive.expression.replace("a.", "wrongReceiver.", 1),
                              positive.assigned_to, positive.last_bar)
        add("wrong_receiver", wrong_receiver, call_parameters, "wrong_receiver")
    minimum = min(sum(p["required"] for p in contract_parameters(other)) for other in candidates)
    if minimum > 0:
        reduced = required[:minimum - 1]
        add("arity_below_min", build_call(entry, declaration, reduced, "positional"), reduced, "missing_parameter")
    if len(candidates) == 1:
        parameters = contract_parameters(declaration)
        add("arity_above_max", build_call(entry, declaration, parameters, "positional", extra=("1",)),
            parameters, "too_many_parameters")
    for p in required:
        contracts = [q for other in candidates for q in contract_parameters(other) if q["name"] == p["name"]]
        if contracts and all(observed_type([q["type"], *q["allowed"]], "const bool") is False for q in contracts):
            add("wrong_argument_type", build_call(entry, declaration, call_parameters, "named", {p["name"]: "true"}),
                call_parameters, "wrong_type", p["name"])
            break
    for p in required:
        contracts = [q for other in candidates for q in contract_parameters(other) if q["name"] == p["name"]]
        if not contracts or any(not parse_types(q["type"]) for q in contracts):
            continue
        if not all(all(t.qualifier in {"const", "simple", "input"} and t.kind in {"bool", "int", "float", "string"}
                       for t in parse_types(q["type"])) for q in contracts):
            continue
        sample = {"bool": "barstate.islast", "int": "bar_index + 1", "float": "close",
                  "string": '(barstate.isfirst ? "First" : "Later")'}[parse_types(p["type"])[0].kind]
        add("wrong_qualifier", build_call(entry, declaration, call_parameters, "named",
                                        {p["name"]: sample}),
            call_parameters, "wrong_qualifier", p["name"])
        break
    return cases


def declaration_cases(entry, declaration):
    name, kind = entry["name"], entry["kind"]
    if name in {"library", "as", "import", "export"}:
        return [record(entry, declaration, "library_link", LIBRARY_SOURCE, 4, libraries=LIBRARY, trust="contract",
                       assertion={"plot": 3.0})]
    if kind == "operator" and name in {"+", "-"}:
        unary = any(syntax.startswith(f"{name} ") for syntax in declaration.get("syntax", []))
        expression = f"{name}2" if unary else f"3 {name} 2"
        expected = (2 if name == "+" else -2) if unary else (5 if name == "+" else 1)
        return [record(entry, declaration, "operator_assertion", SCRIPT + f"plot({expression})\n",
                       3, trust="contract", assertion={"plot": expected})]
    if kind == "constant" and name.startswith("currency."):
        currency_code = name.split(".", 1)[1]
        return [record(entry, declaration, "currency_value", SCRIPT + f'const string value = {name}\nplot(value == "{currency_code}" ? 1 : 0)\n',
                       3, trust="contract", assertion={"plot": 1.0})]
    if kind == "annotation" and name in DOCUMENTATION_ANNOTATIONS:
        example = DOCUMENTATION_ANNOTATIONS[name]
        source = SCRIPT + example + "\nplot(0)\n"
        libraries = None
        if name == "@description":
            source = LIBRARY_SOURCE
            libraries = {"Coverage/Audit/1": example}
        return [record(entry, declaration, "documentation_attachment", source, 3, libraries=libraries,
                       expectation={"unobservable": "Accepted documented comment placement. The chart does not expose Pine Editor or publication metadata."})]
    if kind not in CALLABLE:
        syntax = syntax_probe(entry)
        return ([record(entry, declaration, "syntax", SCRIPT + syntax + "\nplot(0)\n", 3)] if syntax else [])
    if name == "runtime.error":
        cases = [record(entry, declaration, "expected_runtime_exception",
                        SCRIPT + 'runtime.error("audit expected error")\n', 3, trust="contract",
                        arguments=["message"], expectation={"exception": "audit expected error"})]
        call = build_call(entry, declaration, contract_parameters(declaration), "named")
        cases.extend(negative_cases(entry, declaration, [declaration], contract_parameters(declaration), call))
        # The positive control for a compile rejection only needs to compile.
        return cases
    if any(variadic(p) for p in declaration.get("parameters", [])):
        probe = variadic_case(entry, declaration)
        return [probe] if probe else []
    parameters = contract_parameters(declaration)
    vwap_with_bands = name == "ta.vwap" and any(p["name"] == "stdev_mult" for p in parameters)
    # With bands the anchor occupies the second positional slot even when the reference describes
    # anchor as optional on the scalar form.
    required = [p for p in parameters if p["required"] or vwap_with_bands and p["name"] == "anchor"]
    # A positional call may only omit a suffix. Named calls can also omit optional slots
    # before a required parameter, e.g. array.insert(id=a, value=x).
    positional = parameters[:max((i + 1 for i, p in enumerate(parameters) if p["required"]), default=0)]
    trust = "contract" if name in STRICT_NAMES or name.startswith(STRICT_PREFIXES) else "generated"
    probes = []
    planned_sources = set()
    shapes = [("minimum_positional", positional, "positional"), ("minimum_named", required, "named"),
              ("all_positional", parameters, "positional"), ("all_named", parameters, "named")]
    shapes.extend((f"omit_{p['name']}", [q for q in parameters if q is not p], "named")
                  for p in parameters if not p["required"])
    name_has_vararg = any(variadic(p) for other in entry["declarations"] for p in other.get("parameters", []))
    for mode, chosen, style in shapes:
        overrides = {}
        if name == "array.insert" and mode == "minimum_positional":
            # Both positional shapes require all slots. Exercise v6 reverse indexing
            # here while the full call continues to check the first index.
            overrides["index"] = "-1"
        if name == "indicator" and mode == "omit_overlay":
            # scale.none is only legal with explicit overlay=true.
            overrides["scale"] = "scale.right"
        if name == "indicator" and mode == "omit_timeframe":
            # timeframe_gaps is legal only when timeframe is present.
            chosen = [p for p in chosen if p["name"] != "timeframe_gaps"]
        call = build_call(entry, declaration, chosen, style, overrides)
        if not call:
            continue
        evidence = {"trust": trust}
        if vwap_with_bands and mode == "omit_anchor":
            # The scalar default form does not permit stdev_mult. Keep this
            # case ID and require the same call with its anchor to compile.
            control = build_call(entry, declaration, parameters, "named")
            if control is None:
                raise ValueError("Missing control for ta.vwap with bands")
            evidence = {"trust": "contract", "intent": "negative", "control": control.source()[0],
                        "expectation": {"diagnostic": "missing_parameter", "argument": "anchor"}}
        probe = ordinary_record(entry, declaration, mode, call, [p["name"] for p in chosen], **evidence)
        if probe["source"] not in planned_sources:
            probes.append(probe)
            planned_sources.add(probe["source"])
    if not name_has_vararg:
        explicit = parameters if name.startswith(STRICT_PREFIXES) or name in {"array.slice", "fill", "timeframe.change"} else positional
        positive = build_call(entry, declaration, explicit, "positional")
        probes += negative_cases(entry, declaration, entry["declarations"], required, positive, chosen=explicit)
    return probes


# Expected outcomes are independent of the implementation. A state probe checks the mutation
# through another API or the rendered result, rather than only observing successful execution.
STATE_CASES = {
    ("constructor", "array.new<type>"): ("a = array.new<float>(2, 3.0)", "plot(a.size() + a.get(1))", 5),
    ("function", "array.push"): ("a = array.from(1.0, 2.0)\narray.push(a, 4.0)", "plot(a.size() + a.get(2))", 7),
    ("method", "array.push"): ("a = array.from(1.0, 2.0)\na.push(4.0)", "plot(a.size() + a.get(2))", 7),
    ("function", "array.set"): ("a = array.from(1.0, 2.0)\narray.set(a, 0, 7.0)", "plot(a.get(0))", 7),
    ("method", "array.set"): ("a = array.from(1.0, 2.0)\na.set(0, 7.0)", "plot(a.get(0))", 7),
    ("function", "array.get"): ("a = array.from(2.0, 3.0)\nv = array.get(a, 1)", "plot(v)", 3),
    ("method", "array.get"): ("a = array.from(2.0, 3.0)\nv = a.get(1)", "plot(v)", 3),
    ("constructor", "matrix.new<type>"): ("a = matrix.new<float>(2, 2, 3.0)", "plot(a.rows() + a.get(1, 1))", 5),
    ("function", "matrix.set"): ("a = matrix.new<float>(2, 2, 1.0)\nmatrix.set(a, 1, 0, 9.0)", "plot(a.get(1, 0))", 9),
    ("method", "matrix.set"): ("a = matrix.new<float>(2, 2, 1.0)\na.set(1, 0, 9.0)", "plot(a.get(1, 0))", 9),
    ("function", "matrix.add_row"): ("a = matrix.new<float>(1, 2, 1.0)\nmatrix.add_row(a, 1, array.from(3.0, 4.0))", "plot(a.get(1, 1))", 4),
    ("method", "matrix.add_row"): ("a = matrix.new<float>(1, 2, 1.0)\na.add_row(1, array.from(3.0, 4.0))", "plot(a.get(1, 1))", 4),
    ("function", "map.put"): ('a = map.new<string, int>()\nmap.put(a, "k", 8)', 'plot(a.get("k"))', 8),
    ("method", "map.put"): ('a = map.new<string, int>()\na.put("k", 8)', 'plot(a.get("k"))', 8),
    ("function", "map.put_all"): ('a = map.new<string, int>()\nb = map.new<string, int>()\nb.put("k", 8)\nmap.put_all(a,b)', 'plot(a.get("k"))', 8),
    ("method", "map.put_all"): ('a = map.new<string, int>()\nb = map.new<string, int>()\nb.put("k", 8)\na.put_all(b)', 'plot(a.get("k"))', 8),
    ("function", "line.set_y2"): ("a = line.new(0, 550, 1, 551)\nline.set_y2(a, 558.0)", "plot(a.get_y2())", 558),
    ("method", "line.set_y2"): ("a = line.new(0, 550, 1, 551)\na.set_y2(558.0)", "plot(a.get_y2())", 558),
    ("keyword", "once"): ("var int count = 0\nonce bar_index > 1\n    count += 1", "plot(count)", 1),
    ("keyword", "type"): ("type AuditPoint\n    int price\na = AuditPoint.new(5)\nb = a.copy()\nb.price := 8",
                          "plot(a.price * 10 + b.price)", 58),
}


# Each operation is asserted through a separate read or a distinct object alias.
# The same mutation is exercised through both official invocation forms.
MUTATION_CASES = {
    "array.clear": ("array.from(1, 2)", "", "", "a.size()", 0),
    "array.concat": ("array.from(1, 2)", "array.from(3, 4)", "b = ", "a.size() + b.get(3)", 8),
    "array.copy": ("array.from(1, 2)", "", "b = ", "a.get(0) + b.get(1)", 3),
    "array.insert": ("array.from(1, 3)", "1, 2", "", "a.size() + a.get(1)", 5),
    "array.remove": ("array.from(1, 2, 3)", "1", "removed = ", "a.get(1) + removed", 5),
    "array.shift": ("array.from(1, 2, 3)", "", "removed = ", "a.get(0) + removed", 3),
    "array.pop": ("array.from(1, 2, 3)", "", "removed = ", "a.size() + removed", 5),
    "array.reverse": ("array.from(1, 2, 3)", "", "", "a.get(0)", 3),
    "array.sort": ("array.from(3.0, 1.0, 2.0)", "order.ascending", "", "a.get(0) * 10 + a.get(2)", 13),
    "array.unshift": ("array.from(2, 3)", "1", "", "a.get(0) + a.size()", 4),
    "matrix.fill": ("matrix.new<float>(2, 2)", "5.0, 0, 1, 1, 2", "", "a.get(0, 1)", 5),
    "matrix.add_col": ("matrix.new<int>(2, 1, 0)", "1, array.from(2, 3)", "", "a.get(1, 1) + a.columns()", 5),
    "matrix.copy": ("matrix.new<int>(1, 1, 5)", "", "b = ", "a.get(0, 0) + b.get(0, 0)", 10),
    "matrix.remove_row": ("matrix.new<int>(2, 1, 7)", "0", "removed = ", "a.rows() + removed.get(0)", 8),
    "matrix.transpose": ("matrix.new<int>(2, 1, 0)", "", "b = ", "b.columns() * 10 + b.rows()", 21),
    "map.contains": ('map.new<string, int>()', '"old"', "present = ", "present ? 1 : 0", 1),
    "map.get": ('map.new<string, int>()', '"old"', "found = ", "found", 3),
    "map.remove": ('map.new<string, int>()', '"old"', "removed = ", "a.size() + removed", 3),
    "map.clear": ('map.new<string, int>()', "", "", "a.size()", 0),
    "map.keys": ('map.new<string, int>()', "", "keys = ", 'keys.get(0) == "old" ? 1 : 0', 1),
    "line.set_x1": ("line.new(0, 550, 1, 551)", "1", "", "a.get_x1()", 1),
    "line.set_x2": ("line.new(0, 550, 1, 551)", "2", "", "a.get_x2()", 2),
    "line.set_y1": ("line.new(0, 550, 1, 551)", "548.0", "", "a.get_y1()", 548),
    "box.set_top": ("box.new(0, 552, 1, 549)", "553.0", "", "a.get_top()", 553),
    "box.set_bottom": ("box.new(0, 552, 1, 549)", "548.0", "", "a.get_bottom()", 548),
    "box.set_right": ("box.new(0, 552, 1, 549)", "2", "", "a.get_right()", 2),
    "label.set_text": ('label.new(0, 550, "old")', '"next"', "", 'a.get_text() == "next" ? 1 : 0', 1),
    "label.set_y": ('label.new(0, 550)', "554.0", "", "a.get_y()", 554),
}
STRING_CASES = {
    "str.length": (['"Pine"'], "4"),
    "str.contains": (['"Alpha:Beta"', '"Beta"'], "true"),
    "str.startswith": (['"Alpha:Beta"', '"Alpha"'], "true"),
    "str.endswith": (['"Alpha:Beta"', '"Alpha"'], "false"),
    "str.pos": (['"Alpha:Beta"', '"Beta"'], "6"),
    "str.upper": (['"PiNe"'], '"PINE"'),
    "str.lower": (['"PiNe"'], '"pine"'),
    "str.trim": (['"  Alpha  "'], '"Alpha"'),
}
COLOR_CASES = {
    "color.r": 18, "color.g": 52, "color.b": 86, "color.t": 100,
}
CAST_CASES = {
    "line": ("line.new(0, 550, 1, 551)", "alias.set_y2(560)", "original.get_y2()", 560),
    "box": ("box.new(0, 552, 1, 549)", "alias.set_bottom(545)", "original.get_bottom()", 545),
    "label": ('label.new(0, 550, "old")', 'alias.set_text("new")', 'original.get_text() == "new" ? 1 : 0', 1),
}


def collection_state_case(entry, declaration):
    name = entry["name"]
    if name not in MUTATION_CASES or entry["kind"] not in {"function", "method"}:
        return None
    initial, parameters, assignment, check, expected = MUTATION_CASES[name]
    # The object-field sort overload has a different element type and needs its own assertion.
    if any(p["name"] == "sort_field" for p in contract_parameters(declaration)):
        return None
    method = entry["kind"] == "method"
    callee = "a." + name.split(".")[1] if method else name
    args = parameters if method else "a" + (", " + parameters if parameters else "")
    before = SCRIPT + f"a = {initial}\n"
    if name.startswith("map."):
        before += 'a.put("old", 3)\n'
    after_call = ""
    if name == "array.copy":
        after_call = "b.set(0, 8)\n"
    if name == "matrix.copy":
        after_call = "b.set(0, 0, 8)\n"
        expected = 13
    return record(entry, declaration, "state_assertion", before + f"{assignment}{callee}({args})\n" + after_call + f"plot({check})\n",
                  len(before.splitlines()) + 1, trust="contract", assertion={"plot": expected})



def behavior_cases(entry, declaration):
    key = entry["kind"], entry["name"]
    results = []
    if key[0] == "function" and (key[1] in STRING_CASES or key[1] in COLOR_CASES):
        name = key[1]
        samples, expected = STRING_CASES[name] if name in STRING_CASES else (["#12345600"], str(COLOR_CASES[name]))
        typed = [qualify(sample, preferred_type(param, declaration))
                 for sample, param in zip(samples, contract_parameters(declaration), strict=True)]
        call = f"{name}({', '.join(typed)})"
        results.append(record(entry, declaration, "value_assertion",
                              SCRIPT + f"plot({call} == {expected} ? 1 : 0)\n", 3,
                              trust="contract", assertion={"plot": 1}))
    mutation = collection_state_case(entry, declaration)
    if mutation:
        results.append(mutation)
    if key[0] == "function" and key[1] in CAST_CASES:
        name = key[1]
        initial, change, check, expected = CAST_CASES[name]
        before = SCRIPT + f"original = {initial}\n"
        results.append(record(entry, declaration, "reference_alias",
                              before + f"alias = {name}(x=original)\n{change}\nplot({check})\n",
                              4, trust="contract", assertion={"plot": expected}))
        results.append(record(entry, declaration, "na_cast",
                              SCRIPT + f"{name} absent = {name}(x=na)\nplot(na(absent) ? 1 : 0)\n",
                              3, trust="contract", assertion={"plot": 1}))
    if key == ("function", "input.enum"):
        sample = SCRIPT + ('enum AuditMode\n    one = "One"\n    two = "Two"\n'
                           'selected = input.enum(AuditMode.one, options=[AuditMode.one, AuditMode.two])\n')
        results.append(record(entry, declaration, "selected_default", sample + "plot(selected == AuditMode.one ? 1 : 0)\n",
                              6, trust="contract", assertion={"plot": 1}))
    if key[1] == "box.set_text_wrap":
        call = "a.set_text_wrap(text.wrap_auto)" if key[0] == "method" else "box.set_text_wrap(a, text.wrap_auto)"
        box = SCRIPT + 'var a = box.new(0, 553, 2, 549, text="A long label")\n'
        results.append(record(entry, declaration, "sets_wrapping", box + call + "\nplot(0)\n", 4,
                              trust="contract", assertion={"box_wrap": True}))
    sample = STATE_CASES.get(key)
    if sample:
        body, check, expected = sample
        args = contract_parameters(declaration)
        # State programs are attached to the matching overload, never all same-named declarations.
        required_count = len([p for p in args if p["required"]])
        if key[1] in {"array.get", "array.set", "matrix.set", "matrix.add_row"} and len(args) > required_count + 1:
            return []
        results.append(record(entry, declaration, "state_assertion", SCRIPT + body + "\n" + check + "\n",
                              len((SCRIPT + body).splitlines()), trust="contract", assertion={"plot": expected}))
    if key == ("constructor", "array.new<type>"):
        results.append(record(entry, declaration, "default_size", SCRIPT + "a = array.new<float>()\nplot(a.size())\n",
                              3, trust="contract", defaults=["size"], assertion={"plot": 0.0}))
        results.append(record(entry, declaration, "default_initial_value",
                              SCRIPT + "a = array.new<float>(1)\nplot(na(a.get(0)) ? 1 : 0)\n",
                              3, trust="contract", defaults=["initial_value"], assertion={"plot": 1.0}))
    if key == ("constructor", "matrix.new<type>"):
        results.append(record(entry, declaration, "default_dimensions",
                              SCRIPT + "a = matrix.new<float>()\nplot(a.rows() * 10 + a.columns())\n",
                              3, trust="contract", defaults=["rows", "columns"], assertion={"plot": 0.0}))
        results.append(record(entry, declaration, "default_initial_value",
                              SCRIPT + "a = matrix.new<float>(1, 1)\nplot(na(a.get(0,0)) ? 1 : 0)\n",
                              3, trust="contract", defaults=["initial_value"], assertion={"plot": 1.0}))
    if key == ("constructor", "line.new"):
        by_point = any(p["name"] == "first_point" for p in contract_parameters(declaration))
        args = "chart.point.from_index(0, 550), chart.point.from_index(1, 551)" if by_point else "0, 550, 1, 551"
        results.append(record(entry, declaration, "default_coordinates",
                              SCRIPT + f"if barstate.islast\n    line.new({args})\nplot(0)\n",
                              4, trust="contract", defaults=["xloc", "extend"],
                              assertion={"line_by_time": False, "line_extend": "NONE", "line_x2": "1.0"}))
    if key[1] in {"array.max", "array.min"} and any(p.get("default_literal") == "0" for p in contract_parameters(declaration)):
        elements = "1.0, 2.0, 3.0" if any("float" in r for r in declaration["returns"]) else "1, 2, 3"
        call = f"a.{key[1].split('.')[1]}()" if key[0] == "method" else f"{key[1]}(a)"
        results.append(record(entry, declaration, "default_nth", SCRIPT + f"a = array.from({elements})\nplot({call})\n",
                              4, trust="contract", defaults=["nth"], assertion={"plot": 3 if key[1] == "array.max" else 1}))
    if key[1] == "str.substring" and any(p.get("optional_in_prose") for p in contract_parameters(declaration)):
        target = next(spec for result in declaration["returns"] for spec in parse_types(result))
        source = qualify('"ABC"', target)
        results.append(record(entry, declaration, "default_end", SCRIPT + f'plot(str.substring({source}, 1) == "BC" ? 1 : 0)\n',
                              3, trust="contract", defaults=["end_pos"], assertion={"plot": 1.0}))
    generic_slots = {
        "array.push": {"value": "a = array.from(1.0)", "actual": "2.0"},
        "matrix.set": {"value": "a = matrix.new<float>(1, 1, 1.0)", "actual": "2.0"},
        "map.put": {"value": "a = map.new<string, float>()", "actual": "2.0"},
    }
    if key[1] in generic_slots and key[0] in {"function", "method"}:
        config = generic_slots[key[1]]
        formal = next(p["name"] for p in contract_parameters(declaration) if p["name"] in config)
        setup = config[formal] + "\n"
        head = "a." + key[1].split(".")[1] if key[0] == "method" else key[1]
        arguments = ([] if key[0] == "method" else ["a"]) + {
            "array.push": [], "matrix.set": ["0", "0"], "map.put": ['"key"'],
        }[key[1]]

        def expression(value):
            return SCRIPT + setup + head + "(" + ", ".join(arguments + [value]) + ")\nplot(0)\n"

        results.append(record(entry, declaration, "generic_element_type", expression("true"), 4, trust="contract",
                              intent="negative", control=expression(config["actual"]), expectation={"diagnostic": "wrong_type"}))
    if key[1] == "map.put_all":
        setup = SCRIPT + "a = map.new<string,float>()\n"
        merge = "a.put_all(b)" if key[0] == "method" else "map.put_all(a,b)"
        tail = f"\n{merge}\nplot(0)\n"
        results.append(record(entry, declaration, "generic_collection_type",
                              setup + "b = map.new<string,bool>()" + tail, 5, trust="contract",
                              intent="negative", control=setup + "b = map.new<string,float>()" + tail,
                              expectation={"diagnostic": "wrong_type"}))
    if key[1] == "table.cell_set_text_size":
        prefix = SCRIPT + 'var a = table.new(position.top_left, 1, 1)\ntable.cell(a, 0, 0, "Sample", text_size=36)\n'
        call = "a.cell_set_text_size(0, 0)" if key[0] == "method" else "table.cell_set_text_size(a, 0, 0)"
        results.append(record(entry, declaration, "default_text_size", prefix + call + "\nplot(0)\n",
                              5, trust="contract", defaults=["text_size"], assertion={"table_size": 14}))
    if key[1] in {"table.cell_set_text", "table.cell_set_bgcolor"}:
        role = "text" if key[1].endswith("_text") else "bgcolor"
        value = '"changed"' if role == "text" else "color.red"
        statement = f"a.cell_set_{role}(0,0,{value})" if key[0] == "method" else f"table.cell_set_{role}(a,0,0,{value})"
        field = {"table_text": "changed"} if role == "text" else {"table_background": -903611}
        results.append(record(entry, declaration, "state_assertion", SCRIPT + FIXTURES["table"] + "\n" + statement + "\nplot(0)\n",
                              5, trust="contract", assertion=field))
    table_setters = {
        "table.cell_set_text_color": ("color.red", {"table_color": -903611}),
        "table.cell_set_text_halign": ("text.align_left", {"table_horizontal": "LEFT"}),
        "table.cell_set_text_valign": ("text.align_top", {"table_vertical": "TOP"}),
        "table.cell_set_width": ("23", {"table_width": "23.0"}),
        "table.cell_set_height": ("17", {"table_height": "17.0"}),
        "table.cell_set_tooltip": ('"Session open"', {"table_tooltip": "Session open"}),
    }
    if key[1] in table_setters:
        value, expected = table_setters[key[1]]
        method = key[1].split(".")[1]
        call = f"a.{method}(0, 0, {value})" if key[0] == "method" else f"{key[1]}(a, 0, 0, {value})"
        results.append(record(entry, declaration, "state_assertion",
                              SCRIPT + FIXTURES["table"] + "\n" + call + "\nplot(0)\n", 5,
                              trust="contract", assertion=expected))
    boundaries = {
        ("function", "array.get"): ("a = array.from(1.0)", "array.get(a, 2)", "超出范围"),
        ("method", "array.get"): ("a = array.from(1.0)", "a.get(2)", "超出范围"),
        ("function", "matrix.get"): ("a = matrix.new<float>(1, 1, 1.0)", "matrix.get(a, 2, 0)", "参数 row 必须是 0–0"),
        ("method", "matrix.get"): ("a = matrix.new<float>(1, 1, 1.0)", "a.get(2, 0)", "参数 row 必须是 0–0"),
        ("function", "table.cell"): (FIXTURES["table"], 'table.cell(a, 5, 0, "invalid")', "参数 column 必须是 0–1"),
        ("method", "table.cell"): (FIXTURES["table"], 'a.cell(5, 0, "invalid")', "参数 column 必须是 0–1"),
    }
    if key in boundaries:
        setup, call, message = boundaries[key]
        results.append(record(entry, declaration, "boundary", SCRIPT + setup + "\n" + call + "\nplot(0)\n",
                              len((SCRIPT + setup).splitlines()) + 1, trust="contract",
                              expectation={"exception_contains": message}))
    return results


def make_plan(entries):
    output = []
    for entry in entries:
        if entry["scope"] == "strategy":
            continue
        for declaration in entry["declarations"]:
            output.extend(declaration_cases(entry, declaration))
            output.extend(behavior_cases(entry, declaration))
    return output
