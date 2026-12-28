// SPDX-License-Identifier: Apache-2.0
/** Cloudflare Worker entry point for the vinext-starter template. */
import { handleImageOptimization, DEFAULT_DEVICE_SIZES, DEFAULT_IMAGE_SIZES } from "vinext/server/image-optimization";
import handler from "vinext/server/app-router-entry";

interface Env {
  ASSETS?: { fetch(request: Request): Promise<Response> };
  PLATFORM_API_BASE_URL?: string;
  PLATFORM_DOCUMENT_EVIDENCE_STUDIO_ENABLED?: string;
  PLATFORM_API_GATEWAY_TOKEN?: string;
  PLATFORM_TENANT_ID?: string;
  PLATFORM_ORGANIZATION_ID?: string;
  PLATFORM_DEMO_LOGIN_ENABLED?: string;
  PLATFORM_DEMO_USERNAME?: string;
  PLATFORM_DEMO_PASSWORD?: string;
  PLATFORM_DEMO_CREDENTIAL_HINT?: string;
  PLATFORM_DEMO_SESSION_SECRET?: string;
  PLATFORM_DEMO_SESSION_COOKIE_NAME?: string;
  PLATFORM_DEMO_ACTOR_ID?: string;
  PLATFORM_DEMO_DISPLAY_NAME?: string;
  PLATFORM_DEMO_PRIVATE_USERNAME?: string;
  PLATFORM_DEMO_PRIVATE_PASSWORD?: string;
  PLATFORM_DEMO_PRIVATE_ACTOR_ID?: string;
  PLATFORM_DEMO_PRIVATE_DISPLAY_NAME?: string;
  PLATFORM_ENTERPRISE_HEADER_AUTH_ENABLED?: string;
  PLATFORM_ENTERPRISE_HEADER_AUTH_SECRET?: string;
  STUDIO_ALLOW_LOCAL_DEV_IDENTITY?: string;
  PLATFORM_TRUST_PROXY_HEADERS?: string;
  IMAGES?: {
    input(stream: ReadableStream): {
      transform(options: Record<string, unknown>): {
        output(options: { format: string; quality: number }): Promise<{ response(): Response }>;
      };
    };
  };
}

interface ExecutionContext {
  waitUntil(promise: Promise<unknown>): void;
  passThroughOnException(): void;
}

type DemoAccount = {
  username: string;
  password: string;
  actorId: string;
  displayName: string;
};

type DemoLoginConfig = {
  enabled: boolean;
  credentialHint: string;
  publicAccount: DemoAccount;
  privateAccount?: DemoAccount;
  sessionSecret: string;
  sessionCookieName: string;
  tenantId: string;
  organizationId: string;
};

type DemoSession = {
  version: 1;
  username: string;
  actorId: string;
  displayName: string;
  expiresAt: number;
  nonce: string;
};

const DEFAULT_DEMO_SESSION_COOKIE = "ontology_demo_session";
const SAFE_COOKIE_NAME = /^[A-Za-z0-9_-]{1,64}$/;
const DEMO_SESSION_LIFETIME_SECONDS = 8 * 60 * 60;
const DEMO_LOGIN_WINDOW_MS = 15 * 60 * 1_000;
const DEMO_LOGIN_MAX_FAILURES = 5;
const DEMO_LOGIN_MAX_TRACKED_CLIENTS = 2_048;
const demoLoginAttempts = new Map<string, { failures: number; windowStartedAt: number; blockedUntil: number }>();

function pruneDemoLoginAttempts(now: number) {
  for (const [key, entry] of demoLoginAttempts) {
    if (now - entry.windowStartedAt >= DEMO_LOGIN_WINDOW_MS && entry.blockedUntil <= now) {
      demoLoginAttempts.delete(key);
    }
  }
  while (demoLoginAttempts.size >= DEMO_LOGIN_MAX_TRACKED_CLIENTS) {
    const oldestKey = demoLoginAttempts.keys().next().value;
    if (!oldestKey) break;
    demoLoginAttempts.delete(oldestKey);
  }
}

