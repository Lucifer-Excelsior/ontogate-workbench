// SPDX-License-Identifier: Apache-2.0
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";

const url = new URL(process.env.MCP_HTTP_URL || "http://127.0.0.1:8090/mcp");
const headers = process.env.MCP_BEARER_TOKEN
  ? { authorization: `Bearer ${process.env.MCP_BEARER_TOKEN}` }
  : {};
const transport = new StreamableHTTPClientTransport(url, { requestInit: { headers } });
const client = new Client({ name: "ontology-http-acceptance", version: "1.0.0" });

try {
  await client.connect(transport);
  const catalog = await client.listTools();
  if (!catalog.tools.length) throw new Error("No tools discovered over Streamable HTTP");
  const tool = catalog.tools[0];
  const args = Object.fromEntries(
    Object.entries(tool.inputSchema.properties || {})
      .filter(([, property]) => property.default !== undefined)
      .map(([name, property]) => [name, property.default])
  );
  const result = await client.callTool({ name: tool.name, arguments: args });
  if (result.isError || !result.structuredContent) {
    throw new Error(result.content?.[0]?.text || "Streamable HTTP tool call failed");
  }
  console.log(JSON.stringify({
    transport: "streamable-http",
    protocolVersion: transport.protocolVersion,
    discoveredTools: catalog.tools.length,
    calledTool: tool.name,
    rowCount: result.structuredContent.rowCount,
    maskedColumns: result.structuredContent.columns.filter((column) => column.masked).map((column) => column.name)
  }, null, 2));
} finally {
  await client.close();
}
