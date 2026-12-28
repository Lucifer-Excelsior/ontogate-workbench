#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/**
 * Real Headless Chrome CDP End-to-End Test across OntoGate's 6-Stage Workbench (Stages 01–06).
 *
 * Uses Node 22 native fetch + WebSocket (zero external npm dependencies) to drive a real
 * Chromium/Chrome browser against the live Studio Web server (default http://127.0.0.1:3100):
 *   - Visits all 11 routes (/, /ontology, /documents, /materializations,
 *     /data-sources, /mappings, /quality, /releases, /runtime, /model-connections, /login).
 *   - Exercises live UI interaction: triggers "Run Validation" on /quality when available,
 *     and verifies Stage 06 /runtime renders the aligned MCP_SOLUTION_ID / PLATFORM_API_URL snippet.
 *   - Asserts 0 console.error events, 0 uncaught page exceptions, 0 HTTP >= 500 responses,
 *     0 CJK characters in rendered visible DOM text, and non-empty rendered content per route.
 *
 * Usage:
 *   npm run test:e2e
 *   WEB_BASE_URL=http://127.0.0.1:3100 node studio-web/scripts/e2e-golden-path.mjs
 */

import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import net from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";

const WEB_BASE = (process.env.WEB_BASE_URL || "http://127.0.0.1:3100").replace(/\/$/, "");
const ROUTES = [
  "/",
  "/ontology",
  "/documents",
  "/materializations",
  "/data-sources",
  "/mappings",
  "/quality",
  "/releases",
  "/runtime",
  "/model-connections",
  "/login",
];

function findChromeBinary() {
  const candidates = [
    process.env.CHROME_BIN,
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/Applications/Chromium.app/Contents/MacOS/Chromium",
    "/usr/bin/google-chrome",
    "/usr/bin/google-chrome-stable",
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
  ].filter(Boolean);
  for (const candidate of candidates) {
    if (existsSync(candidate)) return candidate;
  }
  throw new Error(
    `No Chrome/Chromium binary found (checked CHROME_BIN and standard macOS/Linux paths). Set CHROME_BIN to run browser E2E.`,
  );
}

async function getFreePort() {
  return new Promise((resolvePort, rejectPort) => {
    const server = net.createServer();
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      server.close(() => resolvePort(addr.port));
    });
    server.on("error", rejectPort);
  });
}

async function waitForCdpTarget(port, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/json/list`);
      if (res.ok) {
        const targets = await res.json();
        const page = targets.find((t) => t.type === "page" && t.webSocketDebuggerUrl);
        if (page) return page.webSocketDebuggerUrl;
      }
    } catch {
      // retry until Chrome DevTools endpoint listens
    }
    await new Promise((r) => setTimeout(r, 150));
  }
  throw new Error(`Timed out waiting for Chrome DevTools Protocol on port ${port}`);
}

class CdpClient {
  constructor(ws) {
    this.ws = ws;
    this.nextId = 1;
    this.pending = new Map();
    this.listeners = new Map();
    this.closed = false;

    const failAllPending = (error) => {
      this.closed = true;
      for (const [id, entry] of this.pending.entries()) {
        clearTimeout(entry.timer);
        this.pending.delete(id);
        entry.reject(error);
      }
    };

    ws.addEventListener("close", (event) => {
      failAllPending(new Error(`CDP WebSocket closed unexpectedly (code=${event.code ?? "unknown"})`));
    });
    ws.addEventListener("error", (event) => {
      failAllPending(new Error(`CDP WebSocket error: ${event.message || "connection error"}`));
    });
    ws.addEventListener("message", (event) => {
      const msg = JSON.parse(typeof event.data === "string" ? event.data : Buffer.from(event.data).toString("utf8"));
      if (msg.id && this.pending.has(msg.id)) {
        const entry = this.pending.get(msg.id);
        clearTimeout(entry.timer);
        this.pending.delete(msg.id);
        if (msg.error) entry.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
        else entry.resolve(msg.result);
      } else if (msg.method && this.listeners.has(msg.method)) {
        for (const fn of this.listeners.get(msg.method)) fn(msg.params);
      }
    });
  }

  static async connect(wsUrl) {
    const ws = new WebSocket(wsUrl);
    await new Promise((resolveOpen, rejectOpen) => {
      const timer = setTimeout(() => rejectOpen(new Error(`Timed out connecting to CDP WebSocket ${wsUrl}`)), 10_000);
      ws.addEventListener("open", () => {
        clearTimeout(timer);
        resolveOpen();
      });
      ws.addEventListener("error", (err) => {
        clearTimeout(timer);
        rejectOpen(err);
      });
    });
    return new CdpClient(ws);
  }

  on(method, fn) {
    if (!this.listeners.has(method)) this.listeners.set(method, []);
    this.listeners.get(method).push(fn);
  }

  send(method, params = {}, timeoutMs = 20_000) {
    if (this.closed || this.ws.readyState !== WebSocket.OPEN) {
      return Promise.reject(new Error(`Cannot send CDP command ${method}: WebSocket is not open`));
    }
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP call ${method} timed out after ${timeoutMs}ms`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      try {
        this.ws.send(JSON.stringify({ id, method, params }));
      } catch (error) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(error);
      }
    });
  }

  async evaluate(expression) {
    const res = await this.send("Runtime.evaluate", {
      expression,
      awaitPromise: true,
      returnByValue: true,
    });
    if (res.exceptionDetails) {
      throw new Error(`Page evaluation error: ${res.exceptionDetails.text || JSON.stringify(res.exceptionDetails)}`);
    }
    return res.result?.value;
  }

  close() {
    this.closed = true;
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer);
      this.pending.delete(id);
    }
    try {
      this.ws.close();
    } catch {
      // ignore close errors during teardown
    }
  }
}

