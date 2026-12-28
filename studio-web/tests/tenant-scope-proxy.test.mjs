// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { createServer, request as httpRequest } from "node:http";
import { once } from "node:events";
import test from "node:test";
import {
  attachServerMiddleware,
  hasUnsafeRawProxyUrl,
  IMMUTABLE_FONT_CACHE_CONTROL,
  isImmutableFontPath,
  isStaticAssetPath,
  STATIC_ASSET_SECURITY_HEADERS,
} from "../scripts/start-prod-server.mjs";

let workerImportNonce = 0;

async function compiledWorker() {
  const workerUrl = new URL("../dist/server/index.js", import.meta.url);
  workerUrl.searchParams.set("scope-test", `${process.pid}-${Date.now()}-${++workerImportNonce}`);
  return (await import(workerUrl.href)).default;
}

const DEMO_ENV = {
  PLATFORM_DEMO_LOGIN_ENABLED: "true",
  PLATFORM_DEMO_USERNAME: "admin",
  PLATFORM_DEMO_PASSWORD: "admin",
  PLATFORM_DEMO_CREDENTIAL_HINT: "admin / fixture-password",
  PLATFORM_DEMO_SESSION_SECRET: "demo-session-test-secret-with-32-characters",
  PLATFORM_DEMO_ACTOR_ID: "urn:user:demo:public",
  PLATFORM_DEMO_DISPLAY_NAME: "Public Demo User",
  PLATFORM_DEMO_PRIVATE_USERNAME: "maintainer-fixture",
  PLATFORM_DEMO_PRIVATE_PASSWORD: "fixture-only-password",
  PLATFORM_DEMO_PRIVATE_ACTOR_ID: "urn:user:demo:test",
  PLATFORM_DEMO_PRIVATE_DISPLAY_NAME: "Platform Maintainer",
  PLATFORM_TENANT_ID: "urn:tenant:local",
  PLATFORM_ORGANIZATION_ID: "urn:organization:local",
};

const executionContext = { waitUntil() {}, passThroughOnException() {} };

