#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
import { createHash, timingSafeEqual } from "node:crypto";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { StreamableHTTPServerTransport } from "@modelcontextprotocol/sdk/server/streamableHttp.js";
import { isInitializeRequest } from "@modelcontextprotocol/sdk/types.js";
import { loadConfig } from "./config.mjs";
import { createOntologyMcpServer } from "./server.mjs";

export const MAX_BODY_BYTES = 1024 * 1024; // 1 MiB ceiling against memory-exhaustion DoS
export const MIN_BEARER_TOKEN_LENGTH = 32;
const MAX_DRAIN_BYTES = MAX_BODY_BYTES * 4; // Bounded lingering drain so valid HTTP clients receive clean 413 instead of TCP RST

const LOOPBACK_HOSTS = new Set(["127.0.0.1", "localhost", "::1", "[::1]"]);
const WILDCARD_HOSTS = new Set(["0.0.0.0", "::", "[::]"]);

function normalizeHostEntry(host) {
  const trimmed = String(host || "").trim().toLowerCase();
  if (!trimmed) return "";
  return trimmed.includes(":") && !trimmed.startsWith("[") ? `[${trimmed}]` : trimmed;
}

function normalizeOrigin(origin) {
  if (typeof origin !== "string" || !origin.trim()) return null;
  try {
    const parsed = new URL(origin.trim());
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") return null;
    return parsed.origin;
  } catch {
    return null;
  }
}

export function validateBearerToken(bearerToken) {
  if (!bearerToken) return;
  if (typeof bearerToken !== "string" || bearerToken.trim().length < MIN_BEARER_TOKEN_LENGTH) {
    throw new Error(
      `MCP_BEARER_TOKEN must be at least ${MIN_BEARER_TOKEN_LENGTH} characters long when configured`,
    );
  }
}

export function isValidHostHeader(hostHeader, boundHost = "127.0.0.1", expectedPort = undefined, allowedHosts = []) {
  if (typeof hostHeader !== "string" || !hostHeader.trim()) return false;
  let parsed;
  try {
    parsed = new URL(`http://${hostHeader.trim()}`);
  } catch {
    return false;
  }
  if (
    parsed.username !== "" ||
    parsed.password !== "" ||
    parsed.pathname !== "/" ||
    parsed.search !== "" ||
    parsed.hash !== ""
  ) {
    return false;
  }
  const reqHost = parsed.hostname.toLowerCase();
  const normalizedBound = String(boundHost || "127.0.0.1").trim().toLowerCase();
  if (LOOPBACK_HOSTS.has(normalizedBound)) {
    if (!LOOPBACK_HOSTS.has(reqHost)) return false;
  } else if (WILDCARD_HOSTS.has(normalizedBound)) {
    const normalizedAllowed = Array.isArray(allowedHosts)
      ? allowedHosts.map(normalizeHostEntry).filter(Boolean)
      : [];
    if (normalizedAllowed.length === 0 || !normalizedAllowed.includes(reqHost)) {
      return false;
    }
  } else {
    const bracketedBound = normalizeHostEntry(normalizedBound);
    if (reqHost !== normalizedBound && reqHost !== bracketedBound) return false;
  }
  if (expectedPort !== undefined && expectedPort !== null && expectedPort !== "") {
    const effectivePort = parsed.port ? Number(parsed.port) : 80;
    if (effectivePort !== Number(expectedPort)) {
      return false;
    }
  }
  return true;
}

export function isAllowedOrigin(originHeader, allowedOrigins = []) {
  if (!originHeader) return true; // Non-browser CLI / stdio-bridge clients omit Origin
  const normalizedReqOrigin = normalizeOrigin(originHeader);
  if (!normalizedReqOrigin || !Array.isArray(allowedOrigins)) return false;
  const normalizedAllowed = allowedOrigins.map(normalizeOrigin).filter(Boolean);
  return normalizedAllowed.includes(normalizedReqOrigin);
}

function isJsonContentType(contentTypeHeader) {
  if (typeof contentTypeHeader !== "string") return false;
  const mediaType = contentTypeHeader.split(";", 1)[0].trim().toLowerCase();
  return mediaType === "application/json";
}

function sha256Digest(value) {
  return createHash("sha256").update(value, "utf8").digest();
}

export function isAuthorized(request, bearerToken) {
  if (!bearerToken) return true;
  const authHeader = request.headers.authorization;
  if (typeof authHeader !== "string") return false;
  const match = /^Bearer\s+(\S+)$/i.exec(authHeader.trim());
  if (!match) return false;
  const expectedDigest = sha256Digest(bearerToken);
  const actualDigest = sha256Digest(match[1]);
  return timingSafeEqual(expectedDigest, actualDigest);
}

class PayloadTooLargeError extends Error {
  constructor() {
    super(`Request body exceeds ${MAX_BODY_BYTES} byte limit`);
  }
}

function readJsonBody(request, maxBytes = MAX_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    let overflowed = false;
    let settled = false;

    const declared = Number(request.headers["content-length"]);
    if (Number.isFinite(declared) && declared > maxBytes) {
      overflowed = true;
    }

    const cleanup = () => {
      request.removeListener("data", onData);
      request.removeListener("end", onEnd);
      request.removeListener("error", onError);
    };

    const onData = (chunk) => {
      total += chunk.length;
      if (overflowed || total > maxBytes) {
        overflowed = true;
        chunks.length = 0; // Discard payload bytes without buffering in memory
        if (total > MAX_DRAIN_BYTES) {
          settled = true;
          cleanup();
          request.pause();
          reject(new PayloadTooLargeError());
        }
        return;
      }
      chunks.push(chunk);
    };

    const onEnd = () => {
      if (settled) return;
      settled = true;
      cleanup();
      if (overflowed) {
        reject(new PayloadTooLargeError());
        return;
      }
      if (!chunks.length) {
        resolve(undefined);
        return;
      }
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8")));
      } catch (err) {
        reject(err);
      }
    };

    const onError = (err) => {
      if (settled) return;
      settled = true;
      cleanup();
      reject(err);
    };

    request.on("data", onData);
    request.on("end", onEnd);
    request.on("error", onError);
  });
}

