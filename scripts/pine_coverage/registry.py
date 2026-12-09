"""Pine reference contracts and one-to-one native signature comparisons."""

from collections import defaultdict
from dataclasses import dataclass
from hashlib import sha256
import json
import re


CALLABLE = {"constructor", "function", "method"}
PARSER_KINDS = {"annotation", "keyword", "operator"}
QUALIFIERS = ("const", "input", "simple", "series")
TYPE_ALIASES = {
    "plot_display": "display", "plot_simple_display": "display", "plot_line_style": "enum", "plot_style": "enum",
    "sort_order": "enum",
    "hline_style": "enum", "barmerge_gaps": "enum", "barmerge_lookahead": "enum",
    "settlement": "string", "settlement_as_close": "string", "backadjustment": "string",
}


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def fingerprint(value):
    return sha256(canonical(value)).hexdigest()


def namespace(name):
    if name.startswith("chart.point."):
        return "chart.point"
    return name.split(".", 1)[0] if "." in name and "..." not in name else "(global)"


def native_key(kind, name):
    return ("function" if kind == "constructor" else kind, name)


def index_reference(snapshot):
    entries, declarations = {}, {}
    for entry in snapshot["entries"]:
        key = entry["kind"], entry["name"]
        if key in entries:
            raise ValueError(f"Duplicate API entry: {key}")
        entries[key] = entry
        for ordinal, declaration in enumerate(entry["declarations"], 1):
            identity = declaration["id"]
            if identity in declarations or not identity.startswith("/".join(key) + "/"):
                raise ValueError(f"Invalid or duplicate overload ID: {identity}")
            declarations[identity] = entry, ordinal, declaration
    return entries, declarations


def index_native(registry):
    signatures = defaultdict(list)
    for kind, field in (("function", "signatures"), ("method", "methods")):
        for row in registry[field]:
            signature = {**row, "kind": kind}
            signature["id"] = f"native/{kind}/{row['name']}/{fingerprint(signature)[:20]}"
            if signature not in signatures[(kind, row["name"])]:
                signatures[(kind, row["name"])].append(signature)
    for kind in ("variable", "constant", "type", "field"):
        for name in sorted(set(registry[f"{kind}s"])):
            signatures[(kind, name)].append({"id": f"native/{kind}/{name}", "kind": kind, "name": name})
    return dict(signatures)


def variadic(parameter):
    return "..." in parameter["name"]


def contract_parameters(declaration):
    return [parameter for parameter in declaration.get("parameters", []) if not variadic(parameter)]


def collection_type(value):
    parsed = parse_types(value)
    if len(parsed) != 1:
        return None
    return re.fullmatch(r"(array|matrix|map)<([^<>]+)>", parsed[0].kind)


def generic_arguments(entry, observed):
    """Resolve an explicitly chosen template, or the collection argument at slot one."""
    is_constructor = entry["kind"] == "constructor"
    first = observed["name"] if is_constructor else next(iter(observed["arguments"]), "")
    collection = collection_type(first.replace(".new<", "<") if is_constructor else first)
    if collection and receiver_family(entry["name"]).split(".", 1)[0] == collection[1]:
        return collection[1], collection[2].split(",")
    return None


def resolve_generic(description, name, generic):
    if generic is None:
        return description
    family, types = generic
    if len(types) == 1:
        for role in (f"<{family}_type>", f"<type of the {family}'s elements>"):
            description = description.replace(role, types[0])
        # For array.get etc. the return is the element; array.copy returns the collection.
        description = description.replace(f"{family}<type>", f"{family}<{types[0]}>")
        return description.replace("<type>", types[0])
    if family == "map" and len(types) == 2:
        key, value = types
        return (description.replace("<value_type>", value).replace("<key_type>", key)
                .replace("<type of the map's elements>", key if name == "key" else value)
                .replace("map<keyType, valueType>", f"map<{key},{value}>"))
    return description


def return_contract(declaration, generic):
    statements = declaration.get("syntax", [])
    selected = [syntax.rsplit(" → ", 1)[-1] for syntax in statements if " → " in syntax]
    declared = declaration.get("returns", [])
    if generic and selected:
        resolved = [resolve_generic(value, None, generic) for value in selected]
        if resolved != selected:
            return resolved
    return declared or selected