test("forwards actor tenant and organization through the server-side API proxy when local dev identity is explicitly allowed", async () => {
  let received;
  const server = createServer((request, response) => {
    received = request.headers;
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const response = await worker.fetch(new Request("http://localhost/api/platform/identity", {
      headers: {
        "x-studio-actor-id": "urn:user:same-actor",
        "x-studio-actor-name": encodeURIComponent("Ren\u00e9e Laurent"),
        "x-studio-tenant-id": "urn:tenant:enterprise",
        "x-studio-organization-id": "urn:organization:research",
      },
    }), {
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_API_GATEWAY_TOKEN: "trusted-gateway-token",
      STUDIO_ALLOW_LOCAL_DEV_IDENTITY: "true",
    }, { waitUntil() {}, passThroughOnException() {} });

    assert.equal(response.status, 200);
    assert.equal(received["x-actor-id"], "urn:user:same-actor");
    assert.equal(received["x-tenant-id"], "urn:tenant:enterprise");
    assert.equal(received["x-organization-id"], "urn:organization:research");
    assert.equal(received["x-platform-gateway-token"], "trusted-gateway-token");
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("blocks Host-header spoofing from attaching gateway token or local dev identity when gateway token is configured", async () => {
  let received;
  const server = createServer((request, response) => {
    received = request.headers;
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const response = await worker.fetch(new Request("http://localhost/api/platform/identity", {
      headers: {
        "x-studio-actor-id": "urn:user:spoofed-owner",
        "x-studio-actor-name": encodeURIComponent("Spoofed Owner"),
        "x-studio-tenant-id": "urn:tenant:spoofed",
        "x-studio-organization-id": "urn:organization:spoofed",
      },
    }), {
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_API_GATEWAY_TOKEN: "trusted-gateway-token",
      PLATFORM_TENANT_ID: "urn:tenant:prod",
      PLATFORM_ORGANIZATION_ID: "urn:organization:prod",
    }, executionContext);

    assert.equal(response.status, 200);
    assert.equal(received["x-platform-gateway-token"], undefined);
    assert.equal(received["x-actor-id"], undefined);
    assert.equal(received["x-actor-name"], undefined);
    assert.equal(received["x-tenant-id"], "urn:tenant:prod");
    assert.equal(received["x-organization-id"], "urn:organization:prod");
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("normalizes bodyless upstream responses for browser fetch", async () => {
  const server = createServer((_request, response) => {
    response.writeHead(204);
    response.end();
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const response = await worker.fetch(
      new Request("http://localhost/api/platform/auth/organization/invitations/example", {
        method: "DELETE",
      }),
      { PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1` },
      { waitUntil() {}, passThroughOnException() {} },
    );

    assert.equal(response.status, 200);
    assert.equal(response.headers.get("x-platform-upstream-status"), "204");
    assert.equal(await response.json(), null);
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("keeps demo login disabled unless the deployment opts in", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(
    new Request("http://studio.example/api/demo-auth/status"),
    {},
    executionContext,
  );

  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), {
    enabled: false,
    authenticated: false,
    usernameHint: null,
    credentialHint: null,
    currentUsername: null,
    displayName: null,
  });
});

test("rejects a partially configured private maintainer login", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(
    new Request("http://studio.example/api/demo-auth/status"),
    {
      ...DEMO_ENV,
      PLATFORM_DEMO_PRIVATE_PASSWORD: "",
    },
    executionContext,
  );

  assert.equal(response.status, 503);
  assert.match((await response.json()).detail, /both a username and password/i);
});

test("rejects public and private logins that share the same actor", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(
    new Request("http://studio.example/api/demo-auth/status"),
    {
      ...DEMO_ENV,
      PLATFORM_DEMO_PRIVATE_ACTOR_ID: DEMO_ENV.PLATFORM_DEMO_ACTOR_ID,
    },
    executionContext,
  );

  assert.equal(response.status, 503);
  assert.match((await response.json()).detail, /actor IDs must be different/i);
});

test("issues a signed demo session and forwards its trusted tenant identity", async () => {
  let received;
  const server = createServer((request, response) => {
    received = request.headers;
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const rejected = await worker.fetch(new Request("http://studio.example/api/demo-auth/login", {
      method: "POST",
      headers: { "content-type": "application/json", origin: "http://studio.example", "x-forwarded-for": "192.0.2.10" },
      body: JSON.stringify({ username: "admin", password: "wrong" }),
    }), DEMO_ENV, executionContext);
    assert.equal(rejected.status, 401);
    assert.equal(rejected.headers.get("set-cookie"), null);

    const login = await worker.fetch(new Request("http://studio.example/api/demo-auth/login", {
      method: "POST",
      headers: { "content-type": "application/json", origin: "http://studio.example", "x-forwarded-for": "192.0.2.10" },
      body: JSON.stringify({ username: "admin", password: "admin" }),
    }), DEMO_ENV, executionContext);
    assert.equal(login.status, 200);
    const cookie = login.headers.get("set-cookie");
    assert.match(cookie, /^ontology_demo_session=/);
    assert.match(cookie, /HttpOnly/i);
    assert.match(cookie, /SameSite=Strict/i);

    const address = server.address();
    const response = await worker.fetch(new Request("http://studio.example/api/platform/identity", {
      headers: { cookie: cookie.split(";")[0] },
    }), {
      ...DEMO_ENV,
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_API_GATEWAY_TOKEN: "trusted-gateway-token",
    }, executionContext);

    assert.equal(response.status, 200);
    assert.equal(received["x-actor-id"], "urn:user:demo:public");
    assert.equal(decodeURIComponent(received["x-actor-name"]), "Public Demo User");
    assert.equal(received["x-tenant-id"], "urn:tenant:local");
    assert.equal(received["x-organization-id"], "urn:organization:local");
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("does not accept a demo session issued for another deployment on the same host", async () => {
  const worker = await compiledWorker();
  const v1 = {
    ...DEMO_ENV,
    PLATFORM_DEMO_SESSION_SECRET: "v1-demo-session-secret-with-32-characters",
    PLATFORM_DEMO_SESSION_COOKIE_NAME: "ontology_demo_session_v1",
  };
  const v2 = {
    ...DEMO_ENV,
    PLATFORM_DEMO_SESSION_SECRET: "v2-demo-session-secret-with-32-characters",
    PLATFORM_DEMO_SESSION_COOKIE_NAME: "ontology_demo_session_v2",
  };
  const login = await worker.fetch(new Request("http://studio.example:18001/api/demo-auth/login", {
    method: "POST",
    headers: { "content-type": "application/json", origin: "http://studio.example:18001" },
    body: JSON.stringify({ username: "admin", password: "admin" }),
  }), v2, executionContext);

  assert.equal(login.status, 200);
  const cookie = login.headers.get("set-cookie").split(";")[0];
  assert.match(cookie, /^ontology_demo_session_v2=/);

  const acceptedByV2 = await worker.fetch(new Request("http://studio.example:18001/api/demo-auth/status", {
    headers: { cookie },
  }), v2, executionContext);
  assert.equal((await acceptedByV2.json()).authenticated, true);

  const rejectedByV1 = await worker.fetch(new Request("http://studio.example:18000/api/demo-auth/status", {
    headers: { cookie },
  }), v1, executionContext);
  assert.equal((await rejectedByV1.json()).authenticated, false);
});

test("fails closed when a deployment configures an unsafe demo cookie name", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(
    new Request("http://studio.example/api/demo-auth/status"),
    { ...DEMO_ENV, PLATFORM_DEMO_SESSION_COOKIE_NAME: "invalid cookie" },
    executionContext,
  );

  assert.equal(response.status, 503);
  assert.match((await response.json()).detail, /cookie name/i);
});

test("keeps the private maintainer credential out of the public login hint", async () => {
  const worker = await compiledWorker();
  const publicStatus = await worker.fetch(
    new Request("http://studio.example/api/demo-auth/status"),
    DEMO_ENV,
    executionContext,
  );
  assert.deepEqual(await publicStatus.json(), {
    enabled: true,
    authenticated: false,
    usernameHint: "admin",
    credentialHint: "admin / fixture-password",
    currentUsername: null,
    displayName: "Public Demo User",
  });

  const login = await worker.fetch(new Request("http://studio.example/api/demo-auth/login", {
    method: "POST",
    headers: { "content-type": "application/json", origin: "http://studio.example", "x-forwarded-for": "192.0.2.11" },
    body: JSON.stringify({ username: "maintainer-fixture", password: "fixture-only-password" }),
  }), DEMO_ENV, executionContext);
  assert.equal(login.status, 200);
  const cookie = login.headers.get("set-cookie").split(";")[0];

  const privateStatus = await worker.fetch(new Request("http://studio.example/api/demo-auth/status", {
    headers: { cookie },
  }), DEMO_ENV, executionContext);
  assert.deepEqual(await privateStatus.json(), {
    enabled: true,
    authenticated: true,
    usernameHint: "admin",
    credentialHint: "admin / fixture-password",
    currentUsername: "maintainer-fixture",
    displayName: "Platform Maintainer",
  });
});

test("redirects unauthenticated browser navigation to the demo login page", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(new Request("http://studio.example/ontology?project=demo", {
    headers: { accept: "text/html" },
  }), DEMO_ENV, executionContext);

  assert.equal(response.status, 302);
  assert.equal(response.headers.get("location"), "http://studio.example/login?returnTo=%2Fontology%3Fproject%3Ddemo");
});

test("does not trust client-supplied enterprise identity headers by default", async () => {
  const worker = await compiledWorker();
  const response = await worker.fetch(new Request("http://studio.example/ontology", {
    headers: {
      accept: "text/html",
      "oai-authenticated-user-email": "spoofed@example.test",
    },
  }), DEMO_ENV, executionContext);

  assert.equal(response.status, 302);
  assert.match(response.headers.get("location"), /\/login\?/);
});

test("accepts enterprise identity headers only from a proxy presenting the configured secret", async () => {
  const received = [];
  const server = createServer((request, response) => {
    received.push(request.headers);
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const secret = "enterprise-proxy-test-secret-32-characters";
    const env = {
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_ENTERPRISE_HEADER_AUTH_ENABLED: "true",
      PLATFORM_ENTERPRISE_HEADER_AUTH_SECRET: secret,
      PLATFORM_TENANT_ID: "urn:tenant:enterprise",
      PLATFORM_ORGANIZATION_ID: "urn:organization:enterprise",
    };
    const identityHeaders = {
      "oai-authenticated-user-email": "analyst@example.test",
      "oai-authenticated-user-full-name": encodeURIComponent("Enterprise Analyst"),
      "oai-authenticated-user-full-name-encoding": "percent-encoded-utf-8",
    };

    const spoofed = await worker.fetch(new Request("https://studio.example/api/platform/identity", {
      headers: identityHeaders,
    }), env, executionContext);
    assert.equal(spoofed.status, 200);
    assert.equal(received[0]["x-actor-id"], undefined);

    const trusted = await worker.fetch(new Request("https://studio.example/api/platform/identity", {
      headers: { ...identityHeaders, "x-ontology-enterprise-identity-secret": secret },
    }), env, executionContext);
    assert.equal(trusted.status, 200);
    assert.equal(received[1]["x-actor-id"], "mailto:analyst@example.test");
    assert.equal(decodeURIComponent(received[1]["x-actor-name"]), "Enterprise Analyst");
    assert.equal(received[1]["x-tenant-id"], "urn:tenant:enterprise");
    assert.equal(received[1]["x-organization-id"], "urn:organization:enterprise");
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("rejects backslash and control-character open redirects in login returnTo", async () => {
  const worker = await compiledWorker();
  const login = await worker.fetch(new Request("http://redirect-check.example/api/demo-auth/login", {
    method: "POST",
    headers: { "content-type": "application/json", origin: "http://redirect-check.example" },
    body: JSON.stringify({ username: "admin", password: "admin" }),
  }), DEMO_ENV, executionContext);
  assert.equal(login.status, 200);
  const cookie = login.headers.get("set-cookie").split(";")[0];

  for (const malicious of ["/\\evil.com", "//evil.com", "/ontology\\evil", "/ontology\r\nLocation: http://evil.com"]) {
    const res = await worker.fetch(
      new Request(`http://redirect-check.example/login?returnTo=${encodeURIComponent(malicious)}`, {
        headers: { accept: "text/html", cookie },
      }),
      DEMO_ENV,
      executionContext,
    );
    assert.equal(res.status, 302);
    assert.equal(res.headers.get("location"), "http://redirect-check.example/");
  }

  const valid = await worker.fetch(
    new Request(`http://redirect-check.example/login?returnTo=${encodeURIComponent("/ontology?project=demo")}`, {
      headers: { accept: "text/html", cookie },
    }),
    DEMO_ENV,
    executionContext,
  );
  assert.equal(valid.status, 302);
  assert.equal(valid.headers.get("location"), "http://redirect-check.example/ontology?project=demo");
});

test("rejects oversized streamed login bodies even without Content-Length header", async () => {
  const worker = await compiledWorker();
  const encoder = new TextEncoder();
  const payload = JSON.stringify({ username: "admin", password: "x".repeat(3_000) });
  const stream = new ReadableStream({
    start(controller) {
      controller.enqueue(encoder.encode(payload.slice(0, 1_024)));
      controller.enqueue(encoder.encode(payload.slice(1_024)));
      controller.close();
    },
  });
  const response = await worker.fetch(new Request("http://chunk-limit.example/api/demo-auth/login", {
    method: "POST",
    headers: { "content-type": "application/json", origin: "http://chunk-limit.example" },
    body: stream,
    duplex: "half",
  }), DEMO_ENV, executionContext);

  assert.equal(response.status, 413);
  assert.match((await response.json()).detail, /too large/i);
});

test("rejects JSON null login payload cleanly without throwing", async () => {
  const worker = await compiledWorker();
  const nullBody = await worker.fetch(new Request("http://null-body.example/api/demo-auth/login", {
    method: "POST",
    headers: { "content-type": "application/json", origin: "http://null-body.example" },
    body: "null",
  }), DEMO_ENV, executionContext);
  assert.equal(nullBody.status, 400);
});

test("does not allow spoofed IP headers or Host rotation to bypass demo login rate limiting", async () => {
  const worker = await compiledWorker();
  for (let attempt = 1; attempt <= 5; attempt += 1) {
    const host = `ratelimit-rotate-${attempt}.example`;
    const res = await worker.fetch(new Request(`http://${host}/api/demo-auth/login`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        origin: `http://${host}`,
        "cf-connecting-ip": `198.51.100.${attempt}`,
        "x-forwarded-for": `203.0.113.${attempt}`,
      },
      body: JSON.stringify({ username: "admin", password: "wrong" }),
    }), DEMO_ENV, executionContext);
    assert.equal(res.status, 401);
  }
  const blocked = await worker.fetch(new Request("http://ratelimit-rotate-6.example/api/demo-auth/login", {
    method: "POST",
    headers: {
      "content-type": "application/json",
      origin: "http://ratelimit-rotate-6.example",
      "cf-connecting-ip": "198.51.100.99",
      "x-forwarded-for": "203.0.113.99",
    },
    body: JSON.stringify({ username: "admin", password: "admin" }),
  }), DEMO_ENV, executionContext);
  assert.equal(blocked.status, 429);
});

test("rejects cross-origin and missing-Origin state-changing proxy requests when ambient identity or browser fetch metadata is active", async () => {
  const worker = await compiledWorker();
  const crossSiteLocal = await worker.fetch(new Request("http://localhost:3100/api/platform/projects", {
    method: "POST",
    headers: {
      "content-type": "application/json",
      origin: "https://evil.example",
      "sec-fetch-site": "cross-site",
    },
    body: JSON.stringify({ name: "csrf" }),
  }), {
    PLATFORM_API_BASE_URL: "http://127.0.0.1:9/api/v1",
    STUDIO_ALLOW_LOCAL_DEV_IDENTITY: "true",
  }, executionContext);
  assert.equal(crossSiteLocal.status, 403);

  const missingOriginLocal = await worker.fetch(new Request("http://localhost:3100/api/platform/projects", {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ name: "csrf" }),
  }), {
    PLATFORM_API_BASE_URL: "http://127.0.0.1:9/api/v1",
    STUDIO_ALLOW_LOCAL_DEV_IDENTITY: "true",
  }, executionContext);
  assert.equal(missingOriginLocal.status, 403);
});

test("does not attach gateway token on localhost when demo or enterprise auth is enabled without a valid session", async () => {
  const received = [];
  const server = createServer((request, response) => {
    received.push(request.headers);
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const demoRes = await worker.fetch(new Request("http://localhost:3100/api/platform/identity"), {
      ...DEMO_ENV,
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_API_GATEWAY_TOKEN: "trusted-gateway-token",
      STUDIO_ALLOW_LOCAL_DEV_IDENTITY: "true",
    }, executionContext);
    assert.equal(demoRes.status, 200);
    assert.equal(received[0]["x-platform-gateway-token"], undefined);
    assert.equal(received[0]["x-actor-id"], undefined);

    const entRes = await worker.fetch(new Request("http://localhost:3100/api/platform/identity"), {
      PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1`,
      PLATFORM_API_GATEWAY_TOKEN: "trusted-gateway-token",
      PLATFORM_ENTERPRISE_HEADER_AUTH_ENABLED: "true",
      PLATFORM_ENTERPRISE_HEADER_AUTH_SECRET: "enterprise-proxy-test-secret-32-characters",
      STUDIO_ALLOW_LOCAL_DEV_IDENTITY: "true",
    }, executionContext);
    assert.equal(entRes.status, 200);
    assert.equal(received[1]["x-platform-gateway-token"], undefined);
    assert.equal(received[1]["x-actor-id"], undefined);
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("rejects encoded dot, slash, backslash, and parent traversal paths on /api/platform/* with RFC 7807 400", async () => {
  const worker = await compiledWorker();
  const traversalPaths = [
    "/api/platform/%2e%2e%2factuator/env",
    "/api/platform/projects/..%2f..%2factuator/env",
    "/api/platform/projects/foo%2Ebar",
    "/api/platform/projects/abc%2f..%2fsecret",
    "/api/platform/projects/abc%5csecret",
    "/api/platform/projects/%252e%252e/actuator",
    "/api/platform/projects;foo=bar",
    "/api/platform/projects/abc%3bfoo=bar",
  ];
  for (const badPath of traversalPaths) {
    const res = await worker.fetch(
      new Request(`http://localhost:3100${badPath}`),
      { PLATFORM_API_BASE_URL: "http://127.0.0.1:9/api/v1" },
      executionContext,
    );
    assert.equal(res.status, 400, `Expected 400 for ${badPath}, got ${res.status}`);
    assert.match(res.headers.get("content-type") || "", /application\/problem\+json/i);
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
    assert.equal(res.headers.get("x-frame-options"), "DENY");
  }

  // WHATWG URL normalizes bare `/api/platform/%2e%2e/actuator` out of `/api/platform/*` before fetch;
  // verify it never reaches the upstream API (returns 404 with security headers).
  const collapsed = await worker.fetch(
    new Request("http://localhost:3100/api/platform/%2e%2e/actuator/env"),
    { PLATFORM_API_BASE_URL: "http://127.0.0.1:9/api/v1" },
    executionContext,
  );
  assert.equal(collapsed.status, 404);
  assert.equal(collapsed.headers.get("x-content-type-options"), "nosniff");
});

const STRICT_NON_HTML_CSP =
  "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'";

test("attaches browser hardening security headers across demo-auth, proxy, redirect, and HTML responses", async () => {
  const worker = await compiledWorker();
  const responses = [
    await worker.fetch(new Request("http://studio.example/api/demo-auth/status"), {}, executionContext),
    await worker.fetch(
      new Request("http://studio.example/ontology", { headers: { accept: "text/html" } }),
      DEMO_ENV,
      executionContext,
    ),
  ];
  for (const res of responses) {
    assert.equal(res.headers.get("x-content-type-options"), "nosniff");
    assert.equal(res.headers.get("x-frame-options"), "DENY");
    assert.equal(res.headers.get("referrer-policy"), "strict-origin-when-cross-origin");
    assert.equal(res.headers.get("permissions-policy"), "camera=(), geolocation=(), microphone=()");
    assert.equal(res.headers.get("content-security-policy"), STRICT_NON_HTML_CSP);
  }
});

test("preserves multiple upstream Set-Cookie headers across the /api/platform proxy", async () => {
  const server = createServer((_request, response) => {
    response.writeHead(200, {
      "content-type": "application/json",
      "set-cookie": [
        "ontogate_session=abc123; Path=/; HttpOnly; SameSite=Strict",
        "ontogate_csrf=xyz789; Path=/; SameSite=Strict",
      ],
    });
    response.end(JSON.stringify({ ok: true }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  try {
    const worker = await compiledWorker();
    const address = server.address();
    const res = await worker.fetch(
      new Request("http://localhost:3100/api/platform/auth/status"),
      { PLATFORM_API_BASE_URL: `http://127.0.0.1:${address.port}/api/v1` },
      executionContext,
    );
    assert.equal(res.status, 200);
    const cookies = res.headers.getSetCookie();
    assert.equal(cookies.length, 2);
    assert.match(cookies[0], /^ontogate_session=abc123/);
    assert.match(cookies[1], /^ontogate_csrf=xyz789/);
  } finally {
    server.close();
    await once(server, "close");
  }
});

test("preserves vinext static-file-signal symbol while attaching security headers on static font assets", async () => {
  const worker = await compiledWorker();
  const res = await worker.fetch(
    new Request("http://studio.example/fonts/geist-sans-latin.woff2"),
    {},
    executionContext,
  );
  assert.equal(res.status, 200);
  assert.equal(Reflect.get(res, Symbol.for("vinext.static-file-signal")), "/fonts/geist-sans-latin.woff2");
  assert.equal(res.headers.get("x-content-type-options"), "nosniff");
  assert.equal(res.headers.get("x-frame-options"), "DENY");
  assert.equal(res.headers.get("content-security-policy"), STRICT_NON_HTML_CSP);
});

test("start-prod-server rejects multi-slash /api/platform paths with 400 + security headers and sets immutable cache headers on /fonts/*.woff2", async () => {
  assert.equal(hasUnsafeRawProxyUrl("//api/platform/projects/%2e%2e/health"), true);
  assert.equal(hasUnsafeRawProxyUrl("///api/platform/health"), true);
  assert.equal(hasUnsafeRawProxyUrl("/api//platform/health"), true);
  assert.equal(hasUnsafeRawProxyUrl("/api/platform//projects"), true);
  assert.equal(hasUnsafeRawProxyUrl("/api/platform/projects;foo=bar"), true);
  assert.equal(hasUnsafeRawProxyUrl("/api/platform;foo=bar/projects"), true);
  assert.equal(hasUnsafeRawProxyUrl("/api/platform/projects/123?iri=https://example.org/a#b"), false);
  assert.equal(hasUnsafeRawProxyUrl("/ontology"), false);

  assert.equal(isImmutableFontPath("/fonts/geist-sans-latin.woff2"), true);
  assert.equal(isImmutableFontPath("/fonts/geist-mono-latin.woff2?v=1"), true);
  assert.equal(isImmutableFontPath("/fonts/OFL-1.1.txt"), false);
  assert.equal(isImmutableFontPath("/fonts/../secret.woff2"), false);
  assert.equal(isStaticAssetPath("/_next/static/chunks/app.js"), true);
  assert.equal(isStaticAssetPath("/_next/static/css/index.css?v=1"), true);
  assert.equal(isStaticAssetPath("/ontology"), false);

  let downstreamCalled = false;
  const server = createServer((req, res) => {
    downstreamCalled = true;
    if (req.url === "/fonts/geist-sans-latin.woff2") {
      res.writeHead(200, {
        "Content-Type": "font/woff2",
        "Cache-Control": "public, max-age=0",
      });
      res.end("woff2-bytes");
      return;
    }
    if (req.url === "/fonts/missing.woff2") {
      res.writeHead(404, { "Cache-Control": "no-store" });
      res.end("not found");
      return;
    }
    if (req.url === "/_next/static/chunks/app.js") {
      res.writeHead(200, {
        "Content-Type": "application/javascript; charset=utf-8",
        "Cache-Control": "public, max-age=31536000, immutable",
      });
      res.end("console.log('ok');");
      return;
    }
    res.writeHead(308, { Location: "/normalized" });
    res.end();
  });
  attachServerMiddleware(server);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");

  const sendRaw = (path) =>
    new Promise((resolve, reject) => {
      const { port } = server.address();
      const req = httpRequest({ host: "127.0.0.1", port, path, method: "GET" }, (res) => {
        const chunks = [];
        res.on("data", (chunk) => chunks.push(chunk));
        res.on("end", () =>
          resolve({
            status: res.statusCode,
            headers: res.headers,
            body: Buffer.concat(chunks).toString("utf8"),
          }),
        );
      });
      req.on("error", reject);
      req.end();
    });

  try {
    const blocked = await sendRaw("//api/platform/projects/%2e%2e/health");
    assert.equal(blocked.status, 400);
    assert.equal(downstreamCalled, false);
    assert.equal(blocked.headers["x-content-type-options"], "nosniff");
    assert.equal(blocked.headers["x-frame-options"], "DENY");
    assert.equal(blocked.headers["referrer-policy"], "strict-origin-when-cross-origin");
    assert.equal(
      blocked.headers["content-security-policy"],
      STRICT_NON_HTML_CSP,
    );

    const fontRes = await sendRaw("/fonts/geist-sans-latin.woff2");
    assert.equal(fontRes.status, 200);
    assert.equal(fontRes.headers["cache-control"], IMMUTABLE_FONT_CACHE_CONTROL);

    const missingFontRes = await sendRaw("/fonts/missing.woff2");
    assert.equal(missingFontRes.status, 404);
    assert.equal(missingFontRes.headers["cache-control"], "no-store");

    const staticAssetRes = await sendRaw("/_next/static/chunks/app.js");
    assert.equal(staticAssetRes.status, 200);
    assert.equal(staticAssetRes.headers["x-content-type-options"], STATIC_ASSET_SECURITY_HEADERS["X-Content-Type-Options"]);
    assert.equal(staticAssetRes.headers["referrer-policy"], STATIC_ASSET_SECURITY_HEADERS["Referrer-Policy"]);
    assert.equal(
      staticAssetRes.headers["cross-origin-resource-policy"],
      STATIC_ASSET_SECURITY_HEADERS["Cross-Origin-Resource-Policy"],
    );
    assert.equal(staticAssetRes.headers["cache-control"], "public, max-age=31536000, immutable");
  } finally {
    server.close();
    await once(server, "close");
  }
});
