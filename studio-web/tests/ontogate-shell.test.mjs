// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import ts from "typescript";

const HTML_CSP_PATTERN =
  /^default-src 'self'; script-src 'self' 'nonce-([A-Za-z0-9+/]{16,}={0,2})'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'$/;

async function render(path = "/", extraHeaders = {}) {
  const workerUrl = new URL("../dist/server/index.js", import.meta.url);
  workerUrl.searchParams.set("test", `${process.pid}-${Date.now()}`);
  const { default: worker } = await import(workerUrl.href);
  return worker.fetch(
    new Request(`http://localhost${path}`, {
      headers: { accept: "text/html", ...extraHeaders },
    }),
    { ASSETS: { fetch: async () => new Response("Not found", { status: 404 }) } },
    { waitUntil() {}, passThroughOnException() {} },
  );
}

test("renders clean English OntoGate 6-stage golden-path shell on root route", async () => {
  const response = await render("/", { "content-security-policy": "script-src 'nonce-attacker-spoof'" });
  assert.equal(response.status, 200);
  assert.equal(response.headers.get("x-content-type-options"), "nosniff");
  assert.equal(response.headers.get("x-frame-options"), "DENY");
  assert.equal(response.headers.get("referrer-policy"), "strict-origin-when-cross-origin");
  assert.equal(response.headers.get("permissions-policy"), "camera=(), geolocation=(), microphone=()");
  const csp = response.headers.get("content-security-policy") || "";
  const cspMatch = csp.match(HTML_CSP_PATTERN);
  assert.ok(cspMatch, `Expected per-request nonce CSP without script-src 'unsafe-inline', got: ${csp}`);
  const nonce = cspMatch[1];
  assert.notEqual(nonce, "attacker-spoof");
  assert.doesNotMatch(csp, /script-src[^;]*'unsafe-inline'/);
  const html = await response.text();
  const scriptTags = html.match(/<script\b[^>]*>/gi) || [];
  assert.ok(scriptTags.length > 0, "Expected SSR hydration script tags");
  for (const tag of scriptTags) {
    assert.ok(
      tag.includes(`nonce="${nonce}"`),
      `Expected every SSR <script> tag to carry matching nonce="${nonce}", got: ${tag}`,
    );
  }
  const secondResponse = await render("/");
  const secondCsp = secondResponse.headers.get("content-security-policy") || "";
  const secondMatch = secondCsp.match(HTML_CSP_PATTERN);
  assert.ok(secondMatch, `Expected second request nonce CSP, got: ${secondCsp}`);
  assert.notEqual(secondMatch[1], nonce, "Expected distinct per-request CSP nonces across HTML responses");
  assert.match(html, /<title>OntoGate · Governed Ontology Workbench<\/title>/i);
  assert.match(html, /OntoGate Governed Ontology Engineering Workbench/);
  assert.match(html, /Create Governed Workspace/);
  assert.match(html, /Import Standard RDF/);
  assert.match(html, /Workspace &amp; Quickstart/);
  assert.match(html, /Ontology Studio/);
  assert.match(html, /Document Evidence/);
  assert.match(html, /Data Materialization/);
  assert.match(html, /Quality &amp; Releases/);
  assert.match(html, /SPARQL &amp; MCP Runtime/);
  assert.match(html, /aria-live="polite"/);
  assert.match(html, /aria-live="assertive"/);
  assert.doesNotMatch(html, /itu-review|app-portal|[\u4e00-\u9fff]|One-Click Demo/);
});

test("renders login skip link targeting #og-login-main", async () => {
  const response = await render("/login");
  assert.equal(response.status, 200);
  const html = await response.text();
  assert.match(html, /href="#og-login-main"/);
  assert.match(html, /id="og-login-main"/);
});

for (const route of [
  "/ontology",
  "/documents",
  "/materializations",
  "/data-sources",
  "/mappings",
  "/quality",
  "/releases",
  "/runtime",
  "/model-connections",
  "/login",
]) {
  test(`renders golden-path route ${route} with HTTP 200`, async () => {
    const response = await render(route);
    assert.equal(response.status, 200);
    const html = await response.text();
    assert.match(html, /OntoGate/);
  });
}