def compare_signatures(declaration, native, aliases):
    """Keep each candidate's binding differences. Never union parameter sets."""
    parameters = contract_parameters(declaration)
    names = [aliases.get(p["name"], p["name"]) for p in parameters]
    required = {aliases.get(p["name"], p["name"]) for p in parameters if p["required"]}
    reference_vararg = any(variadic(p) for p in declaration.get("parameters", []))
    options = []
    for candidate in native:
        candidate_names = candidate.get("parameters", [])
        supported = set(candidate_names) - set(candidate.get("unsupported", []))
        # A variadic tail does not satisfy missing fixed parameters on either signature.
        missing = [n for n in names if n not in supported]
        native_required = set(candidate.get("required_names", candidate_names[:candidate.get("required", 0)]))
        extra_required = [] if reference_vararg and candidate.get("vararg") else sorted(native_required - required)
        wrong_positions = [] if reference_vararg or candidate.get("vararg") else [
            name for i, name in enumerate(names) if name in supported and candidate_names.index(name) != i
        ]
        requested_receivers = declaration.get("receiver", [])
        receiver = candidate.get("receiver")
        incompatible_receiver = bool(requested_receivers and receiver and
                                     not any(receiver_family(t) == receiver_family(receiver) for t in requested_receivers))
        options.append({
            "id": candidate["id"], "missing": missing, "required_locally": extra_required,
            "position_mismatch": wrong_positions, "variadic_mismatch": bool(reference_vararg and not candidate.get("vararg")),
            "receiver_mismatch": incompatible_receiver,
            "reference_min": len(required), "native_min": candidate.get("required", 0),
            "reference_max": None if reference_vararg else len(names),
            "native_max": ((len(candidate_names) + candidate["variadic_limit"]) if "variadic_limit" in candidate
                           else None if candidate.get("vararg") else len(candidate_names)),
        })
    return sorted(options, key=lambda c: (sum(len(c[k]) for k in ("missing", "required_locally", "position_mismatch")) +
                                          c["variadic_mismatch"] + c["receiver_mismatch"], c["id"]))


def receiver_family(value):
    return value.split()[-1].split("<")[0]


@dataclass(frozen=True)
class TypeSpec:
    kind: str
    qualifier: str | None = None


def parse_types(description):
    qualification, space, body = description.strip().partition(" ")
    qualifier = qualification if qualification in QUALIFIERS else None
    if not qualifier:
        body = description.strip()
    if body.startswith("any ") and body.endswith(" type"):
        return [TypeSpec(body[4:-5] + "<>", qualifier)] if body[4:-5] in {"array", "map", "matrix"} else []
    if body.startswith("tuple ") or body.startswith("<"):
        return []
    tokens = re.findall(r"[\w.]+(?:<[\w./, ]*>)?", body)
    if "/".join(tokens) != body:
        return []
    types = []
    for token in tokens:
        generic, sep, parts = token.partition("<")
        if sep and "/" in parts and "," not in parts:
            types.extend(TypeSpec(f"{generic}<{t}>", qualifier) for t in parts[:-1].split("/"))
        else:
            types.append(TypeSpec(TYPE_ALIASES.get(token, token).replace(", ", ","), qualifier))
    return types


def accepts(expected, actual, exact_qualifier=False, promote=True):
    if expected.kind.endswith("<>"):
        kind_ok = actual.kind.startswith(expected.kind[:-1])
    else:
        kind_ok = actual.kind == expected.kind or (promote and actual.kind == "int" and expected.kind == "float")
    if not kind_ok:
        return False
    if expected.qualifier is None or expected.kind == "void":
        return True
    if actual.qualifier is None:
        return False
    if exact_qualifier:
        return expected.qualifier == actual.qualifier
    return QUALIFIERS.index(actual.qualifier) <= QUALIFIERS.index(expected.qualifier)


def observed_type(expected, actual, *, result=False):
    """Return None when the official machine contract is too underspecified to check."""
    forms = [t for description in expected for t in parse_types(description)]
    observed = parse_types(actual)
    if not forms or len(observed) != 1 or observed[0].kind == "unknown":
        return None
    # Structs/collections have a fixed series qualifier. Some manual rows omit that qualifier.
    return any(accepts(form, observed[0], exact_qualifier=result, promote=not result) for form in forms)
