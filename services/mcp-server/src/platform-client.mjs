// SPDX-License-Identifier: Apache-2.0
const PARAMETER_SCHEMAS = {
  STRING: { type: "string" },
  INTEGER: { type: "integer" },
  DECIMAL: { type: "number" },
  BOOLEAN: { type: "boolean" },
  DATE: { type: "string", format: "date" },
  DATETIME: { type: "string", format: "date-time" }
};

export class PlatformProblem extends Error {
  constructor(status, detail, body) {
    super(detail || `Platform API request failed (${status})`);
    this.name = "PlatformProblem";
    this.status = status;
    this.body = body;
  }
}

function headers(config, hasBody = false) {
  return {
    accept: "application/json",
    ...(hasBody ? { "content-type": "application/json" } : {}),
    ...(config.platformGatewayToken ? { "x-platform-gateway-token": config.platformGatewayToken } : {}),
    "x-actor-id": config.actorId,
    "x-actor-name": encodeURIComponent(config.actorName),
    "x-tenant-id": config.tenantId,
    "x-organization-id": config.organizationId
  };
}

async function readResponse(response) {
  const body = await response.json().catch(() => ({}));
  if (!response.ok) {
    throw new PlatformProblem(response.status, body.detail || body.title, body);
  }
  return body;
}

const REQUEST_TIMEOUT_MS = 25_000;
const ALLOWED_INVOCATION_PATH =
  /^\/api\/v1\/(query-template-revisions\/[^/?#\\;]+\/runs|semantic-applications\/[^/?#\\;]+\/invocations)$/;

function normalizeBaseApiUrl(rawUrl) {
  const url = new URL(rawUrl);
  if (url.username || url.password) {
    throw new Error("PLATFORM_API_URL must not contain embedded credentials");
  }
  if (!url.pathname.endsWith("/")) {
    url.pathname = `${url.pathname}/`;
  }
  return url;
}

export class PlatformClient {
  constructor(config, fetchImplementation = fetch) {
    if (config.platformGatewayToken && (!config.tenantId?.trim() || !config.organizationId?.trim())) {
      throw new Error("MCP tenant and organization scope are required with a trusted gateway");
    }
    this.config = {
      ...config,
      platformApiUrl: normalizeBaseApiUrl(config.platformApiUrl || "http://127.0.0.1:8080/api/v1/"),
      tenantId: config.tenantId?.trim() || "urn:tenant:local",
      organizationId: config.organizationId?.trim() || "urn:organization:local"
    };
    this.fetch = fetchImplementation;
  }

  async listTools() {
    const solution = encodeURIComponent(this.config.solutionId);
    const queryTools = await this.fetch(
      new URL(`solutions/${solution}/tool-catalog`, this.config.platformApiUrl),
      {
        headers: headers(this.config),
        redirect: "error",
        signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS)
      }
    );
    return await readResponse(queryTools);
  }

  async callTool(toolName, parameters = {}) {
    const tools = await this.listTools();
    const tool = tools.find((candidate) => candidate.name === toolName);
    if (!tool) {
      throw new PlatformProblem(404, `Tool ${toolName} is not published or is unavailable to the current actor`);
    }
    const baseUrl = this.config.platformApiUrl;
    const rawPath = String(tool.invocationPath || "");
    if (
      !ALLOWED_INVOCATION_PATH.test(rawPath) ||
      /(^|\/)\.\.?(\/|$)/.test(rawPath) ||
      rawPath.includes("..") ||
      /%(?:2e|2f|5c|3b|25)/i.test(rawPath)
    ) {
      throw new PlatformProblem(400, `Rejected unsafe tool invocationPath: ${rawPath}`);
    }
    const relativeSegment = rawPath.slice("/api/v1/".length);
    const invocationUrl = new URL(relativeSegment, baseUrl);
    if (invocationUrl.origin !== baseUrl.origin || !invocationUrl.pathname.startsWith(baseUrl.pathname)) {
      throw new PlatformProblem(400, `Tool invocationPath escapes configured Platform API boundary`);
    }
    const result = await readResponse(await this.fetch(invocationUrl, {
      method: "POST",
      headers: headers(this.config, true),
      body: JSON.stringify({ parameters }),
      redirect: "error",
      signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS)
    }));
    return { tool, result };
  }
}

export function toolInputSchema(tool) {
  const properties = {};
  const required = [];
  for (const [name, definition] of Object.entries(tool.parameters || {})) {
    properties[name] = {
      ...(PARAMETER_SCHEMAS[definition.type] || PARAMETER_SCHEMAS.STRING),
      ...(definition.defaultValue !== "" && definition.defaultValue != null
        ? { default: coerceDefault(definition.defaultValue, definition.type) }
        : {})
    };
    if (definition.required) required.push(name);
  }
  return {
    type: "object",
    properties,
    additionalProperties: false,
    ...(required.length ? { required } : {})
  };
}

function coerceDefault(value, type) {
  if (type === "INTEGER") return Number.parseInt(value, 10);
  if (type === "DECIMAL") return Number(value);
  if (type === "BOOLEAN") return String(value).toLowerCase() === "true";
  return value;
}

export function asMcpTool(tool) {
  const policies = (tool.outputPolicies || []).map((policy) =>
    `${policy.column}:${policy.strategy}${policy.unmaskedRoles?.length ? `(${policy.unmaskedRoles.join("/")} raw)` : ""}`
  );
  return {
    name: tool.name,
    title: tool.title,
    description: [
      tool.description,
      `Published revision v${tool.revisionNumber}; quota ${tool.hourlyQuotaPerActor} calls per actor per hour.`,
      policies.length ? `Output policies: ${policies.join(", ")}.` : ""
    ].filter(Boolean).join(" "),
    inputSchema: toolInputSchema(tool),
    annotations: {
      readOnlyHint: true,
      destructiveHint: false,
      idempotentHint: true,
      openWorldHint: false
    }
  };
}
