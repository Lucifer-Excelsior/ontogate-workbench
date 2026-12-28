# Local Standards Interoperability Fixtures

`graph.ttl`, `graph.rdf`, `graph.nt`, and `graph.jsonld` represent the same 8-triple RDF 1.1 graph, intentionally including blank nodes, multilingual language tags (`@en` and `@zh-CN`), booleans, and typed integer literals. Interoperability verification tests RDF graph isomorphism rather than textual serialization equality or blank-node identifier preservation.

`shapes.ttl` exercises SHACL Core cardinality, datatype, `sh:uniqueLang`, class, and sequence-path constraints; `query.rq` defines a deterministic SPARQL 1.1 `SELECT` query.

Run the independent Python verification script (`rdflib` + `pySHACL`) from the repository root:

```bash
python3 scripts/verify-standards-interop.py examples/interop /tmp/interop-evidence.json
```
