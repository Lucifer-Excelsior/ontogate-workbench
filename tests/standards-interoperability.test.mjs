// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";

test("OpenAPI 3.1.0 contract is valid and contains zero removed OAS 3.0 nullable: true properties", async () => {
  const openapi = await readFile(new URL("../contracts/platform-api.openapi.yaml", import.meta.url), "utf8");
  assert.match(openapi, /^openapi:\s*3\.1\.0\b/m);
  assert.equal(/nullable:\s*true/.test(openapi), false, "OpenAPI 3.1.0 must use type: [T, 'null'], not OAS 3.0 nullable: true");
  assert.match(openapi, /governanceTier:/);
  assert.match(openapi, /enforceGate/);
});

test("Semantic ChangeSet 0.1 schema covers all 14 backend ChangeSet operations", async () => {
  const schema = JSON.parse(await readFile(new URL("../contracts/semantic-changeset.schema.json", import.meta.url), "utf8"));
  const ops = schema.$defs.operation.properties.op.enum;
  for (const op of [
    "createEntity", "deprecateEntity", "renameIri", "copyEntity", "moveClass", "mergeEntity",
    "setAnnotation", "removeAnnotation", "addAxiom", "removeAxiom", "addShape", "removeShape",
    "setOntologyImports", "importRdfModule",
  ]) {
    assert.ok(ops.includes(op), `semantic-changeset.schema.json missing op: ${op}`);
  }
});

test("W3C standards interoperability fixtures and bi-temporal vocabulary exist and are non-empty", async () => {
  const requiredFiles = [
    "../vocab/ontogate-bitemporal.ttl",
    "../examples/interop/graph.ttl",
    "../examples/interop/graph.rdf",
    "../examples/interop/graph.nt",
    "../examples/interop/graph.jsonld",
    "../examples/interop/shapes.ttl",
    "../examples/interop/query.rq",
  ];
  for (const rel of requiredFiles) {
    const text = await readFile(new URL(rel, import.meta.url), "utf8");
    assert.ok(text.trim().length > 50, `Expected non-empty standards fixture: ${rel}`);
  }
  const jsonld = JSON.parse(await readFile(new URL("../examples/interop/graph.jsonld", import.meta.url), "utf8"));
  assert.ok(jsonld["@context"] || jsonld["@graph"] || jsonld["@id"], "graph.jsonld must be valid JSON-LD");
});

