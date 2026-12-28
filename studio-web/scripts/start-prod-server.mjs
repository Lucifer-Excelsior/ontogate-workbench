// SPDX-License-Identifier: Apache-2.0
import path from "node:path";
import { pathToFileURL } from "node:url";

export const SECURITY_HEADERS = {
  "content-type": "application/problem+json",
  "cache-control": "no-store",
  "x-content-type-options": "nosniff",
  "x-frame-options": "DENY",
  "referrer-policy": "strict-origin-when-cross-origin",
  "permissions-policy": "camera=(), geolocation=(), microphone=()",
  "content-security-policy": "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'",
};

export const IMMUTABLE_FONT_CACHE_CONTROL = "public, max-age=31536000, immutable";

export const STATIC_ASSET_SECURITY_HEADERS = {
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "strict-origin-when-cross-origin",
  "Cross-Origin-Resource-Policy": "same-origin",
};

export function hasUnsafeRawProxyUrl(rawUrl) {
  if (typeof rawUrl !== "string") return false;
  const rawPath = rawUrl.split(/[?#]/, 1)[0] || "";
  const slashPath = rawPath.replaceAll("\\", "/");
  const collapsedPath = slashPath.replace(/\/+/g, "/").toLowerCase();
  let decodedPath = slashPath;
  for (let i = 0; i < 2; i += 1) {
    try {
      const next = decodeURIComponent(decodedPath);
      if (next === decodedPath) break;
      decodedPath = next;
    } catch {
      break;
    }
  }
  const normalizedRaw = path.posix.normalize(slashPath || "/").toLowerCase();
  const normalizedDecoded = path.posix.normalize(decodedPath.replaceAll("\\", "/") || "/").toLowerCase();
  const isPlatformPrefix = (p) => p === "/api/platform" || p.startsWith("/api/platform/") || p.startsWith("/api/platform;");
  if (
    !isPlatformPrefix(collapsedPath) &&
    !isPlatformPrefix(normalizedRaw) &&
    !isPlatformPrefix(normalizedDecoded)
  ) {
    return false;
  }
  if (rawPath.startsWith("//") || /\/\/|[\\;]/.test(rawPath)) {
    return true;
  }
  if (/%2e|%2f|%5c|%3b|%25(?:2e|2f|5c|3b)/i.test(rawPath)) {
    return true;
  }
  return /(^|\/)\.\.?(\/|$)/i.test(slashPath);
}

export function isImmutableFontPath(rawUrl) {
  if (typeof rawUrl !== "string") return false;
  const rawPath = rawUrl.split(/[?#]/, 1)[0] || "";
  return /^\/fonts\/[^/]+\.woff2$/i.test(rawPath);
}

export function isStaticAssetPath(rawUrl) {
  if (typeof rawUrl !== "string") return false;
  const rawPath = rawUrl.split(/[?#]/, 1)[0] || "";
  return rawPath.startsWith("/_next/static/");
}

function mergeHeaders(headers, overrides) {
  const overrideLower = new Set(Object.keys(overrides).map((k) => k.toLowerCase()));
  if (Array.isArray(headers)) {
    const next = [];
    for (let i = 0; i < headers.length; i += 2) {
      if (overrideLower.has(String(headers[i]).toLowerCase())) continue;
      next.push(headers[i], headers[i + 1]);
    }
    for (const [k, v] of Object.entries(overrides)) {
      next.push(k, v);
    }
    return next;
  }
  const next = {};
  for (const [key, value] of Object.entries(headers)) {
    if (overrideLower.has(key.toLowerCase())) continue;
    next[key] = value;
  }
  for (const [k, v] of Object.entries(overrides)) {
    next[k] = v;
  }
  return next;
}

export function applyImmutableFontCacheControl(res) {
  const originalWriteHead = res.writeHead.bind(res);
  res.writeHead = function patchedWriteHead(statusCode, ...rest) {
    if (statusCode === 200 || statusCode === 206 || statusCode === 304) {
      const overrides = { "Cache-Control": IMMUTABLE_FONT_CACHE_CONTROL };
      if (typeof rest[0] === "string") {
        if (rest[1] && typeof rest[1] === "object") {
          return originalWriteHead(statusCode, rest[0], mergeHeaders(rest[1], overrides));
        }
        res.setHeader("Cache-Control", IMMUTABLE_FONT_CACHE_CONTROL);
        return originalWriteHead(statusCode, rest[0]);
      }
      if (rest[0] && typeof rest[0] === "object") {
        return originalWriteHead(statusCode, mergeHeaders(rest[0], overrides));
      }
      res.setHeader("Cache-Control", IMMUTABLE_FONT_CACHE_CONTROL);
      return originalWriteHead(statusCode);
    }
    return originalWriteHead(statusCode, ...rest);
  };
}

export function applyStaticAssetSecurityHeaders(res) {
  for (const [k, v] of Object.entries(STATIC_ASSET_SECURITY_HEADERS)) {
    res.setHeader(k, v);
  }
  const originalWriteHead = res.writeHead.bind(res);
  res.writeHead = function patchedStaticWriteHead(statusCode, ...rest) {
    if (typeof rest[0] === "string") {
      if (rest[1] && typeof rest[1] === "object") {
        return originalWriteHead(statusCode, rest[0], mergeHeaders(rest[1], STATIC_ASSET_SECURITY_HEADERS));
      }
      return originalWriteHead(statusCode, rest[0]);
    }
    if (rest[0] && typeof rest[0] === "object") {
      return originalWriteHead(statusCode, mergeHeaders(rest[0], STATIC_ASSET_SECURITY_HEADERS));
    }
    return originalWriteHead(statusCode);
  };
}

export function attachServerMiddleware(server) {
  const existingListeners = server.listeners("request").slice();
  server.removeAllListeners("request");
  server.on("request", (req, res) => {
    if (hasUnsafeRawProxyUrl(req.url)) {
      res.writeHead(400, SECURITY_HEADERS);
      res.end(
        JSON.stringify({
          type: "about:blank",
          title: "Invalid proxy path",
          status: 400,
          detail: "Proxy path must not contain dot segments, repeated slashes, backslashes, or encoded path separators.",
        }),
      );
      return;
    }
    if (isImmutableFontPath(req.url)) {
      applyImmutableFontCacheControl(res);
    }
    if (isStaticAssetPath(req.url)) {
      applyStaticAssetSecurityHeaders(res);
    }
    for (const listener of existingListeners) {
      listener.call(server, req, res);
    }
  });
}

function parseArgs(argv) {
  let port = process.env.PORT ? Number.parseInt(process.env.PORT, 10) : 3100;
  let host = process.env.HOSTNAME || "0.0.0.0";
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if ((arg === "--port" || arg === "-p") && argv[i + 1]) {
      port = Number.parseInt(argv[++i], 10);
    } else if ((arg === "--hostname" || arg === "-H") && argv[i + 1]) {
      host = argv[++i];
    }
  }
  return { port, host };
}

const isEntrypoint =
  typeof process.argv[1] === "string" &&
  import.meta.url === pathToFileURL(process.argv[1]).href;

if (isEntrypoint) {
  const { startProdServer } = await import("../node_modules/vinext/dist/server/prod-server.js");
  const { port, host } = parseArgs(process.argv.slice(2));
  const { server } = await startProdServer({ port, host });
  attachServerMiddleware(server);
}
