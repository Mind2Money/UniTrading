import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { runInNewContext } from "node:vm";

const assetRoot = "https://static.tradingview.com/static/bundles/";
const englishAssets = [
    ["en.41280.071aea14315cb3dea680.js", "2a2de70a652d5f747b46ed75e7f46dd9226087fab939bc08913d301a9b20a73a"],
    ["en.67754.33ad39a47727e87feeb3.js", "703ed1f8af066c93ff18226eeeb4508fa1bdf0a066a405f06e9e568d30af5860"],
    ["en.66605.5fe19dfae863c7f72cf9.js", "73c5d2749a125758d6301b9f503da70ecfca1fc38e9cae65431082d7e3cd17dc"],
    ["en.77164.d7112bd48ab7709da68f.js", "90324591b42054f364cf56b7d2de45a7655ef489cbc7f284a3cc0e8716d4ec34"],
];
const source = {
    language: "Pine Script",
    version: 6,
    manual: "https://www.tradingview.com/pine-script-reference/v6/",
    bundle: "https://static.tradingview.com/static/bundles/11967.d7098e74d419784b9397.js",
    sha256: "76c14ba933633be5af4e7d48127d5d6df695e478e9aaaa4e55e8836c09bed129",
    retrieved: "2026-12-09",
    english_assets: englishAssets.map(([file, sha256]) => ({ url: assetRoot + file, sha256 })),
};
const [input, output, extractedAt = new Date().toISOString()] = process.argv.slice(2);
if (!input || !output || Number.isNaN(Date.parse(extractedAt))) {
    throw new Error("Usage: node scripts/extract-pine-v6-reference.mjs <official-bundle.js beside its English assets> <reference.json> [extracted-at-UTC]");
}
source.extracted_at = new Date(extractedAt).toISOString();
function checkedBundle(path, expected) {
    const bytes = readFileSync(path);
    if (createHash("sha256").update(bytes).digest("hex") !== expected) {
        throw new Error("Bundle differs from the pinned reference: " + path);
    }
    return bytes.toString("utf8");
}
const bundles = [checkedBundle(input, source.sha256), ...englishAssets.map(([file, sha256]) =>
    checkedBundle(join(dirname(input), file), sha256))];

// Read documentation and English descriptions in a sandbox. Only API facts are exported.
const docs = runInNewContext(bundles.join("\n") + `
;(() => {
    const modules = Object.assign({}, ...self.webpackChunktradingview.map(chunk => chunk[1]));
    const exports = {};
    const translation = id => {
        if (id === 93738) return { t: (key, options, words) => Array.isArray(words) ? words[0] : words };
        if (!modules[id]) return "";
        const module = { exports: {} };
        modules[id](module, module.exports, translation);
        return module.exports;
    };
    translation.r = () => {};
    translation.d = (target, definitions) => {
        Object.defineProperty(target, "default", { get: definitions.default });
    };
    modules[211967]({}, exports, translation);
    return exports.default;
})()`, { self: {} }, { timeout: 5_000, contextCodeGeneration: { strings: false, wasm: false } });

const entries = new Map();
const duplicateDeclarations = new Map();
function digest(value) {
    return createHash("sha256").update(JSON.stringify(value)).digest("hex");
}
function record(kind, name, detail) {
    const key = kind + "\u0000" + name;
    const scope = name === "strategy" || name.startsWith("strategy.") || name === "@strategy_alert_message" ? "strategy" : "indicator";
    if (!entries.has(key)) entries.set(key, { kind, name, scope, declarations: [] });
    // This fingerprint is independent of catalog and overload ordering. Argument order is significant.
    const identity = {
        type: detail.type ?? null, template: detail.template ?? null,
        receiver: [...(detail.receiver ?? [])].sort(), returns: [...(detail.returns ?? [])].sort(),
        parameters: (detail.parameters ?? []).map(({ name, required, type, allowed }) =>
            ({ name, required, type, allowed: [...allowed].sort() })),
        syntax: [...(detail.syntax ?? [])].sort(),
    };
    const id = `${kind}/${name}/${digest(identity).slice(0, 20)}`;
    const occurrence = (duplicateDeclarations.get(id) ?? 0) + 1;
    duplicateDeclarations.set(id, occurrence);
    entries.get(key).declarations.push({ id: occurrence === 1 ? id : `${id}/${occurrence}`, ...detail });
}

