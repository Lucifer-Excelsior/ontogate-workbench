#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Independent RDFLib/pySHACL interoperability verification for the shared fixture."""

import json
import platform
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import pyshacl
import rdflib
from pyshacl import validate
from rdflib.compare import isomorphic


FORMATS = {
    "Turtle": ("graph.ttl", "turtle"),
    "RDF/XML": ("graph.rdf", "xml"),
    "N-Triples": ("graph.nt", "nt"),
    "JSON-LD": ("graph.jsonld", "json-ld"),
}


def verify(fixture_dir: Path) -> dict:
    started = time.perf_counter()
    graphs = {
        label: rdflib.Graph().parse(fixture_dir / filename, format=rdf_format)
        for label, (filename, rdf_format) in FORMATS.items()
    }
    reference = graphs["Turtle"]
    if len(reference) != 8:
        raise AssertionError(f"expected 8 triples, got {len(reference)}")

    formats = {}
    for label, (_, rdf_format) in FORMATS.items():
        graph = graphs[label]
        equivalent = isomorphic(reference, graph)
        serialized = graph.serialize(format=rdf_format)
        reparsed = rdflib.Graph().parse(data=serialized, format=rdf_format)
        round_trip = isomorphic(graph, reparsed)
        if not equivalent or not round_trip:
            raise AssertionError(f"{label} graph equivalence/round-trip failed")
        formats[label] = {"parse": "PASS", "roundTrip": "PASS", "graphIsomorphic": True}

    shapes = rdflib.Graph().parse(fixture_dir / "shapes.ttl", format="turtle")
    valid_conforms, _, _ = validate(reference, shacl_graph=shapes, inference="none")
    invalid = rdflib.Graph().parse(
        data="""
          @prefix ex: <https://example.org/interop#> .
          ex:invalid a ex:AssessedSystem .
        """,
        format="turtle",
    )
    invalid_conforms, invalid_report, _ = validate(invalid, shacl_graph=shapes, inference="none")
    if not valid_conforms or invalid_conforms:
        raise AssertionError("SHACL positive/negative control failed")
    result_type = rdflib.URIRef("http://www.w3.org/ns/shacl#ValidationResult")
    violation_count = len(set(invalid_report.subjects(rdflib.RDF.type, result_type)))

    query = (fixture_dir / "query.rq").read_text(encoding="utf-8")
    rows = list(reference.query(query))
    if len(rows) != 1 or str(rows[0].assessment) != "https://example.org/interop#assessment-1":
        raise AssertionError("SPARQL expected binding failed")

    return {
        "implementation": "RDFLib + pySHACL",
        "version": f"RDFLib {rdflib.__version__} / pySHACL {pyshacl.__version__}",
        "runtime": f"Python {platform.python_version()}",
        "executedAt": datetime.now(timezone.utc).isoformat(),
        "durationMs": round((time.perf_counter() - started) * 1000),
        "formats": formats,
        "graph": {"tripleCount": 8, "crossFormatIsomorphic": True, "blankNodeAware": True},
        "shacl": {
            "validGraphConforms": bool(valid_conforms),
            "invalidGraphConforms": bool(invalid_conforms),
            "invalidViolationCount": violation_count,
        },
        "sparql": {"query": "SPARQL 1.1 SELECT", "rowCount": len(rows), "expectedBindings": True},
        "status": "PASS",
    }


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("usage: verify-standards-interop.py <fixture-dir> <evidence-json>")
    result = verify(Path(sys.argv[1]).resolve())
    output = Path(sys.argv[2]).resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))
