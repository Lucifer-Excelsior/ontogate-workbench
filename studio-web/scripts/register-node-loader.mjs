// SPDX-License-Identifier: Apache-2.0
import { register } from "node:module";

// Allow standard Node.js runtime (`vinext start` and `node --test`) to load vinext's
// compiled server entry cleanly without Cloudflare Worker bindings.
register(
  `data:text/javascript,${encodeURIComponent(`
    export async function resolve(specifier, context, nextResolve) {
      if (specifier === "cloudflare:workers") {
        return {
          shortCircuit: true,
          url: "data:text/javascript," + encodeURIComponent("export const tracing = undefined;"),
        };
      }
      return nextResolve(specifier, context);
    }
  `)}`,
);
