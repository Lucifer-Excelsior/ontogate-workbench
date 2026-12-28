// SPDX-License-Identifier: Apache-2.0
import type { Metadata } from "next";
import { headers } from "next/headers";
import "./design-tokens.css";
import "./globals.css";

const DEFAULT_METADATA_BASE = new URL("http://localhost:3100");
const VALID_HOST_RE = /^(?:[a-z0-9.-]+|\[[0-9a-f:]+\])(?::\d{1,5})?$/i;

function resolveMetadataBase(requestHeaders: Headers): URL {
  const trustProxy = process.env.PLATFORM_TRUST_PROXY_HEADERS?.trim().toLowerCase() === "true";
  const forwardedHost = trustProxy ? requestHeaders.get("x-forwarded-host")?.split(",")[0] : null;
  const rawHost = (forwardedHost || requestHeaders.get("host") || "localhost:3100").trim();
  const safeHost = VALID_HOST_RE.test(rawHost) ? rawHost : "localhost:3100";
  const localHost = /^(?:localhost|127(?:\.\d{1,3}){3}|\[::1\])(?::\d+)?$/i.test(safeHost);
  const rawProto = trustProxy ? requestHeaders.get("x-forwarded-proto")?.split(",")[0]?.trim().toLowerCase() : null;
  const protocol = rawProto === "http" || rawProto === "https" ? rawProto : localHost ? "http" : "https";
  try {
    return new URL(`${protocol}://${safeHost}`);
  } catch {
    return DEFAULT_METADATA_BASE;
  }
}

export async function generateMetadata(): Promise<Metadata> {
  const requestHeaders = await headers();
  return {
    applicationName: "OntoGate",
    title: "OntoGate · Governed Ontology Workbench",
    description: "Open-source workbench for governed ontology engineering, bi-temporal ABox fact tracking, OWL 2 EL / SHACL verification, and read-only MCP runtime.",
    metadataBase: resolveMetadataBase(requestHeaders),
    openGraph: {
      title: "OntoGate · Governed Ontology Workbench",
      description: "Governed ontology engineering, bi-temporal versioning, semantic regression gates, and read-only MCP agent runtime.",
    },
    icons: {
      icon: "/favicon.svg",
      shortcut: "/favicon.svg",
      apple: "/favicon.svg",
    },
  };
}

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en">
      <body className="antialiased">
        {children}
      </body>
    </html>
  );
}
