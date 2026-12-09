import { createHash } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { runInNewContext } from "node:vm";

const source = {
    language: "Pine Script",
    version: 6,
    manual: "https://www.tradingview.com/pine-script-reference/v6/",
    bundle: "https://static.tradingview.com/static/bundles/11967.d7098e74d419784b9397.js",
    sha256: "76c14ba933633be5af4e7d48127d5d6df695e478e9aaaa4e55e8836c09bed129",
    retrieved: "2026-12-09",
};
const [input, output, extractedAt = new Date().toISOString()] = process.argv.slice(2);
if (!input || !output || Number.isNaN(Date.parse(extractedAt))) {
    throw new Error("Usage: node scripts/extract-pine-v6-reference.mjs <official-bundle.js> <reference.json> [extracted-at-UTC]");
}
source.extracted_at = new Date(extractedAt).toISOString();
const bundle = readFileSync(input);
if (createHash("sha256").update(bundle).digest("hex") !== source.sha256) {
    throw new Error("The bundle differs from the pinned reference. Review the new source before changing the pin.");
}

// Read the documentation module with inert translations. Store API facts only.
const docs = runInNewContext(bundle.toString("utf8") + `
;(() => {
    const modules = self.webpackChunktradingview[0][1];
    const exports = {};
    const translation = id => id === 93738 ? { t: () => "" } : "";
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
        parameters: (detail.parameters ?? []).map(parameter => ({ ...parameter, allowed: [...parameter.allowed].sort() })),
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
for (const [section, kind] of Object.entries(sections)) {
    const items = docs[section];
    if (!Array.isArray(items) || !items.length) throw new Error("Reference section is empty: " + section);
    for (const item of items) {
        const name = item.originalName ?? item.name;
        const constructor = kind === "function" && /(?:\.new(?:<[^>]+>)?$|^array\.new_|^chart\.point\.)/.test(name);
        const detail = {};
        if (item.type) detail.type = item.type;
        if (item.thisType) detail.receiver = item.thisType;
        if (item.template) detail.template = item.template;
        if (item.returnedTypes) detail.returns = item.returnedTypes;
        if (item.args || kind === "function" || kind === "method") {
            detail.parameters = (item.args ?? []).map(parameter => ({
                name: parameter.name,
                required: Boolean(parameter.required),
                type: parameter.displayType ?? parameter.type ?? "",
                allowed: parameter.allowedTypeIDs ?? [],
            }));
        }
        if ((kind === "function" || kind === "method") && item.syntax) detail.syntax = item.syntax;
        record(constructor ? "constructor" : kind, name, detail);
        for (const field of item.fields ?? []) record("field", name + "." + field.name, { type: field.type });
    }
}

const ordered = Array.from(entries.keys()).sort().map(key => entries.get(key));
source.content_sha256 = digest(ordered);
writeFileSync(output, '{"source":' + JSON.stringify(source) + ',\n"entries":[\n' +
    ordered.map(value => JSON.stringify(value)).join(",\n") + '\n]}\n');
console.log(ordered.length + " API entries in " + output);
