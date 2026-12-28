#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
const apiBase = process.env.PLATFORM_API_BASE_URL || "http://127.0.0.1:8080/api/v1";
const actorId = process.env.LOCAL_SAMPLE_ACTOR_ID || "urn:user:local-owner";
const actorName = process.env.LOCAL_SAMPLE_ACTOR_NAME || "Local Owner";
const sampleName = process.env.LOCAL_SAMPLE_NAME || "OntoGate Starter Workspace";

async function request(path, options = {}) {
  const response = await fetch(`${apiBase}${path}`, {
    ...options,
    headers: {
      "X-Actor-Id": actorId,
      "X-Actor-Name": actorName,
      ...(options.body ? { "Content-Type": "application/json" } : {}),
      ...options.headers,
    },
  });
  if (!response.ok) {
    throw new Error(`${options.method || "GET"} ${path} failed (${response.status}): ${(await response.text()).slice(0, 800)}`);
  }
  return response.status === 204 ? null : response.json();
}

const existing = await request("/solutions");
let workspace = existing.find((item) => item.name === sampleName);
let created = false;

if (!workspace) {
  const result = await request("/solutions", {
    method: "POST",
    body: JSON.stringify({
      name: sampleName,
      summary: "Starter governed workspace for local OWL modeling, SHACL validation, and MCP publication.",
      businessGoal: "Build a traceable, validated, and reproducible domain ontology.",
      category: "Research",
      targetUsers: "Ontology Engineers & Researchers",
      baseIri: `https://example.org/ontogate/starter-${Date.now()}#`,
      defaultLanguage: "en",
      governanceTier: "PRACTICE",
      capabilityQuestions: [
        {
          question: "Which governed classes, properties, and facts are recorded in the workspace?",
          acceptanceCriteria: "Answers are reproducible via SPARQL 1.1 and verified by OWL 2 EL and SHACL gates.",
        },
      ],
    }),
  });
  workspace = result.solution;
  created = true;
}

const projectId = workspace.ontologyProjectId;
console.log(JSON.stringify({
  status: "PASS",
  created,
  solutionId: workspace.id,
  projectId,
  openUrl: `http://localhost:3100/?project=${encodeURIComponent(projectId)}`,
  nextStep: "Open the OntoGate Workbench URL to author OWL classes, run preflight checks, or import an existing RDF/OWL file.",
}, null, 2));
