// SPDX-License-Identifier: Apache-2.0
import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import ts from "typescript";

const source = await readFile(new URL("../app/lib/platform-api.ts", import.meta.url), "utf8");
const code = ts.transpileModule(source, {
  compilerOptions: {
    module: ts.ModuleKind.ESNext,
    target: ts.ScriptTarget.ES2022,
  },
}).outputText;

const { localizedDiagnostic } = await import(
  `data:text/javascript;base64,${Buffer.from(code).toString("base64")}`
);

test("localizedDiagnostic preserves HTTP 422 SHACL/OWL semantic violations verbatim without false network/auth/404/TLS prefixes", () => {
  const cases = [
    "SHACL Violation on :GatewayConfig (:timeoutSeconds): Value must be >= 1",
    "SHACL Violation on :ServicePolicy (:authentication): Required property missing",
    "SHACL Violation on :DeviceRecord (:serialCode): Referenced target class not found in active graph",
    "SHACL Violation on :Certificate (:issuer): Literal must match X.509 pattern",
    "OWL 2 EL gate rejected unsupported axiom on :Profile401 / :Node404",
  ];

  for (const raw of cases) {
    assert.equal(localizedDiagnostic(raw, "Fallback", 422), raw);
  }
  assert.equal(localizedDiagnostic("   ", "Custom fallback", 422), "Custom fallback");
});

test("localizedDiagnostic still maps transport timeouts (status 0 / 504), TLS errors, HTTP 403, and SoD blocks", () => {
  assert.match(
    localizedDiagnostic("Gateway timeout after 30s", "Fallback", 504),
    /^Request timed out\. Verify network connectivity/,
  );
  assert.match(
    localizedDiagnostic("Request timed out while contacting backend", "Fallback", 0),
    /^Request timed out\. Verify network connectivity/,
  );
  assert.match(
    localizedDiagnostic("PKIX certificate handshake failed", "Fallback", 502),
    /^TLS verification failed\./,
  );
  assert.match(
    localizedDiagnostic("MODELER role required", "Fallback", 403),
    /^Permission denied \(HTTP 403\):/,
  );
  assert.match(
    localizedDiagnostic("Submitter cannot approve own revision", "Fallback", 422),
    /^Separation of Duties \(SoD\) policy blocked this action:/,
  );
});
