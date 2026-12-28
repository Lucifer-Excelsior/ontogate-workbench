// SPDX-License-Identifier: Apache-2.0
function required(name, value) {
  if (!value?.trim()) throw new Error(`${name} is required`);
  return value.trim();
}

function port(value) {
  const parsed = Number.parseInt(value || "8090", 10);
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > 65535) {
    throw new Error("MCP_HTTP_PORT must be an integer between 1 and 65535");
  }
  return parsed;
}

const WILDCARD_HOSTS = new Set(["0.0.0.0", "::", "[::]"]);
const MIN_BEARER_TOKEN_LENGTH = 32;

function isLoopbackHost(hostname) {
  return ["127.0.0.1", "localhost", "::1", "[::1]"].includes(String(hostname || "").toLowerCase());
}

function normalizeAllowedOrigins(raw) {
  return String(raw || "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean)
    .map((entry) => {
      const parsed = new URL(entry);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
        throw new Error(`MCP_ALLOWED_ORIGINS entry must use http: or https:: ${entry}`);
      }
      return parsed.origin;
    });
}

function normalizeAllowedHosts(raw) {
  return String(raw || "")
    .split(",")
    .map((s) => s.trim().toLowerCase())
    .filter(Boolean);
}

function normalizePlatformApiUrl(rawUrl) {
  const parsed = new URL(rawUrl || "http://127.0.0.1:8080/api/v1/");
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error("PLATFORM_API_URL must use http: or https:");
  }
  if (parsed.username || parsed.password) {
    throw new Error("PLATFORM_API_URL must not contain embedded credentials");
  }
  if (!parsed.pathname.endsWith("/")) {
    parsed.pathname = `${parsed.pathname}/`;
  }
  return parsed;
}

export function loadConfig(environment = process.env, options = {}) {
  const transport = options.transport || "http";
  const platformGatewayToken = environment.PLATFORM_API_GATEWAY_TOKEN?.trim() || "";
  const platformApiUrl = normalizePlatformApiUrl(environment.PLATFORM_API_URL);
  if (
    platformGatewayToken &&
    platformApiUrl.protocol !== "https:" &&
    !isLoopbackHost(platformApiUrl.hostname) &&
    environment.PLATFORM_ALLOW_INSECURE_HTTP !== "true"
  ) {
    throw new Error(
      "PLATFORM_API_URL must use https: when PLATFORM_API_GATEWAY_TOKEN is configured for a non-loopback host"
    );
  }
  const config = {
    platformApiUrl,
    platformGatewayToken,
    solutionId: required("MCP_SOLUTION_ID", environment.MCP_SOLUTION_ID),
    actorId: required("MCP_ACTOR_ID", environment.MCP_ACTOR_ID),
    actorName: environment.MCP_ACTOR_NAME?.trim() || environment.MCP_ACTOR_ID.trim(),
    tenantId: platformGatewayToken
      ? required("MCP_TENANT_ID", environment.MCP_TENANT_ID)
      : environment.MCP_TENANT_ID?.trim() || "urn:tenant:local",
    organizationId: platformGatewayToken
      ? required("MCP_ORGANIZATION_ID", environment.MCP_ORGANIZATION_ID)
      : environment.MCP_ORGANIZATION_ID?.trim() || "urn:organization:local",
    httpHost: environment.MCP_HTTP_HOST?.trim() || "127.0.0.1",
    httpPort: port(environment.MCP_HTTP_PORT),
    bearerToken: environment.MCP_BEARER_TOKEN?.trim() || "",
    allowedOrigins: normalizeAllowedOrigins(environment.MCP_ALLOWED_ORIGINS),
    allowedHosts: normalizeAllowedHosts(environment.MCP_ALLOWED_HOSTS)
  };
  if (config.bearerToken && config.bearerToken.length < MIN_BEARER_TOKEN_LENGTH) {
    throw new Error(`MCP_BEARER_TOKEN must be at least ${MIN_BEARER_TOKEN_LENGTH} characters long when configured`);
  }
  if (transport === "http") {
    if (!isLoopbackHost(config.httpHost) && !config.bearerToken) {
      throw new Error("MCP_BEARER_TOKEN is required when MCP_HTTP_HOST is not loopback");
    }
    if (WILDCARD_HOSTS.has(config.httpHost.toLowerCase()) && config.allowedHosts.length === 0) {
      throw new Error("MCP_ALLOWED_HOSTS is required when MCP_HTTP_HOST is a wildcard address (0.0.0.0 or ::)");
    }
    if (config.platformGatewayToken && !config.bearerToken) {
      throw new Error("MCP_BEARER_TOKEN is required in HTTP mode when PLATFORM_API_GATEWAY_TOKEN is configured");
    }
  }
  return config;
}