export function createMcpHttpServer(config = {}, serverFactory = createOntologyMcpServer) {
  validateBearerToken(config?.bearerToken);
  const boundHost = config?.httpHost || "127.0.0.1";
  const normalizedBound = String(boundHost).trim().toLowerCase();
  const allowedHosts = Array.isArray(config?.allowedHosts)
    ? config.allowedHosts.map(normalizeHostEntry).filter(Boolean)
    : [];
  const allowedOrigins = Array.isArray(config?.allowedOrigins)
    ? config.allowedOrigins.map((entry) => {
      const normalized = normalizeOrigin(entry);
      if (!normalized) throw new Error(`Invalid MCP_ALLOWED_ORIGINS entry: ${entry}`);
      return normalized;
    })
    : [];
  if (!LOOPBACK_HOSTS.has(normalizedBound) && !config?.bearerToken) {
    throw new Error("MCP_BEARER_TOKEN is required when MCP_HTTP_HOST is not loopback");
  }
  if (WILDCARD_HOSTS.has(normalizedBound) && allowedHosts.length === 0) {
    throw new Error("MCP_ALLOWED_HOSTS is required when MCP_HTTP_HOST is a wildcard address (0.0.0.0 or ::)");
  }
  if (config?.platformGatewayToken && !config?.bearerToken) {
    throw new Error("MCP_BEARER_TOKEN is required in HTTP mode when PLATFORM_API_GATEWAY_TOKEN is configured");
  }
  const httpServer = createServer(async (request, response) => {
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("X-Frame-Options", "DENY");
    response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
    response.setHeader("Permissions-Policy", "camera=(), geolocation=(), microphone=()");
    response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
    response.setHeader("Cache-Control", "no-store");
    try {
      const listeningPort = typeof httpServer.address === "function" ? httpServer.address()?.port : config?.httpPort;
      if (!isValidHostHeader(request.headers.host, boundHost, listeningPort || config?.httpPort, allowedHosts)) {
        response.writeHead(403, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Forbidden host" }));
        return;
      }
      if (request.url === "/health" && request.method === "GET") {
        response.writeHead(200, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ status: "ok", service: "ontogate-mcp-server" }));
        return;
      }
      if (request.url !== "/mcp") {
        response.writeHead(404, { "cache-control": "no-store" }).end();
        return;
      }
      if (String(request.headers["sec-fetch-site"] || "").trim().toLowerCase() === "cross-site") {
        response.writeHead(403, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Forbidden cross-site request" }));
        return;
      }
      if (!isAllowedOrigin(request.headers.origin, allowedOrigins)) {
        response.writeHead(403, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Forbidden origin" }));
        return;
      }
      if (!isAuthorized(request, config.bearerToken)) {
        response.writeHead(401, { "content-type": "application/json", "www-authenticate": "Bearer", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Unauthorized" }));
        return;
      }
      if (request.method !== "POST") {
        response.writeHead(405, { allow: "POST", "cache-control": "no-store" }).end();
        return;
      }
      if (!isJsonContentType(request.headers["content-type"])) {
        response.writeHead(415, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Content-Type must be application/json" }));
        return;
      }

      const requestBody = await readJsonBody(request);
      if (!isInitializeRequest(requestBody) && requestBody?.jsonrpc !== "2.0") {
        response.writeHead(400, { "content-type": "application/json", "cache-control": "no-store" });
        response.end(JSON.stringify({ error: "Invalid MCP request" }));
        return;
      }
      const transport = new StreamableHTTPServerTransport({
        sessionIdGenerator: undefined,
        enableJsonResponse: true
      });
      const server = serverFactory(config);
      response.on("close", () => {
        void transport.close();
        void server.close();
      });
      await server.connect(transport);
      await transport.handleRequest(request, response, requestBody);
    } catch (error) {
      if (error instanceof PayloadTooLargeError) {
        if (!response.headersSent) {
          response.writeHead(413, { "content-type": "application/json", "cache-control": "no-store", connection: "close" });
        }
        if (!response.writableEnded) {
          response.end(JSON.stringify({ error: error.message }), () => {
            if (!request.complete) request.socket?.destroy();
          });
        }
        return;
      }
      if (error instanceof SyntaxError) {
        if (!response.headersSent) response.writeHead(400, { "content-type": "application/json", "cache-control": "no-store" });
        if (!response.writableEnded) response.end(JSON.stringify({ error: "Malformed JSON body" }));
        return;
      }
      if (!response.headersSent) response.writeHead(500, { "content-type": "application/json", "cache-control": "no-store" });
      if (!response.writableEnded) response.end(JSON.stringify({ error: "Internal MCP server error" }));
    }
  });
  httpServer.headersTimeout = 10_000;
  httpServer.requestTimeout = 30_000;
  return httpServer;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const config = loadConfig();
  const httpServer = createMcpHttpServer(config);
  httpServer.listen(config.httpPort, config.httpHost, () => {
    console.error(`OntoGate MCP Server listening on http://${config.httpHost}:${config.httpPort}/mcp`);
  });

  for (const signal of ["SIGINT", "SIGTERM"]) {
    process.on(signal, () => httpServer.close(() => process.exit(0)));
  }
}
