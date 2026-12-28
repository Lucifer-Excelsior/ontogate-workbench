#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
const apiBase = process.env.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1";
const webBase = process.env.STUDIO_WEB_BASE_URL || "http://127.0.0.1:3100";
const timeoutMs = Number(process.env.LOCAL_CHECK_TIMEOUT_MS || 5000);

const routes = [
  "/",
  "/ontology",
  "/documents",
  "/data-sources",
  "/mappings",
  "/materializations",
  "/quality",
  "/releases",
  "/runtime",
  "/model-connections",
  "/login",
];

async function probeApiHealth() {
  const healthUrl = `${apiBase}/health`;
  const readyUrl = `${apiBase}/health/ready`;
  const started = performance.now();
  try {
    const [healthRes, readyRes] = await Promise.all([
      fetch(healthUrl, { signal: AbortSignal.timeout(timeoutMs) }),
      fetch(readyUrl, { signal: AbortSignal.timeout(timeoutMs) }),
    ]);
    const healthBody = healthRes.ok ? await healthRes.json() : null;
    let readyBody = null;
    try {
      readyBody = await readyRes.json();
    } catch {
      readyBody = null;
    }
    const healthOk = healthRes.ok && healthBody?.status === "ok";
    const readyOk = readyRes.ok && readyBody?.status === "READY";
    const passed = healthOk && readyOk;
    return {
      label: "api-health",
      url: readyUrl,
      status: readyRes.status,
      healthStatus: healthRes.status,
      readinessStatus: readyBody?.status ?? null,
      service: healthBody?.service ?? null,
      components: readyBody?.components
        ? Object.fromEntries(Object.entries(readyBody.components).map(([k, v]) => [k, v?.status ?? "UNKNOWN"]))
        : null,
      durationMs: Math.round((performance.now() - started) * 10) / 10,
      passed,
    };
  } catch (error) {
    return {
      label: "api-health",
      url: readyUrl,
      status: 0,
      durationMs: Math.round((performance.now() - started) * 10) / 10,
      passed: false,
      error: error instanceof Error ? error.message : String(error),
    };
  }
}

async function probeWebRoute(route) {
  const url = `${webBase}${route}`;
  const started = performance.now();
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
    const html = response.ok ? await response.text() : "";
    const cjkCount = (html.match(/[\u4e00-\u9fff]/g) || []).length;
    return {
      label: `web:${route}`,
      url,
      status: response.status,
      cjkCount,
      durationMs: Math.round((performance.now() - started) * 10) / 10,
      passed: response.ok && cjkCount === 0,
    };
  } catch (error) {
    return {
      label: `web:${route}`,
      url,
      status: 0,
      durationMs: Math.round((performance.now() - started) * 10) / 10,
      passed: false,
      error: error instanceof Error ? error.message : String(error),
    };
  }
}

const results = await Promise.all([
  probeApiHealth(),
  ...routes.map((route) => probeWebRoute(route)),
]);
const failed = results.filter((result) => !result.passed);
const evidence = {
  status: failed.length === 0 ? "PASS" : "FAIL",
  checkedAt: new Date().toISOString(),
  apiBase,
  webBase,
  routeCount: routes.length,
  passed: results.length - failed.length,
  failed: failed.length,
  results,
};

console.log(JSON.stringify(evidence, null, 2));
if (failed.length > 0) process.exitCode = 1;