const sections = {
    annotations: "annotation", constants: "constant", functions: "function", keywords: "keyword",
    methods: "method", operators: "operator", types: "type", variables: "variable",
};
const optionalProse = /\boptional(?:\.| parameter\b| argument\b)/i;
const defaultLiteral = /\bdefault(?: value)? is (false|true|zero|-?\d+(?:\.\d+)?)(?=[\s.,]|$)/i;
const oneArgument = /\bone arg version:\s.*?uses (high|low) as\b/i;
let proseOverloads = 0;
let clarifiedParameters = 0;
for (const [section, kind] of Object.entries(sections)) {
    const items = docs[section];
    if (!Array.isArray(items) || !items.length) throw new Error("Reference section is empty: " + section);
    const siblingShapes = new Map();
    for (const item of items) {
        const name = item.originalName ?? item.name;
        if (!siblingShapes.has(name)) siblingShapes.set(name, new Set());
        if (item.args) siblingShapes.get(name).add(item.args.map(arg => arg.name).join("|"));
    }
    for (const item of items) {
        const name = item.originalName ?? item.name;
        const constructor = kind === "function" && /(?:\.new(?:<[^>]+>)?$|^array\.new_|^chart\.point\.)/.test(name);
        const detail = {};
        if (item.type) detail.type = item.type;
        if (item.thisType) detail.receiver = item.thisType;
        if (item.template) detail.template = item.template;
        if (item.returnedTypes) detail.returns = item.returnedTypes;
        if (item.args || kind === "function" || kind === "method") {
            const parameters = item.args ?? [];
            detail.parameters = parameters.map((parameter, index) => {
                const description = String(parameter.desc ?? "");
                const inProse = optionalProse.test(description);
                const shorterShape = parameters.filter((_, i) => i !== index).map(arg => arg.name).join("|");
                const ownOverload = inProse && siblingShapes.get(name).has(shorterShape);
                const requiresSession = /^(time|time_close)$/.test(name) && parameter.name === "session" &&
                    parameters.some(arg => arg.name === "timezone");
                const required = Boolean(parameter.required) && (!inProse || ownOverload || requiresSession);
                const fact = {
                    name: parameter.name, required, type: parameter.displayType ?? parameter.type ?? "",
                    allowed: parameter.allowedTypeIDs ?? [],
                };
                if (inProse) {
                    fact.optional_in_prose = true;
                    fact.prose_sha256 = digest(description);
                    fact.required_in_bundle = Boolean(parameter.required);
                    if (fact.required_in_bundle && !required) clarifiedParameters++;
                }
                const literal = defaultLiteral.exec(description)?.[1]?.toLowerCase();
                if (literal !== undefined) fact.default_literal = literal === "zero" ? "0" : literal;
                return fact;
            });
        }
        if (item.syntax) detail.syntax = item.syntax;
        record(constructor ? "constructor" : kind, name, detail);
        const single = item.remarks?.map(remark => oneArgument.exec(remark)).find(Boolean);
        if (kind === "function" && single && detail.parameters?.map(parameter => parameter.name).join("|") === "source|length") {
            record(kind, name, {
                syntax: [`${name}(length) → ${detail.returns[0]}`], returns: detail.returns,
                parameters: [detail.parameters[1]], from_remarks: { source: single[1], prose_sha256: digest(single.input) },
            });
            proseOverloads++;
        }
        for (const field of item.fields ?? []) record("field", name + "." + field.name, { type: field.type });
    }
}

const ordered = Array.from(entries.keys()).sort().map(key => entries.get(key));
source.prose_overloads = proseOverloads;
source.clarified_parameters = clarifiedParameters;
source.content_sha256 = digest(ordered);
writeFileSync(output, '{"source":' + JSON.stringify(source) + ',\n"entries":[\n' +
    ordered.map(value => JSON.stringify(value)).join(",\n") + '\n]}\n');
console.log(ordered.length + " API entries in " + output);