async function waitForSettledDom(cdp, expectedPath, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const ready = await cdp.evaluate(`(() => {
      const text = (document.body && document.body.innerText || "").trim();
      return window.location.pathname === ${JSON.stringify(expectedPath)}
        && document.readyState === "complete"
        && text.length > 100
        && !/Loading /i.test(text);
    })()`);
    if (ready) {
      await new Promise((r) => setTimeout(r, 400));
      return;
    }
    await new Promise((r) => setTimeout(r, 200));
  }
  throw new Error(`Timed out after ${timeoutMs}ms waiting for settled DOM on route ${expectedPath}`);
}

const UNLABELLED_CONTROLS_SCRIPT = `(() => {
  return Array.from(document.querySelectorAll('input:not([type="hidden"]), select, textarea'))
    .filter((el) => {
      const style = window.getComputedStyle(el);
      if (style.display === "none" || style.visibility === "hidden") return false;
      const rect = el.getBoundingClientRect();
      const visible = rect.width > 0 && rect.height > 0;
      if (!visible && el.getAttribute("type") !== "file") return false;
      const hasLabel =
        (el.labels && el.labels.length > 0) ||
        Boolean(el.getAttribute("aria-label") && el.getAttribute("aria-label").trim()) ||
        Boolean(el.getAttribute("aria-labelledby") && el.getAttribute("aria-labelledby").trim()) ||
        Boolean(el.closest("label"));
      return !hasLabel;
    })
    .map((el) => ({
      tag: el.tagName.toLowerCase(),
      type: el.getAttribute("type") || "",
      placeholder: el.getAttribute("placeholder") || "",
    }));
})()`;

const DANGLING_ARIA_CONTROLS_SCRIPT = `(() => {
  return Array.from(document.querySelectorAll("[aria-controls]"))
    .flatMap((el) => {
      const raw = (el.getAttribute("aria-controls") || "").trim();
      if (!raw) return [];
      return raw
        .split(/\\s+/)
        .filter((id) => id && !document.getElementById(id))
        .map((missingId) => ({
          tag: el.tagName.toLowerCase(),
          id: el.id || "",
          role: el.getAttribute("role") || "",
          missingId,
        }));
    });
})()`;

