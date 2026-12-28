// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import http from "node:http";
import test from "node:test";
import { createMcpHttpServer, isAllowedOrigin, isAuthorized, isValidHostHeader, MAX_BODY_BYTES } from "../src/http.mjs";

async function withServer(config, fn) {
  const server = createMcpHttpServer(config);
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  try {
    await fn(`http://127.0.0.1:${port}`, server);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

test("Streamable HTTP /health and unknown-path 404 responses carry no-store and security headers", async () => {
  await withServer({ bearerToken: "", allowedOrigins: [] }, async (base) => {
    const res = await fetch(`${base}/health`);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("cache-control"), "no-store");
    const body = await res.json();
    assert.deepEqual(body, { status: "ok", service: "ontogate-mcp-server" });

    const missing = await fetch(`${base}/nonexistent`);
    assert.equal(missing.status, 404);
    assert.equal(missing.headers.get("cache-control"), "no-store");
    assert.equal(missing.headers.get("x-content-type-options"), "nosniff");
    assert.equal(missing.headers.get("x-frame-options"), "DENY");
  });
});

const STRONG_TOKEN = "secret-bearer-token-32-chars-min";
const ALT_STRONG_TOKEN = "top-secret-token-with-32-bytes!!";

test("Streamable HTTP rejects forged cross-origin and DNS-rebinding Origin/Host headers with HTTP 403", async () => {
  assert.equal(isAllowedOrigin(undefined), true);
  assert.equal(isAllowedOrigin("http://localhost:3100"), false);
  assert.equal(isAllowedOrigin("http://127.0.0.1:3100"), false);
  assert.equal(isAllowedOrigin("http://localhost:3100", ["http://localhost:3100"]), true);
  assert.equal(isAllowedOrigin("https://trusted.example", ["https://Trusted.Example:443/app"]), true);
  assert.equal(isAllowedOrigin("https://evil.example"), false);
  assert.equal(isAllowedOrigin("https://trusted.example", ["https://trusted.example"]), true);
  assert.equal(isValidHostHeader("127.0.0.1:8090", "127.0.0.1", 8090), true);
  assert.equal(isValidHostHeader("127.0.0.1", "127.0.0.1", 8090), false);
  assert.equal(isValidHostHeader("127.0.0.1", "127.0.0.1", 80), true);
  assert.equal(isValidHostHeader("evil.rebind.invalid:8090", "127.0.0.1", 8090), false);
  assert.equal(isValidHostHeader("mcp.example.org:8090", "0.0.0.0", 8090, []), false);
  assert.equal(isValidHostHeader("mcp.example.org:8090", "0.0.0.0", 8090, ["mcp.example.org"]), true);
  assert.equal(isValidHostHeader("evil.example.org:8090", "0.0.0.0", 8090, ["mcp.example.org"]), false);
  assert.equal(isAuthorized({ headers: { authorization: "Bearer short" } }, STRONG_TOKEN), false);
  assert.equal(
    isAuthorized({ headers: { authorization: `Bearer ${STRONG_TOKEN}` } }, STRONG_TOKEN),
    true
  );

  await withServer({ bearerToken: STRONG_TOKEN, allowedOrigins: [] }, async (base, server) => {
    const res = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        origin: "https://evil.example",
        authorization: `Bearer ${STRONG_TOKEN}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(res.status, 403);
    assert.equal(res.headers.get("cache-control"), "no-store");

    const crossSite = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        "sec-fetch-site": "cross-site",
        authorization: `Bearer ${STRONG_TOKEN}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(crossSite.status, 403);

    const badContentType = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        authorization: `Bearer ${STRONG_TOKEN}`,
        "content-type": "text/plain",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(badContentType.status, 415);
    assert.equal(badContentType.headers.get("cache-control"), "no-store");

    const untrustedLocalPort = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        origin: "http://localhost:9999",
        authorization: `Bearer ${STRONG_TOKEN}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(untrustedLocalPort.status, 403);

    const { port } = server.address();
    const rebindStatus = await new Promise((resolve, reject) => {
      const req = http.request(
        {
          host: "127.0.0.1",
          port,
          path: "/mcp",
          method: "POST",
          headers: {
            host: `rebind.attacker.invalid:${port}`,
            authorization: `Bearer ${STRONG_TOKEN}`,
            "content-type": "application/json",
          },
        },
        (r) => {
          r.resume();
          r.on("end", () => resolve(r.statusCode));
        }
      );
      req.on("error", reject);
      req.end(JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }));
    });
    assert.equal(rebindStatus, 403);
  });
});

test("Streamable HTTP enforces bearer auth (401) and 1 MiB body size limit (413)", async () => {
  await withServer({ bearerToken: ALT_STRONG_TOKEN, allowedOrigins: [] }, async (base) => {
    const unauth = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(unauth.status, 401);
    assert.equal(unauth.headers.get("cache-control"), "no-store");

    const oversized = "x".repeat(MAX_BODY_BYTES + 1024);
    const tooBig = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        authorization: `Bearer ${ALT_STRONG_TOKEN}`,
        "content-type": "application/json",
      },
      body: `{"jsonrpc":"2.0","id":1,"params":"${oversized}"}`,
    });
    assert.equal(tooBig.status, 413);
    const body = await tooBig.json();
    assert.match(body.error, /exceeds/i);
  });
});

test("Streamable HTTP returns clean HTTP 413 (not ECONNRESET) on 2 MiB chunked stream", async () => {
  const server = createMcpHttpServer({ bearerToken: ALT_STRONG_TOKEN, allowedOrigins: [] });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  try {
    const result = await new Promise((resolve, reject) => {
      const req = http.request(
        {
          host: "127.0.0.1",
          port,
          path: "/mcp",
          method: "POST",
          headers: {
            authorization: `Bearer ${ALT_STRONG_TOKEN}`,
            "content-type": "application/json",
            "transfer-encoding": "chunked",
          },
        },
        (res) => {
          let raw = "";
          res.on("data", (c) => { raw += c; });
          res.on("end", () => resolve({ status: res.statusCode, body: raw }));
        },
      );
      req.on("error", (err) => {
        // Ignore write-side EPIPE after server cleanly sends 413 with Connection: close
        if (err.code !== "EPIPE" && err.code !== "ECONNRESET") reject(err);
      });
      const chunk = "a".repeat(65536);
      for (let i = 0; i < 32; i += 1) {
        if (!req.destroyed) req.write(chunk);
      }
      if (!req.destroyed) req.end();
    });
    assert.equal(result.status, 413);
    assert.match(result.body, /exceeds/i);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});

test("Streamable HTTP rejects raw token without Bearer prefix (401) and configures slowloris timeouts", async () => {
  await withServer({ bearerToken: ALT_STRONG_TOKEN, allowedOrigins: [] }, async (base, server) => {
    assert.ok(server.headersTimeout > 0 && server.headersTimeout <= 10_000);
    assert.ok(server.requestTimeout > 0 && server.requestTimeout <= 30_000);
    const rawNoScheme = await fetch(`${base}/mcp`, {
      method: "POST",
      headers: {
        authorization: ALT_STRONG_TOKEN,
        "content-type": "application/json",
      },
      body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/list" }),
    });
    assert.equal(rawNoScheme.status, 401);
  });
});

test("Streamable HTTP rejects weak MCP_BEARER_TOKEN values shorter than 32 characters and wildcard binds without MCP_ALLOWED_HOSTS", () => {
  assert.throws(
    () => createMcpHttpServer({ bearerToken: "x", allowedOrigins: [] }),
    /at least 32 characters/i,
  );
  assert.throws(
    () => createMcpHttpServer({ bearerToken: "too-short-31-characters-token!!", allowedOrigins: [] }),
    /at least 32 characters/i,
  );
  assert.throws(
    () => createMcpHttpServer({ httpHost: "0.0.0.0", bearerToken: STRONG_TOKEN, allowedOrigins: [] }),
    /MCP_ALLOWED_HOSTS is required/i,
  );
  assert.throws(
    () => createMcpHttpServer({ httpHost: "::", bearerToken: STRONG_TOKEN, allowedOrigins: [] }),
    /MCP_ALLOWED_HOSTS is required/i,
  );
  assert.throws(
    () => createMcpHttpServer({ bearerToken: "", platformGatewayToken: "gw-token", allowedOrigins: [] }),
    /MCP_BEARER_TOKEN is required in HTTP mode/i,
  );
});