test("Stage 06 runtime MCP config snippet aligns with @ontogate-workbench/mcp-server environment contract", async () => {
  const source = await readFile(new URL("../app/runtime/runtime-page.tsx", import.meta.url), "utf8");
  assert.match(source, /PLATFORM_API_URL:/);
  assert.match(source, /MCP_SOLUTION_ID:/);
  assert.match(source, /MCP_ACTOR_ID:/);
  assert.doesNotMatch(source, /ONTOLOGY_SOLUTION_ID|ONTOLOGY_ACTOR_ID/);
});

test("hasStrongRtlLead detects leading Arabic/Hebrew labels while ignoring quotes, digits, and punctuation", async () => {
  const metricsSource = await readFile(new URL("../app/lib/svg-text-metrics.ts", import.meta.url), "utf8");
  const transpiled = ts.transpileModule(metricsSource, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const { hasStrongRtlLead } = await import(
    `data:text/javascript;base64,${Buffer.from(transpiled).toString("base64")}`
  );
  assert.equal(hasStrongRtlLead("جهاز التشخيص الطبي…"), true);
  assert.equal(hasStrongRtlLead('"جهاز التشخيص…"'), true);
  assert.equal(hasStrongRtlLead("  123 - جهاز طبي"), true);
  assert.equal(hasStrongRtlLead("מכשיר רפואי…"), true);
  assert.equal(hasStrongRtlLead("جهاز (Device)"), true);
  assert.equal(hasStrongRtlLead("Device (جهاز)"), false);
  assert.equal(hasStrongRtlLead("sensor1.hasLabel"), false);
  assert.equal(hasStrongRtlLead("医疗设备…"), false);
  assert.equal(hasStrongRtlLead("123456"), false);
  assert.equal(hasStrongRtlLead(""), false);
});

test("truncateByVisualUnits preserves word-aligned boundaries before whitespace and sanitizeExportSvgTitle strips UI click copy", async () => {
  const metricsSource = await readFile(new URL("../app/lib/svg-text-metrics.ts", import.meta.url), "utf8");
  const transpiled = ts.transpileModule(metricsSource, {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const { sanitizeExportSvgTitle, truncateByVisualUnits } = await import(
    `data:text/javascript;base64,${Buffer.from(transpiled).toString("base64")}`
  );
  assert.equal(truncateByVisualUnits("Biomedical Telemetry Device", 22), "Biomedical Telemetry…");
  assert.equal(truncateByVisualUnits("Biomedical Telemetry Sensor", 16), "Biomedical…");
  assert.equal(truncateByVisualUnits("ShortWord-AnotherLongWord", 11), "ShortWord…");
  assert.equal(
    sanitizeExportSvgTitle("Biomedical Sensor (Class) — click to inspect https://example.org/ont#Sensor"),
    "Biomedical Sensor (Class)",
  );
  assert.equal(
    sanitizeExportSvgTitle("Sensor — subClassOf → Device"),
    "Sensor — subClassOf → Device",
  );
  const canvasSource = await readFile(new URL("../app/ontology/ontology-topology-canvas.tsx", import.meta.url), "utf8");
  assert.match(canvasSource, /sanitizeExportSvgTitle\(/);
});

test("all 28 natural-language inputs and search boxes across 9 routes declare dir='auto'", async () => {
  const expectedByFile = [
    ["../app/workspace-overview.tsx", ["og-ws-name", "og-ws-goal", "og-ws-cq", "og-ws-cq-criteria", "og-ws-filter", "og-member-display-name"]],
    ["../app/mappings/mappings-page.tsx", ["map-selector-filter"]],
    ["../app/data-sources/data-sources-page.tsx", ["ds-name", "ds-description"]],
    ["../app/materializations/materializations-page.tsx", ["mat-plan-name"]],
    ["../app/model-connections/model-connections-page.tsx", ["og-mc-name"]],
    [
      "../app/quality/quality-page.tsx",
      [
        "og-cq-question",
        "og-cq-criteria",
        "og-cap-test-name",
        "og-cap-input",
        "og-cap-expected",
        "og-qpolicy-name",
        "og-qpolicy-desc",
        "og-waiver-reason",
        "og-waiver-decision-reason",
      ],
    ],
    ["../app/releases/releases-page.tsx", ["og-review-rationale"]],
    ["../app/runtime/runtime-page.tsx", ["og-rt-tool-desc", "og-rt-review-note", "inputId"]],
    ["../app/login/page.tsx", ["og-login-org-name", "og-login-display-name", "og-accept-invite-name", "og-invite-name"]],
  ];

  for (const [relPath, expectedIds] of expectedByFile) {
    const src = await readFile(new URL(relPath, import.meta.url), "utf8");
    const sf = ts.createSourceFile(relPath, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
    const dirById = new Map();
    const visit = (node) => {
      if (ts.isJsxSelfClosingElement(node) || ts.isJsxOpeningElement(node)) {
        const tag = node.tagName.getText(sf);
        if (tag === "input" || tag === "textarea") {
          let idVal = null;
          let dirVal = null;
          for (const attr of node.attributes.properties) {
            if (!ts.isJsxAttribute(attr)) continue;
            const name = attr.name.text;
            if (name === "id" && attr.initializer) {
              idVal = ts.isStringLiteral(attr.initializer)
                ? attr.initializer.text
                : attr.initializer.getText(sf).replace(/^\{|\}$/g, "").trim();
            }
            if (name === "dir" && attr.initializer) {
              dirVal = ts.isStringLiteral(attr.initializer)
                ? attr.initializer.text
                : attr.initializer.getText(sf);
            }
          }
          if (idVal) dirById.set(idVal, dirVal);
        }
      }
      ts.forEachChild(node, visit);
    };
    visit(sf);
    for (const id of expectedIds) {
      assert.equal(dirById.get(id), "auto", `Expected ${relPath} input #${id} to set dir="auto"`);
    }
  }
});

test("/model-connections gates mutations on !caps.isOwner with an OWNER read-only banner", async () => {
  const source = await readFile(new URL("../app/model-connections/model-connections-page.tsx", import.meta.url), "utf8");
  assert.doesNotMatch(source, /!caps\.canModel/, "model-connections-page.tsx must not gate OWNER-only mutations on canModel");
  const ownerGuards = source.match(/!caps\.isOwner/g) || [];
  assert.ok(ownerGuards.length >= 6, `Expected banner + fieldset + Edit/Test/Archive !caps.isOwner guards, found ${ownerGuards.length}`);
  assert.match(source, /OWNER.*required to register, edit, test, or archive/i);
});

test("mobile topology canvas uses .og-svg-scroll-frame with >=480px min-width, hover states, and accessible policy checkboxes", async () => {
  const canvasSource = await readFile(new URL("../app/ontology/ontology-topology-canvas.tsx", import.meta.url), "utf8");
  const qualitySource = await readFile(new URL("../app/quality/quality-page.tsx", import.meta.url), "utf8");
  const cssSource = await readFile(new URL("../app/globals.css", import.meta.url), "utf8");

  assert.match(canvasSource, /className="og-svg-scroll-frame"/);
  assert.match(cssSource, /\.og-svg-scroll-frame\s*\{[^}]*overflow-x:\s*auto;/s);
  const minWidthMatch = cssSource.match(/\.og-svg-canvas\s*\{[^}]*min-width:\s*(\d+)px;/s);
  assert.ok(minWidthMatch && Number(minWidthMatch[1]) >= 480, "Expected .og-svg-canvas min-width >= 480px for WCAG 2.2 SC 2.5.8");
  assert.match(cssSource, /\.og-svg-node-glyphs\s+g\[role="button"\]:hover/);
  assert.match(cssSource, /\.og-svg-node-labels\s+g\s*\{[^}]*cursor:\s*pointer;/s);
  assert.match(cssSource, /\.og-svg-node-labels\s+g:hover/);

  assert.match(qualitySource, /className="og-checkbox-target"[\s\S]*?id=\{`og-qrule-en-\$\{rowId\}`\}/);
  const chkMinW = cssSource.match(/\.og-checkbox-target\s*\{[^}]*min-width:\s*(\d+)px;/s);
  const chkMinH = cssSource.match(/\.og-checkbox-target\s*\{[^}]*min-height:\s*(\d+)px;/s);
  assert.ok(chkMinW && Number(chkMinW[1]) >= 24, "Expected .og-checkbox-target min-width >= 24px");
  assert.ok(chkMinH && Number(chkMinH[1]) >= 24, "Expected .og-checkbox-target min-height >= 24px");
});

test("SSR generateMetadata falls back safely on malformed X-Forwarded-Host and Host headers without dropping title or OpenGraph tags", async () => {
  const response = await render("/", {
    "x-forwarded-host": "bad host:::invalid",
    "x-forwarded-proto": "javascript",
  });
  assert.equal(response.status, 200);
  const html = await response.text();
  assert.match(html, /<title>OntoGate · Governed Ontology Workbench<\/title>/i);
  assert.match(html, /property="og:title"/i);
  assert.match(html, /property="og:description"/i);
});
