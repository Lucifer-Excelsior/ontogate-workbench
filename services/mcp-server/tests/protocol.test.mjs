// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import test from "node:test";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { createOntologyMcpServer } from "../src/server.mjs";
import { PlatformProblem } from "../src/platform-client.mjs";

const descriptor = {
  name: "database_query_demo",
  title: "Query solutions",
  description: "Read solutions by status",
  revisionNumber: 2,
  invocationPath: "/api/v1/query-template-revisions/revision-2/runs",
  parameters: { status: { type: "STRING", required: true, defaultValue: "DRAFT" } },
  outputPolicies: [{ column: "id", strategy: "HASH", unmaskedRoles: ["OWNER"] }],
  hourlyQuotaPerActor: 10
};

async function connected(platformClient) {
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  const server = createOntologyMcpServer({}, { platformClient });
  const client = new Client({ name: "acceptance-client", version: "0.1.0" });
  await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
  return { client, server };
}

test("discovers and calls a governed tool through MCP", async (context) => {
  const platformClient = {
    async listTools() { return [descriptor]; },
    async callTool(name, parameters) {
      assert.equal(name, descriptor.name);
      assert.deepEqual(parameters, { status: "DRAFT" });
      return {
        tool: descriptor,
        result: {
          runId: "run-1",
          templateRevisionId: "revision-2",
          columns: [{ name: "id", jdbcType: "VARCHAR", nullable: false, masked: true }],
          rows: [{ id: "sha256-value" }],
          rowCount: 1,
          truncated: false,
          usage: { actorId: "viewer", hourlyLimit: 10, used: 1, remaining: 9, resetsAt: "2026-07-24T16:00:00Z" },
          executedAt: "2026-07-24T15:00:00Z"
        }
      };
    }
  };
  const { client, server } = await connected(platformClient);
  context.after(async () => { await client.close(); await server.close(); });

  const catalog = await client.listTools();
  assert.equal(catalog.tools.length, 1);
  assert.equal(catalog.tools[0].name, descriptor.name);
  assert.equal(catalog.tools[0].annotations.readOnlyHint, true);

  const result = await client.callTool({ name: descriptor.name, arguments: { status: "DRAFT" } });
  assert.equal(result.isError, undefined);
  assert.equal(result.structuredContent.rowCount, 1);
  assert.equal(result.structuredContent.columns[0].masked, true);
  assert.equal(result.structuredContent.usage.remaining, 9);
});

test("maps platform policy failures into MCP tool errors", async (context) => {
  const { client, server } = await connected({
    async listTools() { return [descriptor]; },
    async callTool() { throw new PlatformProblem(429, "Hourly quota exceeded"); }
  });
  context.after(async () => { await client.close(); await server.close(); });
  const result = await client.callTool({ name: descriptor.name, arguments: { status: "DRAFT" } });
  assert.equal(result.isError, true);
  assert.match(result.content[0].text, /429/);
  assert.match(result.content[0].text, /quota exceeded/i);
});