function demoConfig(runtimeEnv: Env): DemoLoginConfig {
  const enabled = runtimeEnv.PLATFORM_DEMO_LOGIN_ENABLED?.trim().toLowerCase() === "true";
  const privateUsername = runtimeEnv.PLATFORM_DEMO_PRIVATE_USERNAME?.trim() || "";
  const privatePassword = runtimeEnv.PLATFORM_DEMO_PRIVATE_PASSWORD || "";
  const privateConfigured = Boolean(privateUsername || privatePassword);
  const config = {
    enabled,
    credentialHint: runtimeEnv.PLATFORM_DEMO_CREDENTIAL_HINT?.trim() || "",
    publicAccount: {
      username: runtimeEnv.PLATFORM_DEMO_USERNAME?.trim() || "",
      password: runtimeEnv.PLATFORM_DEMO_PASSWORD || "",
      actorId: runtimeEnv.PLATFORM_DEMO_ACTOR_ID?.trim() || "urn:user:demo:public",
      displayName: runtimeEnv.PLATFORM_DEMO_DISPLAY_NAME?.trim() || "Public Demo User",
    },
    privateAccount: privateConfigured ? {
      username: privateUsername,
      password: privatePassword,
      actorId: runtimeEnv.PLATFORM_DEMO_PRIVATE_ACTOR_ID?.trim() || "urn:user:demo:test",
      displayName: runtimeEnv.PLATFORM_DEMO_PRIVATE_DISPLAY_NAME?.trim() || "Platform Maintainer",
    } : undefined,
    sessionSecret: runtimeEnv.PLATFORM_DEMO_SESSION_SECRET || "",
    sessionCookieName: runtimeEnv.PLATFORM_DEMO_SESSION_COOKIE_NAME?.trim() || DEFAULT_DEMO_SESSION_COOKIE,
    tenantId: runtimeEnv.PLATFORM_TENANT_ID?.trim() || "",
    organizationId: runtimeEnv.PLATFORM_ORGANIZATION_ID?.trim() || "",
  };
  if (enabled && (!config.publicAccount.username || !config.publicAccount.password
    || config.sessionSecret.length < 32 || !config.tenantId || !config.organizationId)) {
    throw new Error("Demo login is enabled but its server-side configuration is incomplete");
  }
  if (!SAFE_COOKIE_NAME.test(config.sessionCookieName)) {
    throw new Error("Demo session cookie name must contain 1-64 letters, digits, underscores or hyphens");
  }
  if (enabled && privateConfigured && (!privateUsername || !privatePassword)) {
    throw new Error("Private demo login requires both a username and password");
  }
  if (enabled && config.privateAccount?.username === config.publicAccount.username) {
    throw new Error("Public and private demo usernames must be different");
  }
  if (enabled && config.privateAccount?.actorId === config.publicAccount.actorId) {
    throw new Error("Public and private demo actor IDs must be different");
  }
  return config;
}

