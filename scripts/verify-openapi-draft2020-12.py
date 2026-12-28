#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
OpenAPI 3.1.0 / JSON Schema Draft 2020-12 Contract & Live Payload Verifier.

1. Validates every schema (recursively across nested properties, items, and combinators) in
   contracts/platform-api.openapi.yaml against the official JSON Schema Draft 2020-12 meta-schema
   and guards against unsatisfiable allOf + $ref targets declaring additionalProperties: false or
   unevaluatedProperties: false.
2. When passed a live HTTP trace JSON file (recorded by scripts/test-ui-contracts.mjs),
   validates every 2xx request body, documented status code, 2xx JSON response payload,
   and 4xx RFC 7807 application/problem+json ProblemDetails response against its published
   OpenAPI 3.1 Draft 2020-12 schema.
"""

from __future__ import annotations

import json
import os
import re
import sys
import urllib.parse
from pathlib import Path

import jsonschema
from jsonschema import Draft202012Validator
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012
import yaml

ROOT = Path(__file__).resolve().parent.parent
OPENAPI_FILE = ROOT / "contracts" / "platform-api.openapi.yaml"
CHANGESET_FILE = ROOT / "contracts" / "semantic-changeset.schema.json"
PACKAGE_FILE = ROOT / "contracts" / "ontology-package.schema.json"
BASE_URI = "https://w3id.org/ontogate-workbench/contracts/platform-api.openapi.yaml"
CHANGESET_URI = "https://w3id.org/ontogate-workbench/contracts/semantic-changeset.schema.json"
CHANGESET_CANONICAL_ID = "https://w3id.org/ontogate-workbench/spec/semantic-changeset/0.1/schema.json"
PACKAGE_CANONICAL_ID = "https://w3id.org/ontogate-workbench/spec/ontology-package/0.1/schema.json"


def load_registry_and_spec():
    openapi_doc = yaml.safe_load(OPENAPI_FILE.read_text(encoding="utf-8"))
    changeset_doc = json.loads(CHANGESET_FILE.read_text(encoding="utf-8"))
    package_doc = json.loads(PACKAGE_FILE.read_text(encoding="utf-8"))
    openapi_with_id = dict(openapi_doc)
    openapi_with_id.setdefault("$id", BASE_URI)
    changeset_resource = Resource.from_contents(changeset_doc, default_specification=DRAFT202012)
    package_resource = Resource.from_contents(package_doc, default_specification=DRAFT202012)
    registry = Registry().with_resources([
        (BASE_URI, Resource.from_contents(openapi_with_id, default_specification=DRAFT202012)),
        (CHANGESET_CANONICAL_ID, changeset_resource),
        (PACKAGE_CANONICAL_ID, package_resource),
        (CHANGESET_URI, changeset_resource),
        ("https://w3id.org/ontogate-workbench/contracts/./semantic-changeset.schema.json", changeset_resource),
    ])
    return openapi_with_id, registry


def _check_schema_node(location: str, schema: object, component_schemas: dict, issues: list[str]) -> None:
    if not isinstance(schema, dict):
        return
    try:
        Draft202012Validator.check_schema(schema)
    except Exception as exc:
        issues.append(f"{location}: invalid Draft 2020-12 schema: {exc}")
    if isinstance(schema.get("allOf"), list):
        for idx, branch in enumerate(schema["allOf"]):
            if isinstance(branch, dict) and isinstance(branch.get("$ref"), str):
                ref = branch["$ref"]
                if ref.startswith("#/components/schemas/"):
                    parent_name = ref.split("/")[-1]
                    parent = component_schemas.get(parent_name, {})
                    if isinstance(parent, dict):
                        if parent.get("additionalProperties") is False:
                            issues.append(
                                f"{location}: allOf[{idx}] references {parent_name} which declares "
                                "additionalProperties: false (unsatisfiable when composed in allOf)"
                            )
                        if parent.get("unevaluatedProperties") is False:
                            issues.append(
                                f"{location}: allOf[{idx}] references {parent_name} which declares "
                                "unevaluatedProperties: false (unsatisfiable when composed in allOf)"
                            )
            _check_schema_node(f"{location}.allOf[{idx}]", branch, component_schemas, issues)
    for combinator in ("oneOf", "anyOf", "prefixItems"):
        if isinstance(schema.get(combinator), list):
            for idx, branch in enumerate(schema[combinator]):
                _check_schema_node(f"{location}.{combinator}[{idx}]", branch, component_schemas, issues)
    for map_kw in ("properties", "patternProperties", "$defs", "definitions"):
        if isinstance(schema.get(map_kw), dict):
            for prop_name, prop_schema in schema[map_kw].items():
                _check_schema_node(f"{location}.{map_kw}.{prop_name}", prop_schema, component_schemas, issues)
    for sub_kw in ("items", "not", "if", "then", "else", "additionalProperties", "unevaluatedProperties"):
        sub = schema.get(sub_kw)
        if isinstance(sub, dict):
            _check_schema_node(f"{location}.{sub_kw}", sub, component_schemas, issues)


def verify_static_schemas(openapi_doc: dict) -> tuple[list[str], int]:
    issues: list[str] = []
    inline_count = 0

    changeset_schema = json.loads(CHANGESET_FILE.read_text(encoding="utf-8"))
    package_schema = json.loads(PACKAGE_FILE.read_text(encoding="utf-8"))
    try:
        Draft202012Validator.check_schema(changeset_schema)
    except Exception as exc:
        issues.append(f"contracts/semantic-changeset.schema.json: invalid Draft 2020-12 schema: {exc}")
    try:
        Draft202012Validator.check_schema(package_schema)
    except Exception as exc:
        issues.append(f"contracts/ontology-package.schema.json: invalid Draft 2020-12 schema: {exc}")

    schemas = openapi_doc.get("components", {}).get("schemas", {})
    for name, schema in schemas.items():
        _check_schema_node(f"components.schemas.{name}", schema, schemas, issues)

    for resp_name, resp_obj in openapi_doc.get("components", {}).get("responses", {}).items():
        if not isinstance(resp_obj, dict):
            continue
        for media_type, media_obj in resp_obj.get("content", {}).items():
            if isinstance(media_obj, dict) and "schema" in media_obj:
                inline_count += 1
                _check_schema_node(
                    f"components.responses.{resp_name}.content[{media_type}].schema",
                    media_obj["schema"],
                    schemas,
                    issues,
                )

    http_methods = {"get", "post", "put", "patch", "delete", "head", "options", "trace"}
    for path_tpl, path_item in openapi_doc.get("paths", {}).items():
        if not isinstance(path_item, dict):
            continue
        for method, op in path_item.items():
            if method.lower() not in http_methods or not isinstance(op, dict):
                continue
            op_prefix = f"paths[{path_tpl}].{method.lower()}"
            for p_idx, param in enumerate(op.get("parameters", []) or []):
                if isinstance(param, dict) and "schema" in param:
                    inline_count += 1
                    _check_schema_node(f"{op_prefix}.parameters[{p_idx}].schema", param["schema"], schemas, issues)
            req_body = op.get("requestBody")
            if isinstance(req_body, dict):
                for media_type, media_obj in req_body.get("content", {}).items():
                    if isinstance(media_obj, dict) and "schema" in media_obj:
                        inline_count += 1
                        _check_schema_node(
                            f"{op_prefix}.requestBody.content[{media_type}].schema",
                            media_obj["schema"],
                            schemas,
                            issues,
                        )
            for status_code, resp_obj in (op.get("responses") or {}).items():
                if not isinstance(resp_obj, dict):
                    continue
                for media_type, media_obj in resp_obj.get("content", {}).items():
                    if isinstance(media_obj, dict) and "schema" in media_obj:
                        inline_count += 1
                        _check_schema_node(
                            f"{op_prefix}.responses[{status_code}].content[{media_type}].schema",
                            media_obj["schema"],
                            schemas,
                            issues,
                        )
    return issues, inline_count


def compile_paths(openapi_doc: dict):
    compiled = []
    for tpl, path_item in openapi_doc.get("paths", {}).items():
        regex = "^" + re.sub(r"\{[^/]+\}", r"[^/]+", tpl) + "$"
        literal_len = len(re.sub(r"\{[^/]+\}", "", tpl))
        compiled.append((literal_len, tpl, re.compile(regex), path_item))
    compiled.sort(key=lambda item: (-item[0], item[1]))
    return compiled


def match_operation(compiled_paths, method: str, raw_path: str):
    clean_path = urllib.parse.urlsplit(raw_path).path
    m = method.lower()
    for _, tpl, pattern, path_item in compiled_paths:
        if pattern.match(clean_path) and isinstance(path_item, dict) and m in path_item:
            return tpl, path_item[m]
    return None, None


def make_validator(subschema: dict, registry: Registry) -> Draft202012Validator:
    wrapped = {
        "$schema": "https://json-schema.org/draft/2020-12/schema",
        "$id": BASE_URI,
        "components": registry.contents(BASE_URI).get("components", {}),
        "allOf": [subschema],
    }
    return Draft202012Validator(
        wrapped,
        registry=registry,
        format_checker=Draft202012Validator.FORMAT_CHECKER,
    )


def verify_trace(openapi_doc: dict, registry: Registry, trace_entries: list[dict]) -> tuple[int, int, list[str]]:
    compiled = compile_paths(openapi_doc)
    responses_comp = openapi_doc.get("components", {}).get("responses", {})
    errors: list[str] = []
    validated_2xx = 0
    validated_4xx = 0

    for idx, entry in enumerate(trace_entries):
        status = int(entry.get("status", 0))
        is_2xx = 200 <= status < 300
        is_4xx = 400 <= status < 500
        if not (is_2xx or is_4xx):
            continue
        method = str(entry.get("method", "GET")).upper()
        path = str(entry.get("path", ""))
        tpl, op = match_operation(compiled, method, path)
        if op is None:
            errors.append(f"[{idx}] {method} {path}: undocumented OpenAPI path/method")
            continue

        responses = op.get("responses", {})
        status_key = str(status)
        if status_key not in responses:
            errors.append(
                f"[{idx}] {method} {tpl}: undocumented HTTP {status} (declared: {sorted(responses.keys())})"
            )
            continue

        # Only enforce requestBody schema on 2xx calls (4xx calls may intentionally test invalid request payloads)
        if is_2xx and entry.get("hasJsonRequest"):
            req_schema = (
                op.get("requestBody", {})
                .get("content", {})
                .get("application/json", {})
                .get("schema")
            )
            if req_schema:
                validator = make_validator(req_schema, registry)
                for err in validator.iter_errors(entry.get("requestJson")):
                    loc = ".".join(str(p) for p in err.absolute_path) or "$"
                    errors.append(f"[{idx}] {method} {tpl} request ({loc}): {err.message}")

        if status != 204 and entry.get("hasJsonResponse"):
            resp_obj = responses[status_key]
            if isinstance(resp_obj, dict) and "$ref" in resp_obj:
                ref_name = resp_obj["$ref"].split("/")[-1]
                resp_obj = responses_comp.get(ref_name, {})
            content_map = resp_obj.get("content", {})
            if is_4xx:
                resp_ct = str(entry.get("responseContentType", "")).lower()
                if resp_ct and "application/problem+json" not in resp_ct:
                    errors.append(
                        f"[{idx}] {method} {tpl} HTTP {status}: expected application/problem+json Content-Type, got {resp_ct!r}"
                    )
                resp_schema = (
                    content_map.get("application/problem+json", {}).get("schema")
                    or content_map.get("application/json", {}).get("schema")
                )
            else:
                resp_schema = content_map.get("application/json", {}).get("schema")
            if resp_schema:
                validator = make_validator(resp_schema, registry)
                for err in validator.iter_errors(entry.get("responseJson")):
                    loc = ".".join(str(p) for p in err.absolute_path) or "$"
                    errors.append(f"[{idx}] {method} {tpl} HTTP {status} response ({loc}): {err.message}")
        if is_2xx:
            validated_2xx += 1
        else:
            validated_4xx += 1

    return validated_2xx, validated_4xx, errors


def main() -> int:
    openapi_doc, registry = load_registry_and_spec()
    static_issues, inline_schemas_validated = verify_static_schemas(openapi_doc)
    if static_issues:
        for issue in static_issues:
            print(f"OPENAPI_STATIC_ERROR: {issue}", file=sys.stderr)
        return 1

    validated_2xx = 0
    validated_4xx = 0
    if len(sys.argv) > 1:
        trace_path = Path(sys.argv[1])
        trace_entries = json.loads(trace_path.read_text(encoding="utf-8"))
        validated_2xx, validated_4xx, trace_errors = verify_trace(openapi_doc, registry, trace_entries)
        if trace_errors:
            for err in trace_errors[:25]:
                print(f"OPENAPI_PAYLOAD_MISMATCH: {err}", file=sys.stderr)
            return 1

    print(
        json.dumps(
            {
                "openapiVersion": openapi_doc.get("openapi"),
                "componentSchemasValidated": len(openapi_doc.get("components", {}).get("schemas", {})),
                "externalSchemasValidated": 2,
                "inlineSchemasValidated": inline_schemas_validated,
                "live2xxCallsValidated": validated_2xx,
                "live4xxCallsValidated": validated_4xx,
                "status": "PASS",
            }
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
