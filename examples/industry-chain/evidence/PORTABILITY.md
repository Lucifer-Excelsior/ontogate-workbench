# Industry Chain Example — Independent Portability Evidence

This cross-domain reference package models organizations, technologies, products, and R&D relationships (`examples/industry-chain/ontology-package`) under the FAIR `https://w3id.org/ontogate-workbench/...` identifier namespace and `OWL-2-EL` profile. The end-to-end backend vertical slice test (`PlatformVerticalSliceTest.completesPortableDeliveryForTwoDifferentDomains`) exercises solution creation, OWL modeling, data-source binding, semantic mapping, layered verification, capability tests, governed review, immutable release, and Ontology Package ZIP export.

Independent portability verification uses a Python RDF toolchain distinct from the Java/Jena backend (`RDFLib`, `OWL-RL`, `pySHACL`):

```bash
docker run --rm -v "$PWD:/workspace" -w /workspace python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016 sh -c \
  'pip install --quiet -r scripts/portability-requirements.txt && python scripts/verify-portability.py examples/industry-chain/ontology-package contracts/ontology-package.schema.json --as-of 2026-07-24T08:00:00Z --valid-at 2026-06-01T00:00:00Z'
```

Verified outputs:

- Manifest JSON Schema validation (Draft 2020-12 `$id: https://w3id.org/ontogate-workbench/spec/ontology-package/0.1/schema.json`, strict RFC 3986 URI & ISO-8601 checks, and `qualityEvidence`): **PASS**
- Manifest SHA-256: `e39251d61564a897b8162d56b89d75d089e625aef2d961c1a2d18a2f079ea7a5`
- All 6 entrypoint files (`ontology.ttl`, `shapes.ttl`, `examples.jsonld`, `provenance.ttl`, `timeline.ttl`, `tests/cq-001.rq`) match manifest SHA-256 checksums
- RDF load counts: 23 ontology triples, 3 example triples, 5 provenance triples, 51 bi-temporal timeline triples (3 `ontogate:BiTemporalFact` occurrences including bounded validity, `prov:invalidatedAtTime`, and `ontogate:supersededBy` under `https://w3id.org/ontogate-workbench/ns/bitemporal#`)
- Parameterized SPARQL 1.1 bi-temporal reconstruction (`asOf=2026-07-24T08:00:00Z`, `validAt=2026-06-01T00:00:00Z`): `reconstructedFactCount=2` (and post-supersession `asOf=2026-07-24T09:30:00Z`, `validAt=2026-07-15T00:00:00Z`: `reconstructedFactCount=2`)
- Independent OWL-RL deductive closure: 26 asserted triples expanded to 189 triples
- Independent `pySHACL` validation: `conforms=true`
