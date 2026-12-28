// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import test from "node:test";
import { loadConfig } from "../src/config.mjs";

test("loads a local stdio identity with safe HTTP defaults", () => {
  const config = loadConfig({
    MCP_SOLUTION_ID: "urn:solution:test",
    MCP_ACTOR_ID: "urn:user:viewer"
  });
  assert.equal(config.platformApiUrl.href, "http://127.0.0.1:8080/api/v1/");
  assert.equal(config.actorName, "urn:user:viewer");
  assert.equal(config.httpHost, "127.0.0.1");
  assert.equal(config.httpPort, 8090);
  assert.equal(config.tenantId, "urn:tenant:local");
  assert.equal(config.organizationId, "urn:organization:local");
});

test("rejects an unbound solution and invalid port", () => {
  assert.throws(() => loadConfig({ MCP_ACTOR_ID: "actor" }), /MCP_SOLUTION_ID is required/);
  assert.throws(() => loadConfig({ MCP_SOLUTION_ID: "solution", MCP_ACTOR_ID: "actor", MCP_HTTP_PORT: "70000" }), /MCP_HTTP_PORT/);
  assert.throws(
    () => loadConfig({ MCP_SOLUTION_ID: "solution", MCP_ACTOR_ID: "actor", MCP_HTTP_HOST: "0.0.0.0" }),
    /MCP_BEARER_TOKEN is required/
  );
  assert.throws(
    () => loadConfig({ MCP_SOLUTION_ID: "solution", MCP_ACTOR_ID: "actor", PLATFORM_API_GATEWAY_TOKEN: "gateway" }),
    /MCP_TENANT_ID is required/
  );
  assert.throws(
    () => loadConfig({ MCP_SOLUTION_ID: "solution", MCP_ACTOR_ID: "actor", MCP_BEARER_TOKEN: "x" }),
    /at least 32 characters/i
  );
  assert.throws(
    () =>
      loadConfig({
        MCP_SOLUTION_ID: "solution",
        MCP_ACTOR_ID: "actor",
        MCP_HTTP_HOST: "0.0.0.0",
        MCP_BEARER_TOKEN: "0123456789abcdef0123456789abcdef"
      }),
    /MCP_ALLOWED_HOSTS is required/
  );
  const wildcard = loadConfig({
    MCP_SOLUTION_ID: "solution",
    MCP_ACTOR_ID: "actor",
    MCP_HTTP_HOST: "0.0.0.0",
    MCP_ALLOWED_HOSTS: "mcp.example.org, 10.0.0.5",
    MCP_ALLOWED_ORIGINS: "https://Studio.Example.org:443/path",
    MCP_BEARER_TOKEN: "0123456789abcdef0123456789abcdef"
  });
  assert.deepEqual(wildcard.allowedHosts, ["mcp.example.org", "10.0.0.5"]);
  assert.deepEqual(wildcard.allowedOrigins, ["https://studio.example.org"]);
  assert.throws(
    () =>
      loadConfig({
        PLATFORM_API_URL: "http://127.0.0.1:8080/api/v1",
        PLATFORM_API_GATEWAY_TOKEN: "gateway-secret-token",
        MCP_SOLUTION_ID: "solution",
        MCP_ACTOR_ID: "actor",
        MCP_TENANT_ID: "urn:tenant:t1",
        MCP_ORGANIZATION_ID: "urn:org:o1"
      }),
    /MCP_BEARER_TOKEN is required in HTTP mode/
  );
  assert.throws(
    () =>
      loadConfig({
        PLATFORM_API_URL: "http://remote.example.org/api/v1",
        PLATFORM_API_GATEWAY_TOKEN: "gateway-secret-token",
        MCP_SOLUTION_ID: "solution",
        MCP_ACTOR_ID: "actor",
        MCP_TENANT_ID: "urn:tenant:t1",
        MCP_ORGANIZATION_ID: "urn:org:o1",
        MCP_BEARER_TOKEN: "0123456789abcdef0123456789abcdef"
      }),
    /must use https:/
  );
  const normalized = loadConfig(
    {
      PLATFORM_API_URL: "http://127.0.0.1:8080/api/v1",
      PLATFORM_API_GATEWAY_TOKEN: "gateway-secret-token",
      MCP_SOLUTION_ID: "solution",
      MCP_ACTOR_ID: "actor",
      MCP_TENANT_ID: "urn:tenant:t1",
      MCP_ORGANIZATION_ID: "urn:org:o1"
    },
    { transport: "stdio" }
  );
  assert.equal(normalized.platformApiUrl.href, "http://127.0.0.1:8080/api/v1/");
  for (const urlWithCreds of [
    "http://user:pass@127.0.0.1:8080/api/v1/",
    "http://user@127.0.0.1:8080/api/v1/",
    "http://:pass@127.0.0.1:8080/api/v1/"
  ]) {
    assert.throws(
      () =>
        loadConfig({
          PLATFORM_API_URL: urlWithCreds,
          MCP_SOLUTION_ID: "solution",
          MCP_ACTOR_ID: "actor"
        }),
      /must not contain embedded credentials/
    );
  }
});
