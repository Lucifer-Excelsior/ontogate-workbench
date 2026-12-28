#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

const ALLOWED_ROOT_FIELDS = new Set([
  "specVersion",
  "id",
  "projectId",
  "baseRevision",
  "source",
  "createdAt",
  "message",
  "operations",
]);

const ALLOWED_SOURCE_KINDS = new Set([
  "human",
  "ai",
  "import",
  "rdf_import",
  "system",
  "branch_merge",
  "ontology_module",
  "ontology_module_package",
  "document_candidate",
  "document-evidence",
  "quality-repair",
  "reference_rewrite",
]);

const ALLOWED_SOURCE_FIELDS = new Set([
  "kind",
  "actorId",
  "model",
  "evidence",
  "branchId",
  "mergeRequestId",
  "moduleId",
  "releaseId",
  "packageSha256",
  "proposalId",
  "batchId",
  "documentId",
  "extractionBatchId",
  "format",
  "qualityFindingCount",
]);

const ALLOWED_ENTITY_TYPES = new Set([
  "Class",
  "ObjectProperty",
  "DatatypeProperty",
  "AnnotationProperty",
  "NamedIndividual",
]);

const ALLOWED_OP_FIELDS = new Set([
  "op",
  "entityType",
  "iri",
  "newIri",
  "targetIri",
  "oldParentIri",
  "newParentIri",
  "predicate",
  "value",
  "language",
  "datatype",
  "reason",
  "ontologyIri",
  "importIris",
  "turtle",
  "packageSha256",
  "format",
  "mode",
  "parsedStatements",
  "addedStatements",
  "axiom",
  "shape",
  "targetId",
]);

const AXIOM_REQUIREMENTS = {
  SubClassOf: ["subClass", "superClass"],
  EquivalentClasses: ["classIri", "equivalentClass"],
  DisjointClasses: ["classIri", "disjointClass"],
  SubObjectPropertyOf: ["subProperty", "superProperty"],
  SubDataPropertyOf: ["subProperty", "superProperty"],
  ObjectPropertyCharacteristic: ["property", "characteristic"],
  DatatypePropertyCharacteristic: ["property", "characteristic"],
  ObjectPropertyDomain: ["property", "domain"],
  ObjectPropertyRange: ["property", "range"],
  DatatypePropertyDomain: ["property", "domain"],
  DatatypePropertyRange: ["property", "range"],
  InverseObjectProperties: ["property", "inverseProperty"],
  ClassAssertion: ["individual", "classIri"],
  ObjectPropertyAssertion: ["subject", "property", "object"],
  DataPropertyAssertion: ["subject", "property", "value"],
};

const ALLOWED_AXIOM_FIELDS = new Set([
  "type",
  "subClass",
  "superClass",
  "classIri",
  "equivalentClass",
  "disjointClass",
  "subProperty",
  "superProperty",
  "property",
  "inverseProperty",
  "characteristic",
  "domain",
  "range",
  "individual",
  "subject",
  "object",
  "value",
  "language",
  "datatype",
  "validFrom",
  "validUntil",
]);

const ALLOWED_SHAPE_FIELDS = new Set([
  "id",
  "targetClass",
  "path",
  "minCount",
  "maxCount",
  "minLength",
  "maxLength",
  "datatype",
  "classIri",
  "nodeKind",
  "pattern",
  "severity",
  "message",
  "language",
]);

const operationRequirements = {
  createEntity: ["entityType", "iri"],
  deprecateEntity: ["iri"],
  renameIri: ["iri", "newIri"],
  copyEntity: ["iri", "newIri"],
  moveClass: ["iri", "newParentIri"],
  mergeEntity: ["iri", "targetIri"],
  setAnnotation: ["iri", "predicate", "value"],
  removeAnnotation: ["iri", "predicate"],
  addAxiom: ["axiom"],
  removeAxiom: ["axiom"],
  addShape: ["shape"],
  removeShape: [],
  setOntologyImports: ["ontologyIri", "importIris"],
  importRdfModule: ["turtle"],
  importRdf: ["format", "parsedStatements", "addedStatements"],
};

