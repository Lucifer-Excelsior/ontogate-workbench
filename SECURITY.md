# Security Policy & Threat Model

## Security Architecture

OntoGate is engineered with defense-in-depth defaults for local research and controlled multi-user deployments:

- **No Direct Secrets in Payloads**: Data source and model connection profiles store server-side `credentialAlias` references rather than raw secrets.
- **Read-Only Agent Boundary**: The MCP runtime (`@ontogate-workbench/mcp-server`) only invokes published, immutable, read-only query template revisions with role checks, column masking, and hourly actor quotas.
- **Fail-Closed Proxy & Sandbox Headers**: All browser requests traverse server-side proxy boundaries with strict actor/tenant header control and `no-store` caching headers on sensitive runtime outputs.

## Threat Model Matrix: `LOCAL` Research Mode vs. `SESSION` / `OIDC` Multi-User Mode

OntoGate explicitly separates single-user localhost reproducibility from authenticated multi-user governance:

| Security Control | `LOCAL` + `PRACTICE` (Default `docker-compose.yml` Loopback) | `SESSION` / `OIDC` + `STANDARD` (Multi-User Production) | Automated Verification |
|---|---|---|---|
| **Network Exposure** | Bound strictly to `127.0.0.1:8080` and `127.0.0.1:3100` | TLS reverse proxy + explicit `ONTOLOGY_ALLOWED_ORIGINS` | `docker-compose.yml`, `DeploymentSecurityGuardTest` |
| **Actor Authentication** | Local development `X-Actor-Id` header accepted on loopback | HttpOnly signed session cookie (`ontogate_session`) or verified OIDC JWT; **unauthenticated forged `X-Actor-Id` rejected with `HTTP 401`** | `IdentityAccessIntegrationTest`, `SessionGovernanceThreatModelIntegrationTest`, `NimbusOidcIdentityAssertionVerifierTest` |
| **CSRF / Cross-Origin Writes** | Same-origin browser proxy | `SessionSameOriginWriteFilter` rejects cross-origin writes (`HTTP 403`) | `SessionSameOriginWriteFilterTest`, `SessionGovernanceThreatModelIntegrationTest` |
| **Separation of Duties** | Solo researcher self-approval allowed (logged explicitly in audit trail as `PRACTICE` solo sign-off) | **Strict two-person rule**: authenticated submitter cannot approve or reject their own review (`HTTP 422`), even if spoofing `X-Actor-Id` alongside a valid session cookie | `SessionGovernanceThreatModelIntegrationTest` |
| **Connector SSRF Guard** | `ONTOLOGY_CONNECTORS_ALLOW_PRIVATE_NETWORK=true` so local evaluation can query the sibling PostgreSQL container | `ONTOLOGY_CONNECTORS_ALLOW_PRIVATE_NETWORK=false` blocks RFC-1918, loopback, and metadata IP ranges | `DeploymentSecurityGuardTest` |
| **Secrets & Containers** | Local demo alias (`LOCAL_DEMO`) + non-root containers (`USER 10001`, `USER node`) | Mounted secret files (`ONTOLOGY_SECRET_PROVIDER=FILE`) + non-root containers (`chmod 750`) | `services/ontogate-api/Dockerfile`, `studio-web/Dockerfile` |

## Hardening Checklist Before Exposing OntoGate Beyond `127.0.0.1`

1. Replace all default database and connector credentials and inject secrets via mounted secret files (`ONTOLOGY_SECRET_PROVIDER=FILE`).
2. Set `ONTOLOGY_CONNECTORS_ALLOW_PRIVATE_NETWORK=false` to enforce SSRF protection on external connectors.
3. Switch `ONTOLOGY_IDENTITY_MODE` to `SESSION` or `OIDC` and `ONTOLOGY_DEFAULT_GOVERNANCE_TIER=STANDARD`.
4. Set `ONTOLOGY_DEPLOYMENT_MODE=PRODUCTION` so `DeploymentSecurityGuard` fails closed at startup if insecure local defaults remain active.

## Reporting a Vulnerability

Please **do not** open public GitHub issues for suspected security vulnerabilities.

- **Preferred channel**: Report privately via **GitHub Security Advisories** on the repository's `Security -> Advisories -> Report a vulnerability` tab (`https://github.com/Lucifer-Excelsior/ontogate-workbench/security/advisories/new` or your organization's fork advisory endpoint).
- **Direct maintainer contact**: Email the corresponding author / maintainer address listed in `CITATION.cff` (subject prefix: `[SECURITY] OntoGate`) with reproduction steps, affected component/version, and potential impact.
- **Response SLA**: We aim to acknowledge vulnerability reports within **5 business days** and coordinate disclosure once a patch and regression test are released.
