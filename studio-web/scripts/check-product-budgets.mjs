// SPDX-License-Identifier: Apache-2.0
import { access, readdir, stat } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

// Vinext 1.x emits Next-compatible `_next/static/{chunks,css}` client bundles.
// Enforce performance budgets across OntoGate's 11-route golden-path workbench.
const candidates = [
  new URL("../dist/client/assets/", import.meta.url),
  new URL("../dist/client/_next/static/chunks/", import.meta.url),
  new URL("../dist/client/_next/static/css/", import.meta.url),
];
const assetDirs = [];
for (const candidate of candidates) {
  try {
    await access(candidate);
    assetDirs.push(candidate);
  } catch {
    // optional directory
  }
}
if (!assetDirs.length) {
  throw new Error("Product performance budget failed: no client build assets found");
}
const assets = (
  await Promise.all(
    assetDirs.map(async (assetDir) =>
      Promise.all(
        (await readdir(assetDir))
          .filter((name) => /\.(?:js|css)$/.test(name))
          .map(async (name) => ({
            name,
            size: (await stat(join(fileURLToPath(assetDir), name))).size,
          })),
      ),
    ),
  )
).flat();

const jsAssets = assets.filter((item) => item.name.endsWith(".js"));
const namedRouteChunks = jsAssets.filter((item) => /-page-/.test(item.name));
const routeChunks = namedRouteChunks.length > 0 ? namedRouteChunks : jsAssets;
const largestRoute = [...routeChunks].sort((a, b) => b.size - a.size)[0];
const cssAssets = [...assets.filter((item) => item.name.endsWith(".css"))].sort((a, b) => b.size - a.size);
const entryCss = cssAssets.find((item) => item.name.startsWith("index-") || item.name.startsWith("layout.")) || cssAssets[0];
const routeCss = cssAssets.filter((item) => item !== entryCss);
const largestRouteCss = [...routeCss].sort((a, b) => b.size - a.size)[0];
const css = cssAssets.reduce((sum, item) => sum + item.size, 0);

const failures = [];
if (routeChunks.length < 8) {
  failures.push(`route splitting regressed: ${routeChunks.length} JS chunks (expected >= 8)`);
}
if (largestRoute && largestRoute.size > 250_000) {
  failures.push(`largest JS chunk ${largestRoute.name} is ${largestRoute.size} bytes (budget 250000)`);
}
if (entryCss && entryCss.size > 55_000) {
  failures.push(`entry CSS ${entryCss.name} is ${entryCss.size} bytes (budget 55000)`);
}
if (largestRouteCss && largestRouteCss.size > 25_000) {
  failures.push(`largest route CSS ${largestRouteCss.name} is ${largestRouteCss.size} bytes (budget 25000)`);
}
if (css > 65_000) {
  failures.push(`aggregate client CSS is ${css} bytes (budget 65000)`);
}
if (failures.length) {
  throw new Error(`Product performance budget failed:\n- ${failures.join("\n- ")}`);
}
console.log(
  `Product budgets passed: ${routeChunks.length} route chunks; largest ${largestRoute?.name} ${largestRoute?.size || 0} bytes; entry CSS ${entryCss?.size || 0} bytes; largest route CSS ${largestRouteCss?.size || 0} bytes; aggregate CSS ${css} bytes.`,
);
