// SPDX-License-Identifier: Apache-2.0
import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import ts from "typescript";

const source = await readFile(new URL("../app/model-connections/provider-presets.ts", import.meta.url), "utf8");
const code = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.ESNext } }).outputText;
const { PROVIDERS, providerPreset, connectionTestSucceeded } = await import(`data:text/javascript;base64,${Buffer.from(code).toString("base64")}`);
test("official providers keep distinct endpoints, protocols and credential references", () => {
  assert.equal(providerPreset("OPENAI").endpoint, "https://api.openai.com/v1");
  assert.equal(providerPreset("ANTHROPIC").endpoint, "https://api.anthropic.com/v1");
  assert.equal(providerPreset("OPENAI").alias, "OPENAI_API_KEY");
  assert.equal(providerPreset("ANTHROPIC").alias, "ANTHROPIC_API_KEY");
  assert.match(providerPreset("ANTHROPIC").protocol, /Native Messages API/);
  assert.equal(providerPreset("OPENAI").model, "");
  assert.equal(providerPreset("ANTHROPIC").model, "");
  assert.equal(new Set(PROVIDERS.map(provider => provider.value)).size, PROVIDERS.length);
});
test("all existing provider modes remain available", () => {
  for (const kind of ["OPENAI_COMPATIBLE", "DASHSCOPE_COMPATIBLE", "OLLAMA_COMPATIBLE", "LOCAL_DETERMINISTIC"]) assert.ok(providerPreset(kind));
  assert.equal(providerPreset("UNKNOWN"), undefined);
});
test("connection tests use backend success enum, not a fabricated PASSED status", () => {
  assert.equal(connectionTestSucceeded("SUCCEEDED"), true);
  for (const status of ["PASSED", "FAILED", "", "ARCHIVED"]) assert.equal(connectionTestSucceeded(status), false);
});
