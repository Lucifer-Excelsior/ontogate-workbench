// SPDX-License-Identifier: Apache-2.0
import test from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { API_SOURCE_ENTRIES, WEB_SOURCE_ENTRIES, fingerprint } from "../scripts/lib/source-fingerprint.mjs";

const root = fileURLToPath(new URL("..", import.meta.url));

test("release source fingerprints are deterministic and cover separate API/Web surfaces", () => {
  const webFirst = fingerprint(root, WEB_SOURCE_ENTRIES);
  const webSecond = fingerprint(root, [...WEB_SOURCE_ENTRIES].reverse());
  const api = fingerprint(root, API_SOURCE_ENTRIES);
  assert.deepEqual(webFirst, webSecond);
  assert.equal(webFirst.algorithm, "sha256");
  assert.match(webFirst.value, /^[a-f0-9]{64}$/);
  assert.ok(webFirst.fileCount > 20);
  assert.ok(api.fileCount > 100);
  assert.notEqual(webFirst.value, api.value);
});