test("docs/w3id/.htaccess enforces RFC 9110 Accept content negotiation and q=0 exclusion without PCRE backtracking bypasses", async () => {
  const htaccess = await readFile(new URL("../docs/w3id/.htaccess", import.meta.url), "utf8");
  const rules = [];
  let pendingConds = [];
  for (const rawLine of htaccess.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const condMatch = line.match(/^RewriteCond\s+%\{HTTP_ACCEPT\}\s+(!)?(\S+)(?:\s+\[([^\]]+)\])?$/);
    if (condMatch) {
      const negated = Boolean(condMatch[1]);
      const pattern = condMatch[2];
      const flags = (condMatch[3] || "").split(",").includes("NC") ? "i" : "";
      pendingConds.push({ negated, regex: new RegExp(pattern, flags) });
      continue;
    }
    const ruleMatch = line.match(/^RewriteRule\s+(\S+)\s+(\S+)(?:\s+\[([^\]]+)\])?$/);
    if (ruleMatch) {
      rules.push({
        conds: pendingConds,
        regex: new RegExp(ruleMatch[1]),
        target: ruleMatch[2],
      });
      pendingConds = [];
    }
  }
  assert.ok(rules.length >= 10, `Expected parsed w3id RewriteRules, got ${rules.length}`);

  function evaluateHtaccess(relPath, acceptHeader) {
    for (const rule of rules) {
      const m = relPath.match(rule.regex);
      if (!m) continue;
      const condsOk = rule.conds.every(({ negated, regex }) => {
        const hit = regex.test(acceptHeader);
        return negated ? !hit : hit;
      });
      if (!condsOk) continue;
      return rule.target.replace(/\$1/g, m[1] || "");
    }
    return null;
  }

  const HTML_BT = "https://github.com/Lucifer-Excelsior/ontogate-workbench/blob/v1.0.0/docs/ARCHITECTURE.md#5-fair-bi-temporal--provenance-rdf-vocabularies-httpsw3idorgontogate-workbenchns";
  const TTL_BT = "https://raw.githubusercontent.com/Lucifer-Excelsior/ontogate-workbench/v1.0.0/vocab/ontogate-bitemporal.ttl";
  const RDF_BT = "https://raw.githubusercontent.com/Lucifer-Excelsior/ontogate-workbench/v1.0.0/vocab/ontogate-bitemporal.rdf";
  const JLD_BT = "https://raw.githubusercontent.com/Lucifer-Excelsior/ontogate-workbench/v1.0.0/vocab/ontogate-bitemporal.jsonld";
  const JLD_PR = "https://raw.githubusercontent.com/Lucifer-Excelsior/ontogate-workbench/v1.0.0/vocab/ontogate-provenance.jsonld";

  const cases = [
    ["ns/bitemporal", "text/turtle", TTL_BT],
    ["ns/bitemporal", "application/x-turtle", TTL_BT],
    ["ns/bitemporal", "application/rdf+xml", RDF_BT],
    ["ns/bitemporal", "application/ld+json", JLD_BT],
    ["ns/bitemporal", "text/html", HTML_BT],
    ["ns/bitemporal", "application/xhtml+xml", HTML_BT],
    ["ns/bitemporal", "text/html, application/xhtml+xml, application/xml;q=0.9, */*;q=0.8", HTML_BT],
    ["ns/bitemporal", "*/*", HTML_BT],
    ["ns/bitemporal", "", HTML_BT],
    ["ns/bitemporal", "text/turtle; q=0", HTML_BT],
    ["ns/bitemporal", "text/turtle;q=0", HTML_BT],
    ["ns/bitemporal", "text/turtle; q=0.000", HTML_BT],
    ["ns/bitemporal", "text/turtle; charset=utf-8; q=0", HTML_BT],
    ["ns/bitemporal", "text/turtle ; charset=utf-8 ; q = 0.0", HTML_BT],
    ["ns/bitemporal", "application/x-turtle; q=0", HTML_BT],
    ["ns/bitemporal", "application/rdf+xml; q=0", HTML_BT],
    ["ns/bitemporal", 'application/ld+json; profile="http://www.w3.org/ns/json-ld#expanded"; q=0', HTML_BT],
    ["ns/bitemporal", "application/rdf+xml; q=0, text/turtle", TTL_BT],
    ["ns/bitemporal", "application/rdf+xml; q=0, text/turtle; q=0.8", TTL_BT],
    ["ns/bitemporal", "text/html, text/turtle; q=0.5", HTML_BT],
    ["ns/bitemporal", "text/html; q=0.5, text/turtle", TTL_BT],
    ["ns/bitemporal", "text/html; q=0, text/turtle; q=0.5", TTL_BT],
    ["ns/bitemporal", "text/turtle; charset=utf-8; q=1.0", TTL_BT],
    ["ns/bitemporal", 'application/ld+json; profile="http://www.w3.org/ns/json-ld#compacted"; q=0.9', JLD_BT],
    ["ns/provenance/1.0.0", "text/turtle; q=0.0, application/ld+json; q=0.8", JLD_PR],
    ["ns/bitemporal.ttl", "text/html", TTL_BT],
  ];
  assert.equal(cases.length, 26);
  for (const [relPath, accept, expected] of cases) {
    assert.equal(
      evaluateHtaccess(relPath, accept),
      expected,
      `Accept="${accept}" on "${relPath}" must redirect to ${expected}`,
    );
  }
});
