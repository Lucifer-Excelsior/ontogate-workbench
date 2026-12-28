#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { loadConfig } from "./config.mjs";
import { createOntologyMcpServer } from "./server.mjs";

try {
  const server = createOntologyMcpServer(loadConfig(process.env, { transport: "stdio" }));
  await server.connect(new StdioServerTransport());
} catch (error) {
  console.error(error instanceof Error ? error.message : error);
  process.exitCode = 1;
}