function isAbsoluteIri(value) {
  return typeof value === "string" && /^[A-Za-z][A-Za-z0-9+.-]*:\S+$/.test(value);
}

function isValidIsoDateTime(value) {
  return typeof value === "string" && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/.test(value) && !Number.isNaN(Date.parse(value));
}

function isValidTermRef(value) {
  if (isAbsoluteIri(value)) return true;
  if (value && typeof value === "object" && !Array.isArray(value)) {
    const keys = Object.keys(value);
    return keys.every((k) => k === "iri" || k === "kind") && isAbsoluteIri(value.iri);
  }
  return false;
}

export function validateSemanticChangeSet(changeSet) {
  const errors = [];
  if (!changeSet || typeof changeSet !== "object" || Array.isArray(changeSet)) {
    return { valid: false, errors: ["ChangeSet must be a JSON object"] };
  }
  for (const key of Object.keys(changeSet)) {
    if (!ALLOWED_ROOT_FIELDS.has(key)) errors.push(`Unknown field: ${key}`);
  }
  if (changeSet.specVersion !== "0.1") errors.push("specVersion must be 0.1");
  for (const field of ["id", "projectId", "baseRevision", "createdAt", "message", "operations"]) {
    if (changeSet[field] === undefined) errors.push(`Missing field: ${field}`);
  }
  if (changeSet.id !== undefined && (!isAbsoluteIri(changeSet.id) || changeSet.id.length > 255)) {
    errors.push("Invalid id IRI format");
  }
  if (changeSet.projectId !== undefined && !isAbsoluteIri(changeSet.projectId)) {
    errors.push("Invalid projectId IRI format");
  }
  if (!/^sha256:[a-f0-9]{64}$/.test(changeSet.baseRevision ?? "")) errors.push("Invalid baseRevision format");
  if (changeSet.createdAt !== undefined && !isValidIsoDateTime(changeSet.createdAt)) {
    errors.push("Invalid createdAt date-time format");
  }
  if (changeSet.message !== undefined && (typeof changeSet.message !== "string" || changeSet.message.trim().length === 0 || changeSet.message.length > 500)) {
    errors.push("message must be a non-empty string up to 500 characters");
  }
  if (!Array.isArray(changeSet.operations) || changeSet.operations.length === 0) {
    errors.push("operations must be a non-empty array");
  }
  if (changeSet.source !== undefined) {
    if (!changeSet.source || typeof changeSet.source !== "object" || Array.isArray(changeSet.source)) {
      errors.push("source must be an object");
    } else {
      for (const key of Object.keys(changeSet.source)) {
        if (!ALLOWED_SOURCE_FIELDS.has(key)) errors.push(`Unknown source field: ${key}`);
      }
      if (!ALLOWED_SOURCE_KINDS.has(changeSet.source.kind)) {
        errors.push(`Invalid source.kind: ${changeSet.source.kind}`);
      }
      if (changeSet.source.actorId !== undefined && !isAbsoluteIri(changeSet.source.actorId)) {
        errors.push("Invalid source.actorId IRI format");
      }
      if (changeSet.source.kind === "ai") {
        if (!changeSet.source.model) errors.push("AI change set must declare model");
        if (!Array.isArray(changeSet.source.evidence) || changeSet.source.evidence.length === 0) {
          errors.push("AI change set must provide evidence");
        }
      }
    }
  }

  for (const [index, operation] of (Array.isArray(changeSet.operations) ? changeSet.operations : []).entries()) {
    if (!operation || typeof operation !== "object" || Array.isArray(operation)) {
      errors.push(`operations[${index}] must be an object`);
      continue;
    }
    for (const key of Object.keys(operation)) {
      if (!ALLOWED_OP_FIELDS.has(key)) errors.push(`operations[${index}] unknown field: ${key}`);
    }
    const required = operationRequirements[operation.op];
    if (!required) {
      errors.push(`operations[${index}] uses unknown op: ${operation.op}`);
      continue;
    }
    for (const field of required) {
      if (operation[field] === undefined || operation[field] === "") {
        errors.push(`operations[${index}] missing field: ${field}`);
      }
    }
    if (operation.op === "createEntity" && operation.entityType && !ALLOWED_ENTITY_TYPES.has(operation.entityType)) {
      errors.push(`operations[${index}] invalid entityType: ${operation.entityType}`);
    }
    for (const iriField of ["iri", "newIri", "targetIri", "oldParentIri", "newParentIri", "predicate", "datatype", "ontologyIri"]) {
      if (operation[iriField] !== undefined && operation[iriField] !== "" && !isAbsoluteIri(operation[iriField])) {
        errors.push(`operations[${index}] invalid IRI in ${iriField}`);
      }
    }
    if (operation.op === "addAxiom" || operation.op === "removeAxiom") {
      const axiom = operation.axiom;
      if (!axiom || typeof axiom !== "object" || Array.isArray(axiom)) {
        errors.push(`operations[${index}] axiom must be an object`);
      } else {
        for (const key of Object.keys(axiom)) {
          if (!ALLOWED_AXIOM_FIELDS.has(key)) errors.push(`operations[${index}] unknown axiom field: ${key}`);
        }
        const axReq = AXIOM_REQUIREMENTS[axiom.type];
        if (!axReq) {
          errors.push(`operations[${index}] unsupported axiom.type: ${axiom.type}`);
        } else {
          for (const f of axReq) {
            if (axiom[f] === undefined || axiom[f] === "") {
              errors.push(`operations[${index}] axiom missing field: ${f}`);
            } else if (f !== "value" && f !== "characteristic" && !isValidTermRef(axiom[f])) {
              errors.push(`operations[${index}] axiom.${f} must be an absolute IRI or term reference`);
            } else if (f === "characteristic" && !isAbsoluteIri(axiom[f])) {
              errors.push(`operations[${index}] axiom.characteristic must be an absolute IRI`);
            }
          }
        }
      }
    }
    if (operation.op === "addShape" && operation.shape && typeof operation.shape === "object") {
      const shape = operation.shape;
      for (const key of Object.keys(shape)) {
        if (!ALLOWED_SHAPE_FIELDS.has(key)) errors.push(`operations[${index}] unknown shape field: ${key}`);
      }
      for (const reqField of ["id", "targetClass", "path"]) {
        if (!isAbsoluteIri(shape[reqField])) {
          errors.push(`operations[${index}] shape.${reqField} must be an absolute IRI`);
        }
      }
      for (const intField of ["minCount", "maxCount", "minLength", "maxLength"]) {
        if (shape[intField] !== undefined && (!Number.isInteger(shape[intField]) || shape[intField] < 0)) {
          errors.push(`operations[${index}] shape.${intField} must be a non-negative integer`);
        }
      }
      if (shape.minCount !== undefined && shape.maxCount !== undefined && shape.minCount > shape.maxCount) {
        errors.push(`operations[${index}] shape.minCount cannot exceed shape.maxCount`);
      }
      if (shape.datatype !== undefined && shape.classIri !== undefined) {
        errors.push(`operations[${index}] shape.datatype and shape.classIri are mutually exclusive`);
      }
    }
    if (operation.op === "removeShape" && !operation.targetId && !operation.shape?.id) {
      errors.push(`operations[${index}] removeShape requires targetId or shape.id`);
    }
  }
  return { valid: errors.length === 0, errors };
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const file = process.argv[2];
  if (!file) {
    console.error("Usage: node scripts/validate-semantic-changeset.mjs <changeset.json>");
    process.exit(2);
  }
  const changeSet = JSON.parse(await readFile(resolve(file), "utf8"));
  const result = validateSemanticChangeSet(changeSet);
  if (!result.valid) {
    console.error(result.errors.join("\n"));
    process.exit(1);
  }
  console.log(`Semantic change set valid: ${changeSet.id}`);
}