function base64Url(value: Uint8Array): string {
  let binary = "";
  for (const byte of value) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function fromBase64Url(value: string): Uint8Array {
  const padding = "=".repeat((4 - value.length % 4) % 4);
  const binary = atob(value.replace(/-/g, "+").replace(/_/g, "/") + padding);
  return Uint8Array.from(binary, (character) => character.charCodeAt(0));
}

async function hmac(value: string, secret: string): Promise<Uint8Array> {
  const encoder = new TextEncoder();
  const key = await crypto.subtle.importKey("raw", encoder.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return new Uint8Array(await crypto.subtle.sign("HMAC", key, encoder.encode(value)));
}

async function secureEquals(left: string, right: string, secret: string): Promise<boolean> {
  const [leftDigest, rightDigest] = await Promise.all([hmac(left, secret), hmac(right, secret)]);
  let difference = leftDigest.length ^ rightDigest.length;
  for (let index = 0; index < Math.max(leftDigest.length, rightDigest.length); index += 1) {
    difference |= (leftDigest[index] || 0) ^ (rightDigest[index] || 0);
  }
  return difference === 0;
}

function cookieValue(request: Request, name: string): string | null {
  const cookies = request.headers.get("cookie") || "";
  for (const item of cookies.split(";")) {
    const separator = item.indexOf("=");
    if (separator < 0 || item.slice(0, separator).trim() !== name) continue;
    return item.slice(separator + 1).trim();
  }
  return null;
}

async function issueDemoSession(config: DemoLoginConfig, account: DemoAccount): Promise<string> {
  const session: DemoSession = {
    version: 1,
    username: account.username,
    actorId: account.actorId,
    displayName: account.displayName,
    expiresAt: Math.floor(Date.now() / 1_000) + DEMO_SESSION_LIFETIME_SECONDS,
    nonce: crypto.randomUUID(),
  };
  const payload = base64Url(new TextEncoder().encode(JSON.stringify(session)));
  return `${payload}.${base64Url(await hmac(payload, config.sessionSecret))}`;
}

async function readDemoSession(request: Request, config: DemoLoginConfig): Promise<DemoSession | null> {
  if (!config.enabled) return null;
  const token = cookieValue(request, config.sessionCookieName);
  if (!token) return null;
  const separator = token.lastIndexOf(".");
  if (separator <= 0) return null;
  const payload = token.slice(0, separator);
  try {
    const suppliedSignature = fromBase64Url(token.slice(separator + 1));
    const expectedSignature = await hmac(payload, config.sessionSecret);
    let difference = suppliedSignature.length ^ expectedSignature.length;
    for (let index = 0; index < Math.max(suppliedSignature.length, expectedSignature.length); index += 1) {
      difference |= (suppliedSignature[index] || 0) ^ (expectedSignature[index] || 0);
    }
    if (difference !== 0) return null;
    const session = JSON.parse(new TextDecoder().decode(fromBase64Url(payload))) as DemoSession;
    const account = [config.publicAccount, config.privateAccount].find((candidate) => candidate
      && candidate.username === session.username
      && candidate.actorId === session.actorId
      && candidate.displayName === session.displayName);
    if (session.version !== 1 || !account
      || !Number.isSafeInteger(session.expiresAt) || session.expiresAt <= Math.floor(Date.now() / 1_000)) return null;
    return session;
  } catch {
    return null;
  }
}

async function enterpriseIdentity(request: Request, runtimeEnv: Env): Promise<{ actorId: string; displayName: string } | null> {
  if (runtimeEnv.PLATFORM_ENTERPRISE_HEADER_AUTH_ENABLED?.trim().toLowerCase() !== "true") return null;
  const secret = runtimeEnv.PLATFORM_ENTERPRISE_HEADER_AUTH_SECRET || "";
  if (secret.length < 32) throw new Error("Enterprise header authentication requires a 32-character trusted-proxy secret");
  const presentedSecret = request.headers.get("x-ontology-enterprise-identity-secret") || "";
  if (!(await secureEquals(presentedSecret, secret, secret))) return null;
  const email = request.headers.get("oai-authenticated-user-email")?.trim().toLowerCase();
  if (!email) return null;
  const encodedName = request.headers.get("oai-authenticated-user-full-name");
  const encoding = request.headers.get("oai-authenticated-user-full-name-encoding");
  let displayName = email;
  if (encodedName && encoding === "percent-encoded-utf-8") {
    try { displayName = decodeURIComponent(encodedName); } catch { displayName = email; }
  }
  return { actorId: `mailto:${email}`, displayName };
}

function requestClientKey(request: Request, runtimeEnv: Env): string {
  // Only trust cf-connecting-ip when running behind Cloudflare edge (request.cf present).
  const onCloudflare = typeof (request as Request & { cf?: unknown }).cf === "object"
    && (request as Request & { cf?: unknown }).cf !== null;
  if (onCloudflare) {
    const cfIp = request.headers.get("cf-connecting-ip")?.trim();
    if (cfIp) return `cf:${cfIp}`;
  }
  // Only trust X-Forwarded-For when the deployment explicitly opts into a trusted reverse proxy.
  if (runtimeEnv.PLATFORM_TRUST_PROXY_HEADERS?.trim().toLowerCase() === "true") {
    const forwarded = request.headers.get("x-forwarded-for")
      ?.split(",")
      .map((value) => value.trim())
      .filter(Boolean);
    const peer = forwarded?.at(-1);
    if (peer) return `xff:${peer}`;
  }
  // Never use attacker-controlled Host/url.host to partition login rate limits.
  return "direct:shared";
}

class LoginPayloadTooLargeError extends Error {
  constructor() {
    super("Login request payload is too large.");
  }
}

async function readBoundedJson<T>(request: Request, maxBytes: number): Promise<T> {
  const declaredHeader = request.headers.get("content-length");
  if (declaredHeader !== null) {
    const declared = Number(declaredHeader);
    if (!Number.isFinite(declared) || declared < 0 || declared > maxBytes) {
      throw new LoginPayloadTooLargeError();
    }
  }
  if (!request.body) throw new Error("empty request body");
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let totalBytes = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      totalBytes += value.byteLength;
      if (totalBytes > maxBytes) {
        await reader.cancel().catch(() => {});
        throw new LoginPayloadTooLargeError();
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const buffer = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    buffer.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return JSON.parse(new TextDecoder().decode(buffer)) as T;
}

function sanitizeReturnTo(requested: string | null, baseUrl: URL): string {
  if (!requested) return "/";
  if (!/^\/(?![/\\])/.test(requested) || /[\x00-\x1f\x7f\\]/.test(requested)) return "/";
  try {
    const resolved = new URL(requested, baseUrl);
    if (resolved.origin !== baseUrl.origin) return "/";
  } catch {
    return "/";
  }
  return requested;
}

function sameOriginWrite(request: Request): boolean {
  if (request.headers.get("sec-fetch-site")?.toLowerCase() === "cross-site") return false;
  const origin = request.headers.get("origin");
  if (!origin) return false;
  try { return new URL(origin).origin === new URL(request.url).origin; } catch { return false; }
}

function demoCookie(config: DemoLoginConfig, token: string, secure: boolean): string {
  return `${config.sessionCookieName}=${token}; Path=/; Max-Age=${DEMO_SESSION_LIFETIME_SECONDS}; HttpOnly; SameSite=Strict${secure ? "; Secure" : ""}`;
}

function expiredDemoCookie(config: DemoLoginConfig, secure: boolean): string {
  return `${config.sessionCookieName}=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict${secure ? "; Secure" : ""}`;
}

function buildContentSecurityPolicy(scriptNonce?: string): string {
  const scriptSrc = scriptNonce ? `'self' 'nonce-${scriptNonce}'` : "'self'";
  return `default-src 'self'; script-src ${scriptSrc}; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'`;
}

const STRICT_CONTENT_SECURITY_POLICY = buildContentSecurityPolicy();

const BASE_SECURITY_HEADERS: ReadonlyArray<readonly [string, string]> = [
  ["x-content-type-options", "nosniff"],
  ["x-frame-options", "DENY"],
  ["referrer-policy", "strict-origin-when-cross-origin"],
  ["permissions-policy", "camera=(), geolocation=(), microphone=()"],
  ["content-security-policy", STRICT_CONTENT_SECURITY_POLICY],
];

function createScriptNonce(): string {
  const bytes = new Uint8Array(16);
  crypto.getRandomValues(bytes);
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

function attachSecurityHeaders(response: Response, htmlCsp?: string): Response {
  const headers = new Headers(response.headers);
  for (const [name, value] of BASE_SECURITY_HEADERS) {
    headers.set(name, value);
  }
  const contentType = headers.get("content-type")?.toLowerCase() || "";
  if (htmlCsp && contentType.includes("text/html")) {
    headers.set("content-security-policy", htmlCsp);
  }
  const body = response.status === 204 || response.status === 205 || response.status === 304
    ? null
    : response.body;
  const wrapped = new Response(body, {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
  for (const sym of Object.getOwnPropertySymbols(response)) {
    const key = Symbol.keyFor(sym);
    if (!key || !key.startsWith("vinext.")) continue;
    const desc = Object.getOwnPropertyDescriptor(response, sym);
    if (desc) {
      Object.defineProperty(wrapped, sym, desc);
    }
  }
  return wrapped;
}

function hasUnsafeProxyPath(rawUrl: string, pathname: string): boolean {
  const rawPath = rawUrl.replace(/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^/?#]*/, "").split(/[?#]/, 1)[0] || "";
  for (const candidate of [rawPath, pathname]) {
    if (/%2e|%2f|%5c|%3b|%25(?:2e|2f|5c|3b)|[\\;]/i.test(candidate)) return true;
    if (candidate.split("/").some((segment) => segment === "..")) return true;
  }
  return false;
}

function problemResponse(
  status: number,
  title: string,
  detail: string,
  extraHeaders: Record<string, string> = {},
): Response {
  return new Response(
    JSON.stringify({
      type: "about:blank",
      title,
      status,
      detail,
      timestamp: new Date().toISOString(),
    }),
    {
      status,
      headers: {
        "content-type": "application/problem+json; charset=utf-8",
        "cache-control": "no-store",
        ...extraHeaders,
      },
    },
  );
}

async function demoAuthResponse(request: Request, config: DemoLoginConfig, runtimeEnv: Env): Promise<Response> {
  const url = new URL(request.url);
  if (url.pathname === "/api/demo-auth/status" && request.method === "GET") {
    const session = await readDemoSession(request, config);
    return Response.json({
      enabled: config.enabled,
      authenticated: Boolean(session),
      usernameHint: config.enabled ? config.publicAccount.username : null,
      credentialHint: config.enabled ? config.credentialHint || null : null,
      currentUsername: session?.username || null,
      displayName: session?.displayName || (config.enabled ? config.publicAccount.displayName : null),
    }, { headers: { "cache-control": "no-store" } });
  }
  if (url.pathname === "/api/demo-auth/logout" && request.method === "POST") {
    if (!sameOriginWrite(request)) return problemResponse(403, "Forbidden", "A same-origin request is required");
    return new Response(null, { status: 204, headers: { "set-cookie": expiredDemoCookie(config, url.protocol === "https:"), "cache-control": "no-store" } });
  }
  if (url.pathname !== "/api/demo-auth/login" || request.method !== "POST") {
    return problemResponse(404, "Not Found", "Demo authentication route not found");
  }
  if (!config.enabled) return problemResponse(404, "Not Found", "Demo login is not enabled");
  if (!sameOriginWrite(request)) return problemResponse(403, "Forbidden", "A same-origin request is required");
  const clientKey = requestClientKey(request, runtimeEnv);
  const now = Date.now();
  const attempts = demoLoginAttempts.get(clientKey);
  if (attempts?.blockedUntil && attempts.blockedUntil > now) {
    return problemResponse(429, "Too Many Requests", "Too many login attempts. Please try again later.");
  }
  let credentials: { username?: string; password?: string };
  try {
    const parsed = await readBoundedJson<unknown>(request, 2_048);
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return problemResponse(400, "Bad Request", "Invalid login request payload.");
    }
    credentials = parsed as { username?: string; password?: string };
  } catch (error) {
    if (error instanceof LoginPayloadTooLargeError) {
      return problemResponse(413, "Payload Too Large", error.message);
    }
    return problemResponse(400, "Bad Request", "Invalid login request payload.");
  }
  const accounts = [config.publicAccount, config.privateAccount].filter((account): account is DemoAccount => Boolean(account));
  const matches = await Promise.all(accounts.map(async (account) => {
    const [usernameMatches, passwordMatches] = await Promise.all([
      secureEquals(credentials.username || "", account.username, config.sessionSecret),
      secureEquals(credentials.password || "", account.password, config.sessionSecret),
    ]);
    return usernameMatches && passwordMatches;
  }));
  const account = accounts[matches.findIndex(Boolean)];
  if (!account) {
    pruneDemoLoginAttempts(now);
    const resetWindow = !attempts || now - attempts.windowStartedAt >= DEMO_LOGIN_WINDOW_MS;
    const failures = resetWindow ? 1 : attempts.failures + 1;
    demoLoginAttempts.set(clientKey, {
      failures,
      windowStartedAt: resetWindow ? now : attempts.windowStartedAt,
      blockedUntil: failures >= DEMO_LOGIN_MAX_FAILURES ? now + DEMO_LOGIN_WINDOW_MS : 0,
    });
    return problemResponse(401, "Unauthorized", "Invalid username or password.");
  }
  demoLoginAttempts.delete(clientKey);
  const token = await issueDemoSession(config, account);
  return Response.json({ actorId: account.actorId, displayName: account.displayName, expiresInSeconds: DEMO_SESSION_LIFETIME_SECONDS }, {
    headers: { "set-cookie": demoCookie(config, token, url.protocol === "https:"), "cache-control": "no-store" },
  });
}

// Image security config. SVG sources with .svg extension auto-skip the
// optimization endpoint on the client side (served directly, no proxy).
// To route SVGs through the optimizer (with security headers), set
// dangerouslyAllowSVG: true in next.config.js and uncomment below:
// const imageConfig: ImageConfig = { dangerouslyAllowSVG: true };

async function handleFetch(
  request: Request,
  env: Env | undefined,
  ctx: ExecutionContext,
  cspState: { htmlCsp?: string },
): Promise<Response> {
    const url = new URL(request.url);
    // `vinext start` runs the compiled worker in a regular Node process and
    // does not provide Cloudflare bindings. Keep production-container settings
    // server-side by reading process.env only for that runtime.
    const runtimeEnv = env || (process.env as unknown as Env);
    let demo: DemoLoginConfig;
    try {
      demo = demoConfig(runtimeEnv);
    } catch (error) {
      return problemResponse(
        503,
        "Demo authentication unavailable",
        error instanceof Error ? error.message : "Demo authentication is misconfigured",
      );
    }
    let enterprise: { actorId: string; displayName: string } | null = null;
    try {
      enterprise = await enterpriseIdentity(request, runtimeEnv);
    } catch (error) {
      return problemResponse(
        503,
        "Enterprise authentication unavailable",
        error instanceof Error ? error.message : "Enterprise header authentication is misconfigured",
      );
    }
    const demoSession = await readDemoSession(request, demo);

    if (url.pathname.startsWith("/api/demo-auth/")) return demoAuthResponse(request, demo, runtimeEnv);

    if (url.pathname.startsWith("/api/platform/")) {
      if (hasUnsafeProxyPath(request.url, url.pathname)) {
        return problemResponse(400, "Bad Request", "Invalid platform API path");
      }
      const base = new URL((runtimeEnv.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1").replace(/\/+$/, ""));
      const basePath = base.pathname.replace(/\/+$/, "");
      const apiPath = url.pathname.slice("/api/platform".length);
      let target: URL;
      try {
        target = new URL(`${base.origin}${basePath}${apiPath}${url.search}`);
      } catch {
        return problemResponse(400, "Bad Request", "Invalid platform API target URL");
      }
      if (
        target.origin !== base.origin ||
        !(target.pathname === basePath || target.pathname.startsWith(`${basePath}/`))
      ) {
        return problemResponse(400, "Bad Request", "Platform API path escapes configured base path");
      }
      const headers = new Headers();
      const contentType = request.headers.get("content-type");
      if (contentType) headers.set("content-type", contentType);
      const cookie = request.headers.get("cookie");
      if (cookie) headers.set("cookie", cookie);
      const authorization = request.headers.get("authorization");
      if (authorization) headers.set("authorization", authorization);
      const origin = request.headers.get("origin");
      if (origin) headers.set("origin", origin);
      const fetchSite = request.headers.get("sec-fetch-site");
      if (fetchSite) headers.set("sec-fetch-site", fetchSite);
      headers.set("accept", request.headers.get("accept") || "application/json");
      const localHost = ["localhost", "127.0.0.1", "::1", "[::1]"].includes(url.hostname);
      const explicitLocalDev = runtimeEnv.STUDIO_ALLOW_LOCAL_DEV_IDENTITY?.trim().toLowerCase() === "true";
      const enterpriseEnabled = runtimeEnv.PLATFORM_ENTERPRISE_HEADER_AUTH_ENABLED?.trim().toLowerCase() === "true";
      const hasGatewayToken = Boolean(runtimeEnv.PLATFORM_API_GATEWAY_TOKEN?.trim());
      // Never trust a spoofable Host header alone to activate local dev identity or attach gateway credentials.
      // Local dev identity requires explicit opt-in via STUDIO_ALLOW_LOCAL_DEV_IDENTITY="true" on loopback hosts.
      const allowLocalDevIdentity = localHost && explicitLocalDev && !demo.enabled && !enterpriseEnabled;
      const isStateChanging = !["GET", "HEAD", "OPTIONS"].includes(request.method.toUpperCase());
      if (isStateChanging) {
        if (fetchSite?.toLowerCase() === "cross-site") {
          return problemResponse(403, "Forbidden", "Cross-origin state-changing request rejected");
        }
        const requiresSameOrigin = allowLocalDevIdentity || demo.enabled || enterpriseEnabled || Boolean(cookie) || origin !== null || fetchSite !== null;
        if (requiresSameOrigin && !sameOriginWrite(request)) {
          return problemResponse(403, "Forbidden", "A same-origin request is required for state-changing operations");
        }
      }
      const localActorId = allowLocalDevIdentity ? request.headers.get("x-studio-actor-id") : null;
      const localActorName = allowLocalDevIdentity ? request.headers.get("x-studio-actor-name") : null;
      const localTenantId = allowLocalDevIdentity ? request.headers.get("x-studio-tenant-id") : null;
      const localOrganizationId = allowLocalDevIdentity ? request.headers.get("x-studio-organization-id") : null;
      const actorId = enterprise
        ? enterprise.actorId
        : demoSession
          ? demoSession.actorId
          : allowLocalDevIdentity
            ? localActorId || "urn:user:local-owner"
            : null;
      let actorName = enterprise?.displayName || demoSession?.displayName || null;
      if (!enterprise && !demoSession && allowLocalDevIdentity) {
        actorName = localActorName || encodeURIComponent("Local Owner");
      }
      if (actorId) headers.set("x-actor-id", actorId);
      if (actorName) headers.set("x-actor-name", enterprise || demoSession ? encodeURIComponent(actorName) : actorName);
      const tenantId = enterprise
        ? request.headers.get("oai-authenticated-user-tenant-id") || runtimeEnv.PLATFORM_TENANT_ID
        : demoSession
          ? runtimeEnv.PLATFORM_TENANT_ID
          : allowLocalDevIdentity
            ? localTenantId || "urn:tenant:local"
            : runtimeEnv.PLATFORM_TENANT_ID;
      const organizationId = enterprise
        ? request.headers.get("oai-authenticated-user-organization-id") || runtimeEnv.PLATFORM_ORGANIZATION_ID
        : demoSession
          ? runtimeEnv.PLATFORM_ORGANIZATION_ID
          : allowLocalDevIdentity
            ? localOrganizationId || "urn:organization:local"
            : runtimeEnv.PLATFORM_ORGANIZATION_ID;
      if (tenantId) headers.set("x-tenant-id", tenantId);
      if (organizationId) headers.set("x-organization-id", organizationId);
      const gatewayAuthorized = Boolean(enterprise || demoSession || allowLocalDevIdentity);
      if (hasGatewayToken && gatewayAuthorized) {
        headers.set("x-platform-gateway-token", runtimeEnv.PLATFORM_API_GATEWAY_TOKEN!);
      }

      try {
        const hasBody = request.method !== "GET" && request.method !== "HEAD";
        const upstreamInit: RequestInit & { duplex?: "half" } = {
          method: request.method,
          headers,
          body: hasBody ? request.body : undefined,
          redirect: "manual",
          // Required by Node's fetch implementation for a streamed request
          // body; harmless in the Cloudflare Worker runtime.
          ...(hasBody ? { duplex: "half" as const } : {}),
        };
        const upstream = await fetch(target, upstreamInit);

        const responseHeaders = new Headers();
        for (const name of ["content-type", "content-disposition", "content-length"]) {
          const value = upstream.headers.get(name);
          if (value) responseHeaders.set(name, value);
        }
        const upstreamHeaders = upstream.headers as Headers & { getSetCookie?: () => string[] };
        const setCookies = typeof upstreamHeaders.getSetCookie === "function" ? upstreamHeaders.getSetCookie() : [];
        if (setCookies.length > 0) {
          for (const cookie of setCookies) {
            responseHeaders.append("set-cookie", cookie);
          }
        } else {
          const singleCookie = upstream.headers.get("set-cookie");
          if (singleCookie) responseHeaders.append("set-cookie", singleCookie);
        }
        responseHeaders.set("cache-control", "no-store");
        if (upstream.status === 204 || upstream.status === 205) {
          responseHeaders.delete("content-length");
          responseHeaders.set("content-type", "application/json");
          responseHeaders.set("x-platform-upstream-status", String(upstream.status));
          return new Response("null", { status: 200, headers: responseHeaders });
        }
        return new Response(request.method === "HEAD" ? null : upstream.body, {
          status: upstream.status,
          headers: responseHeaders,
        });
      } catch (error) {
        return problemResponse(
          502,
          "Platform API unavailable",
          error instanceof Error ? error.message : "Unable to reach the platform API",
        );
      }
    }

    const htmlNavigation = request.method === "GET" && (request.headers.get("accept") || "").includes("text/html");
    if (demo.enabled && htmlNavigation && url.pathname !== "/login" && !enterprise && !demoSession) {
      const returnTo = `${url.pathname}${url.search}`;
      return Response.redirect(new URL(`/login?returnTo=${encodeURIComponent(returnTo)}`, url), 302);
    }
    if (demo.enabled && htmlNavigation && url.pathname === "/login" && (enterprise || demoSession)) {
      const returnTo = sanitizeReturnTo(url.searchParams.get("returnTo"), url);
      return Response.redirect(new URL(returnTo, url), 302);
    }

    if (url.pathname === "/_vinext/image") {
      if (!runtimeEnv.ASSETS || !runtimeEnv.IMAGES) {
        return new Response("Image optimization is unavailable in the Node container runtime", { status: 501 });
      }
      const allowedWidths = [...DEFAULT_DEVICE_SIZES, ...DEFAULT_IMAGE_SIZES];
      return handleImageOptimization(request, {
        fetchAsset: (path) => runtimeEnv.ASSETS!.fetch(new Request(new URL(path, request.url))),
        transformImage: async (body, { width, format, quality }) => {
          const result = await runtimeEnv.IMAGES!.input(body).transform(width > 0 ? { width } : {}).output({ format, quality });
          return result.response();
        },
      }, allowedWidths);
    }

    const htmlCsp = buildContentSecurityPolicy(createScriptNonce());
    cspState.htmlCsp = htmlCsp;
    const nextHeaders = new Headers(request.headers);
    nextHeaders.set("content-security-policy", htmlCsp);
    nextHeaders.delete("content-security-policy-report-only");
    const hasBody = request.method !== "GET" && request.method !== "HEAD" && request.body !== null;
    const reqWithNonce = hasBody
      ? new Request(request.url, {
          method: request.method,
          headers: nextHeaders,
          body: request.body,
          duplex: "half",
        } as RequestInit)
      : new Request(request, { headers: nextHeaders });
    return handler.fetch(reqWithNonce, runtimeEnv, ctx);
}

const worker = {
  async fetch(request: Request, env: Env | undefined, ctx: ExecutionContext): Promise<Response> {
    const cspState: { htmlCsp?: string } = {};
    const response = await handleFetch(request, env, ctx, cspState);
    return attachSecurityHeaders(response, cspState.htmlCsp);
  },
};

export default worker;