async function main() {
  const chromeBin = findChromeBinary();
  const port = await getFreePort();
  const userDataDir = await mkdtemp(join(tmpdir(), "ontogate-chrome-e2e-"));

  const chrome = spawn(
    chromeBin,
    [
      "--headless=new",
      "--disable-gpu",
      "--no-sandbox",
      "--disable-dev-shm-usage",
      `--remote-debugging-port=${port}`,
      `--user-data-dir=${userDataDir}`,
      "--window-size=1440,960",
      "about:blank",
    ],
    { stdio: ["ignore", "ignore", "pipe"] },
  );

  // Drain Chrome stderr into a bounded buffer to prevent the 64 KiB Linux pipe-buffer deadlock.
  let chromeStderrTail = "";
  chrome.stderr?.on("data", (chunk) => {
    chromeStderrTail = (chromeStderrTail + chunk.toString("utf8")).slice(-8_192);
  });

  let cdp = null;
  try {
    const wsUrl = await waitForCdpTarget(port).catch((err) => {
      throw new Error(`${err.message}${chromeStderrTail ? ` (Chrome stderr: ${chromeStderrTail.trim().slice(-400)})` : ""}`);
    });
    cdp = await CdpClient.connect(wsUrl);
    await cdp.send("Page.enable");
    await cdp.send("Runtime.enable");
    await cdp.send("Network.enable");

    const webOrigin = new URL(WEB_BASE).origin;
    const consoleErrors = [];
    const pageExceptions = [];
    const clientErrors = [];
    const serverErrors = [];
    const requestMeta = new Map();
    let validationPostCount = 0;
    let currentRoute = "init";

    cdp.on("Runtime.consoleAPICalled", (params) => {
      if (params.type === "error") {
        const msg = (params.args || []).map((a) => a.value ?? a.description ?? "").join(" ");
        consoleErrors.push({ route: currentRoute, message: msg });
      }
    });
    cdp.on("Runtime.exceptionThrown", (params) => {
      pageExceptions.push({
        route: currentRoute,
        message: params.exceptionDetails?.exception?.description || params.exceptionDetails?.text || "unknown exception",
      });
    });
    cdp.on("Network.requestWillBeSent", (params) => {
      if (params.requestId && params.request) {
        requestMeta.set(params.requestId, {
          method: (params.request.method || "GET").toUpperCase(),
          url: params.request.url || "",
        });
        if (requestMeta.size > 512) {
          const oldest = requestMeta.keys().next().value;
          if (oldest) requestMeta.delete(oldest);
        }
      }
    });
    cdp.on("Network.responseReceived", (params) => {
      const status = params.response?.status ?? 0;
      const url = params.response?.url || "";
      const meta = params.requestId ? requestMeta.get(params.requestId) : null;
      if (meta && meta.method === "POST" && /\/validation-runs(?:[/?#]|$)/.test(url) && status >= 200 && status < 300) {
        validationPostCount += 1;
      }
      let sameOrigin = false;
      try {
        sameOrigin = new URL(url).origin === webOrigin;
      } catch {
        sameOrigin = false;
      }
      if (status >= 500) {
        serverErrors.push({ route: currentRoute, url, status });
      } else if (status >= 400 && sameOrigin) {
        clientErrors.push({ route: currentRoute, url, status });
      }
    });

    const routeReports = [];
    for (const route of ROUTES) {
      currentRoute = route;
      await cdp.send("Page.navigate", { url: `${WEB_BASE}${route}` });
      await waitForSettledDom(cdp, route);

      const snapshot = await cdp.evaluate(`(() => {
        const text = (document.body && document.body.innerText || "").trim();
        const textareaValues = Array.from(document.querySelectorAll("textarea")).map((el) => el.value || "").join("\\n");
        const cjkMatches = (text + "\\n" + textareaValues).match(/[\\u4e00-\\u9fff]+/g) || [];
        const h1 = document.querySelector("h1")?.textContent?.trim() || "";
        const bodyFontFamily = window.getComputedStyle(document.body).fontFamily || "";
        const horizontalOverflowPx = Math.max(0, document.documentElement.scrollWidth - window.innerWidth);
        const hasSkipLink = Boolean(document.querySelector("a.og-skip-link[href='#og-main-content']"));
        const unlabelledControls = ${UNLABELLED_CONTROLS_SCRIPT};
        const danglingAriaControls = ${DANGLING_ARIA_CONTROLS_SCRIPT};
        return {
          title: document.title,
          h1,
          textLength: text.length,
          cjkCount: cjkMatches.length,
          cjkSample: cjkMatches.slice(0, 5),
          bodyFontFamily,
          horizontalOverflowPx,
          hasSkipLink,
          unlabelledControls,
          danglingAriaControls,
          text,
          textareaValues,
        };
      })()`);

      assert.ok(snapshot.textLength > 80, `Route ${route} rendered unexpectedly short DOM (${snapshot.textLength} chars): ${snapshot.text.slice(0, 200)}`);
      assert.equal(snapshot.cjkCount, 0, `Route ${route} leaked CJK text in DOM: ${snapshot.cjkSample.join(", ")}`);
      assert.match(snapshot.bodyFontFamily, /geist/i, `Route ${route} body computed fontFamily must include Geist (got: ${snapshot.bodyFontFamily})`);
      assert.doesNotMatch(snapshot.bodyFontFamily, /^["']?times\b/i, `Route ${route} body fontFamily fell back to Times (got: ${snapshot.bodyFontFamily})`);
      assert.ok(
        snapshot.horizontalOverflowPx <= 1,
        `Route ${route} horizontally overflowed 1440px viewport by ${snapshot.horizontalOverflowPx}px`,
      );
      if (route !== "/login") {
        assert.equal(snapshot.hasSkipLink, true, `Route ${route} must render WCAG 2.4.1 skip-to-main-content link`);
      }
      assert.deepEqual(
        snapshot.unlabelledControls,
        [],
        `Route ${route} has unlabelled visible form controls: ${JSON.stringify(snapshot.unlabelledControls)}`,
      );
      assert.deepEqual(
        snapshot.danglingAriaControls,
        [],
        `Route ${route} has dangling aria-controls IDREFs: ${JSON.stringify(snapshot.danglingAriaControls)}`,
      );

      let interaction = "rendered";

      if (route === "/ontology") {
        const subViews = [
          { label: "TBox Graph Analytics", expectedRegex: "TBox Graph Analytics Dashboard" },
          { label: "Bi-Temporal ABox", expectedRegex: "Bi-Temporal Fact Ledger" },
          { label: "OWL Source & Diff", expectedRegex: "Active RDF Serialization" },
          { label: "AI Proposals", expectedRegex: "Evidence-Bound AI Proposal Review" },
        ];
        const visitedSubPanels = [];
        for (const sub of subViews) {
          const clickedSub = await cdp.evaluate(`(() => {
            const btn = Array.from(document.querySelectorAll("button")).find((b) => (b.textContent || "").includes(${JSON.stringify(sub.label)}));
            if (!btn) return false;
            btn.click();
            return true;
          })()`);
          assert.equal(clickedSub, true, `Expected /ontology sub-view button "${sub.label}"`);
          const subDeadline = Date.now() + 12_000;
          let subReady = false;
          while (Date.now() < subDeadline) {
            subReady = await cdp.evaluate(`(() => {
              const t = document.body.innerText || "";
              return new RegExp(${JSON.stringify(sub.expectedRegex)}, "i").test(t) && !/Computing deterministic|Loading/i.test(t.slice(0, 400));
            })()`);
            if (subReady) break;
            await new Promise((r) => setTimeout(r, 250));
          }
          assert.equal(subReady, true, `/ontology sub-panel "${sub.label}" failed to render expected content`);
          const subCheck = await cdp.evaluate(`(() => ({
            cjkCount: ((document.body.innerText || "").match(/[\\u4e00-\\u9fff]+/g) || []).length,
            unlabelledControls: ${UNLABELLED_CONTROLS_SCRIPT},
            danglingAriaControls: ${DANGLING_ARIA_CONTROLS_SCRIPT},
          }))()`);
          assert.equal(subCheck.cjkCount, 0, `/ontology sub-panel "${sub.label}" leaked CJK text`);
          assert.deepEqual(
            subCheck.unlabelledControls,
            [],
            `/ontology sub-panel "${sub.label}" has unlabelled form controls: ${JSON.stringify(subCheck.unlabelledControls)}`,
          );
          assert.deepEqual(
            subCheck.danglingAriaControls,
            [],
            `/ontology sub-panel "${sub.label}" has dangling aria-controls IDREFs: ${JSON.stringify(subCheck.danglingAriaControls)}`,
          );
          if (sub.label === "OWL Source & Diff") {
            // Interactively verify RDF_XML and JSON_LD export switches return valid serializations (0 HTTP 4xx/5xx)
            for (const fmt of ["RDF_XML", "JSON_LD"]) {
              const switched = await cdp.evaluate(`(() => {
                const sel = Array.from(document.querySelectorAll("select")).find((s) =>
                  Array.from(s.options).some((o) => o.value === "RDF_XML")
                );
                if (!sel) return false;
                const setter = Object.getOwnPropertyDescriptor(window.HTMLSelectElement.prototype, "value").set;
                setter.call(sel, ${JSON.stringify(fmt)});
                sel.dispatchEvent(new Event("change", { bubbles: true }));
                return true;
              })()`);
              assert.equal(switched, true, `Expected export format select for ${fmt}`);
              const expDeadline = Date.now() + 10_000;
              let exportedText = "";
              let validFormat = false;
              while (Date.now() < expDeadline) {
                exportedText = await cdp.evaluate(`(() => {
                  const ta = document.querySelector("textarea[readonly]");
                  return ta ? (ta.value || "") : "";
                })()`);
                if (fmt === "RDF_XML" && exportedText.includes("rdf:RDF")) {
                  validFormat = true;
                  break;
                }
                if (fmt === "JSON_LD" && (exportedText.trim().startsWith("{") || exportedText.trim().startsWith("["))) {
                  try {
                    const parsed = JSON.parse(exportedText);
                    const nodes = Array.isArray(parsed) ? parsed : [parsed];
                    if (
                      nodes.some(
                        (entry) =>
                          entry &&
                          typeof entry === "object" &&
                          ("@context" in entry || "@graph" in entry || "@id" in entry),
                      )
                    ) {
                      validFormat = true;
                      break;
                    }
                  } catch {
                    // wait until serialization updates from previous format
                  }
                }
                await new Promise((r) => setTimeout(r, 200));
              }
              assert.equal(
                validFormat,
                true,
                `Switching Stage 02 export format to ${fmt} did not render valid ${fmt} output (sample: ${exportedText.slice(0, 160)})`,
              );
            }
          }
          visitedSubPanels.push(sub.label);
        }
        interaction = `clicked & verified all 4 lazy sub-panels + live RDF_XML/JSON_LD exports: [${visitedSubPanels.join(", ")}]`;
      }

      if (route === "/quality") {
        const beforeValidationPosts = validationPostCount;
        const clicked = await cdp.evaluate(`(() => {
          const btn = Array.from(document.querySelectorAll("button")).find((b) => /Run RDF \\/ OWL 2 EL \\/ SHACL Gate|Run Validation/i.test(b.textContent || "") && !b.disabled);
          if (!btn) return false;
          btn.click();
          return true;
        })()`);
        assert.equal(clicked, true, "Expected enabled 'Run RDF / OWL 2 EL / SHACL Gate' button on /quality");
        const deadline = Date.now() + 15_000;
        let seenFreshRun = false;
        while (Date.now() < deadline) {
          if (validationPostCount > beforeValidationPosts) {
            const seenStatus = await cdp.evaluate(`(() => {
              const t = document.body.innerText || "";
              return /(COHERENT_COMPLETE|COHERENT_INCOMPLETE|INCOHERENT|INCONSISTENT)/i.test(t);
            })()`);
            if (seenStatus) {
              seenFreshRun = true;
              break;
            }
          }
          await new Promise((r) => setTimeout(r, 250));
        }
        assert.equal(
          seenFreshRun,
          true,
          "Clicking 'Run RDF / OWL 2 EL / SHACL Gate' on /quality did not complete a new POST /validation-runs request and render owlReasoningStatus",
        );
        interaction = "clicked Run RDF / OWL 2 EL / SHACL Gate -> observed fresh POST /validation-runs & rendered owlReasoningStatus";
      }

      if (route === "/runtime") {
        const combined = `${snapshot.text}\n${snapshot.textareaValues}`;
        assert.ok(
          combined.includes("MCP_SOLUTION_ID") && combined.includes("PLATFORM_API_URL"),
          `Stage 06 /runtime must render aligned MCP_SOLUTION_ID and PLATFORM_API_URL config snippet`,
        );
        assert.equal(
          combined.includes("ONTOLOGY_SOLUTION_ID"),
          false,
          "Stage 06 /runtime must NOT contain stale ONTOLOGY_SOLUTION_ID",
        );
        interaction = "verified aligned MCP_SOLUTION_ID + PLATFORM_API_URL snippet";
      }

      routeReports.push({ route, h1: snapshot.h1, textLength: snapshot.textLength, cjkCount: snapshot.cjkCount, interaction });
    }

    // Verify self-hosted SIL OFL 1.1 Geist WOFF2 font assets & license file are served directly without external fetches
    for (const fontAsset of ["/fonts/geist-sans-latin.woff2", "/fonts/geist-mono-latin.woff2", "/fonts/OFL-1.1.txt"]) {
      const assetRes = await fetch(`${WEB_BASE}${fontAsset}`);
      assert.equal(assetRes.status, 200, `Expected self-hosted font asset ${fontAsset} -> HTTP 200, got ${assetRes.status}`);
    }

    // Multi-viewport WCAG 1.4.10 Reflow & Zero-Horizontal-Overflow Verification (1280x800, 768x1024, 390x844, 640x400 @ 200% zoom)
    const VIEWPORTS = [
      { width: 1280, height: 800, mobile: false, label: "1280x800" },
      { width: 768, height: 1024, mobile: true, label: "768x1024" },
      { width: 390, height: 844, mobile: true, label: "390x844" },
      { width: 640, height: 400, mobile: false, label: "640x400-200pct" },
    ];
    const REFLOW_ROUTES = [...ROUTES];
    for (const vp of VIEWPORTS) {
      await cdp.send("Emulation.setDeviceMetricsOverride", {
        width: vp.width,
        height: vp.height,
        deviceScaleFactor: 1,
        mobile: vp.mobile,
      });
      for (const route of REFLOW_ROUTES) {
        currentRoute = `${route}@${vp.label}`;
        await cdp.send("Page.navigate", { url: `${WEB_BASE}${route}` });
        await waitForSettledDom(cdp, route);
        const overflowPx = await cdp.evaluate(
          `Math.max(0, document.documentElement.scrollWidth - ${vp.width})`,
        );
        assert.ok(
          overflowPx <= 1,
          `Route ${route} at viewport ${vp.label} horizontally overflowed by ${overflowPx}px`,
        );
      }
    }
    await cdp.send("Emulation.clearDeviceMetricsOverride");

    assert.equal(consoleErrors.length, 0, `Console errors detected: ${JSON.stringify(consoleErrors)}`);
    assert.equal(pageExceptions.length, 0, `Uncaught page exceptions detected: ${JSON.stringify(pageExceptions)}`);
    assert.equal(clientErrors.length, 0, `Unexpected HTTP 4xx same-origin responses detected: ${JSON.stringify(clientErrors)}`);
    assert.equal(serverErrors.length, 0, `HTTP 5xx network responses detected: ${JSON.stringify(serverErrors)}`);

    console.log(
      JSON.stringify(
        {
          status: "PASS",
          webBase: WEB_BASE,
          chromeBin,
          routesVerified: routeReports.length,
          consoleErrors: 0,
          pageExceptions: 0,
          http4xxSameOriginErrors: 0,
          http5xxErrors: 0,
          routes: routeReports,
        },
        null,
        2,
      ),
    );
  } finally {
    if (cdp) cdp.close();
    const exited = new Promise((resolveExit) => {
      if (chrome.exitCode !== null) return resolveExit();
      chrome.once("exit", () => resolveExit());
      setTimeout(() => {
        try { chrome.kill("SIGKILL"); } catch {}
        resolveExit();
      }, 3000);
    });
    try { chrome.kill("SIGTERM"); } catch {}
    await exited;
    await rm(userDataDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }).catch(() => {});
  }
}

main().catch((err) => {
  console.error("E2E_GOLDEN_PATH_FAIL:", err.message || err);
  process.exit(1);
});
