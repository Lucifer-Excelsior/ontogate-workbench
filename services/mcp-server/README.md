# OntoGate MCP Server (`@ontogate-workbench/mcp-server`)

A governed, **read-only Model Context Protocol (MCP 1.0)** adapter that exposes published OntoGate query template revisions and semantic applications as standard MCP tools. The server stores no copies of SQL, SPARQL, ontology graphs, roles, or quotas: every `tools/list` and `tools/call` re-validates the active published revision and actor identity directly against `ontogate-api`.

Built on the official [MCP TypeScript SDK v1](https://github.com/modelcontextprotocol/typescript-sdk):

- **Stdio transport** (`src/stdio.mjs`): Designed to be spawned directly by local MCP clients (Claude Desktop, Cursor, or custom research agents).
- **Streamable HTTP transport** (`src/http.mjs`): Loopback-default HTTP transport exposing `/mcp` and `/health`.
- **Dynamic discovery & strict read-only annotations**: Publishes JSON Schema input definitions, structured outputs, and read-only tool annotations.
- **Policy fail-closed mapping**: Upstream HTTP `403`, `404`, `422`, and `429` policy or quota refusals are surfaced cleanly as MCP `isError` tool results.
- **Server-enforced RBAC, masking & quotas**: Role checks, column-level masking (`HASH` / `PARTIAL`), and hourly per-actor quotas are enforced exclusively inside `ontogate-api`.

---

## Installation & Tests

```bash
npm ci
npm test
```

## Stdio Transport

Bind the server to an existing OntoGate `solutionId` and project member `actorId`:

```bash
export PLATFORM_API_URL=http://127.0.0.1:8080/api/v1/
export MCP_SOLUTION_ID=urn:solution:replace-me
export MCP_ACTOR_ID=urn:user:replace-me
export MCP_ACTOR_NAME="OntoGate MCP Service Account"
npm start
```

Example MCP client configuration (e.g., Claude Desktop / Cursor):

```json
{
  "mcpServers": {
    "ontogate": {
      "command": "node",
      "args": ["services/mcp-server/src/stdio.mjs"],
      "env": {
        "PLATFORM_API_URL": "http://127.0.0.1:8080/api/v1/",
        "MCP_SOLUTION_ID": "urn:solution:replace-me",
        "MCP_ACTOR_ID": "urn:user:replace-me",
        "MCP_ACTOR_NAME": "OntoGate MCP Service Account"
      }
    }
  }
}
```

> **Security Note**: In multi-user deployments, `PLATFORM_API_GATEWAY_TOKEN` must be injected exclusively via server-side environment variables or a secret manager—never stored in ontology packages, browser bundles, or logs.

## Streamable HTTP Transport

```bash
export MCP_HTTP_HOST=127.0.0.1
export MCP_HTTP_PORT=8090
export MCP_BEARER_TOKEN=replace-with-a-random-token
npm run start:http
```

- **MCP Endpoint**: `http://127.0.0.1:8090/mcp`
- **Health Endpoint**: `http://127.0.0.1:8090/health`
- **Client Auth**: `Authorization: Bearer <token>`

The HTTP transport binds to loopback (`127.0.0.1`) by default and refuses non-loopback binding unless `MCP_BEARER_TOKEN` is set. Place TLS termination and organization SSO/OAuth 2.1 in front of any network-exposed deployment.

## Identity & Governance Execution Flow

Each MCP process is pinned to a single `MCP_SOLUTION_ID` and `MCP_ACTOR_ID`; clients cannot escalate identity through tool arguments.

```text
MCP Client
  -> tools/list
  -> @ontogate-workbench/mcp-server
  -> GET /api/v1/solutions/{solutionId}/tool-catalog (role-filtered)

MCP Client
  -> tools/call
  -> @ontogate-workbench/mcp-server (re-discovers active tool to block stale/revoked cache)
  -> POST /api/v1/query-template-revisions/{revisionId}/runs
  -> RBAC + hourly quota reservation + server-side column masking + audit log
  -> structured MCP result
```

## Live Platform Acceptance Test

With `ontogate-api` running and a published read-only tool in the target solution:

```bash
MCP_SOLUTION_ID=urn:solution:replace-me \
MCP_ACTOR_ID=urn:user:replace-me \
npm run test:platform
```

For automated end-to-end verification (including positive masked read execution, hourly quota enforcement, and mutating SQL/tool refusal), run `npm run evaluate:gate` from the repository root.
