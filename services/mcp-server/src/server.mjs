// SPDX-License-Identifier: Apache-2.0
import { Server } from "@modelcontextprotocol/sdk/server/index.js";
import { CallToolRequestSchema, ListToolsRequestSchema } from "@modelcontextprotocol/sdk/types.js";
import { asMcpTool, PlatformClient, PlatformProblem } from "./platform-client.mjs";

export function createOntologyMcpServer(config, options = {}) {
  const client = options.platformClient || new PlatformClient(config, options.fetchImplementation);
  const server = new Server(
    { name: "ontogate", version: "1.0.0" },
    {
      capabilities: { tools: { listChanged: false } },
      instructions: "Use the published read-only tools to query this semantic solution. Access, masking and hourly quotas are enforced by OntoGate."
    }
  );

  server.setRequestHandler(ListToolsRequestSchema, async () => ({
    tools: (await client.listTools()).map(asMcpTool)
  }));

  server.setRequestHandler(CallToolRequestSchema, async (request) => {
    try {
      const { tool, result } = await client.callTool(request.params.name, request.params.arguments || {});
      const structuredContent = tool.kind === "SEMANTIC_APPLICATION" ? {
        callId: result.callId,
        tool: tool.name,
        applicationId: result.applicationId,
        versionId: result.versionId,
        status: result.status,
        answer: result.answer,
        sufficiency: result.sufficiency,
        confidence: result.confidence,
        intent: result.intent,
        rows: result.rows,
        evidence: result.evidence,
        ontologyRevision: result.ontologyRevision,
        aboxSnapshotSha256: result.aboxSnapshotSha256,
        queryPlan: result.queryPlan,
        durationMs: result.durationMs
      } : {
        runId: result.runId,
        tool: tool.name,
        revisionId: result.templateRevisionId,
        columns: result.columns,
        rows: result.rows,
        rowCount: result.rowCount,
        truncated: result.truncated,
        usage: result.usage,
        executedAt: result.executedAt
      };
      return {
        content: [{ type: "text", text: JSON.stringify(structuredContent, null, 2) }],
        structuredContent
      };
    } catch (error) {
      if (error instanceof PlatformProblem) {
        return {
          isError: true,
          content: [{
            type: "text",
            text: JSON.stringify({ status: error.status, detail: error.message })
          }]
        };
      }
      throw error;
    }
  });

  return server;
}
