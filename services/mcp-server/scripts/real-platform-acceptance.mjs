// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath } from "node:url";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";

const required = ["MCP_SOLUTION_ID", "MCP_ACTOR_ID"];
for (const name of required) {
  if (!process.env[name]) throw new Error(`${name} is required for real-platform acceptance`);
}

const serverPath = fileURLToPath(new URL("../src/stdio.mjs", import.meta.url));
const transport = new StdioClientTransport({
  command: process.execPath,
  args: [serverPath],
  env: { ...process.env }
});
const client = new Client({ name: "ontology-platform-acceptance", version: "1.0.0" });

try {
  await client.connect(transport);
  acceptance: {
  const catalog = await client.listTools();
  if (process.env.MCP_EXPECT_TOOL_COUNT !== undefined) {
    const expected = Number.parseInt(process.env.MCP_EXPECT_TOOL_COUNT, 10);
    if (catalog.tools.length !== expected) {
      throw new Error(`Expected ${expected} governed MCP tools, discovered ${catalog.tools.length}`);
    }
    if (expected === 0) {
      console.log(JSON.stringify({ transport: "stdio", discoveredTools: 0, policyFiltered: true }, null, 2));
      break acceptance;
    }
  }
  if (!catalog.tools.length) throw new Error("No governed MCP tools are available to this actor");
  const tool = process.env.MCP_TOOL_NAME
    ? catalog.tools.find((candidate) => candidate.name === process.env.MCP_TOOL_NAME)
    : catalog.tools[0];
  if (!tool) throw new Error(`MCP tool ${process.env.MCP_TOOL_NAME} was not discovered`);

  const args = {};
  for (const [name, property] of Object.entries(tool.inputSchema.properties || {})) {
    if (property.default !== undefined) args[name] = property.default;
  }
  if (process.env.MCP_QUESTION && tool.inputSchema.properties?.question) {
    args.question = process.env.MCP_QUESTION;
  }
  for (const name of tool.inputSchema.required || []) {
    if (args[name] === undefined) throw new Error(`Required parameter ${name} has no acceptance default`);
  }

  const result = await client.callTool({ name: tool.name, arguments: args });
  if (result.isError) throw new Error(result.content?.[0]?.text || "MCP tool call failed");
  const semantic = tool.name.startsWith("semantic_");
  if (semantic) {
    if (!result.structuredContent || result.structuredContent.status !== "ANSWERED" || !result.structuredContent.evidence?.length) {
      throw new Error("MCP result did not contain a grounded semantic answer");
    }
  } else {
    if (!result.structuredContent || typeof result.structuredContent.rowCount !== "number") {
      throw new Error("MCP result did not contain structured query output");
    }
    if (result.structuredContent.usage?.actorId !== process.env.MCP_ACTOR_ID) {
      throw new Error("MCP call did not preserve the configured platform actor");
    }
  }

  console.log(JSON.stringify({
    transport: "stdio",
    discoveredTools: catalog.tools.length,
    calledTool: tool.name,
    kind: semantic ? "SEMANTIC_APPLICATION" : "QUERY_TEMPLATE",
    ...(semantic ? {
      status: result.structuredContent.status,
      evidenceCount: result.structuredContent.evidence.length,
      ontologyRevision: result.structuredContent.ontologyRevision,
      aboxSnapshotSha256: result.structuredContent.aboxSnapshotSha256
    } : {
      rowCount: result.structuredContent.rowCount,
      maskedColumns: result.structuredContent.columns.filter((column) => column.masked).map((column) => column.name),
      usage: result.structuredContent.usage
    })
  }, null, 2));
  }
} finally {
  await client.close();
}
