# Standard Compliance Example — Independent Portability Evidence

This structurally distinct domain package models standards, normative requirements, evaluated systems, and conformance assessments (`examples/standard-compliance/ontology-package`) under the FAIR `https://w3id.org/ontogate-workbench/...` identifier namespace and `OWL-2-EL` profile. The backend vertical slice test (`PlatformVerticalSliceTest.completesPortableDeliveryForTwoDifferentDomains`) executes data-source binding, modeling, layered verification, governed review, immutable release, and portable ZIP packaging.

Independent portability verification uses `RDFLib`, `OWL-RL`, and `pySHACL`:

```bash
docker run --rm -v "$PWD:/workspace" -w /workspace python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016 sh -c \
  'pip install --quiet -r scripts/portability-requirements.txt && python scripts/verify-portability.py examples/standard-compliance/ontology-package contracts/ontology-package.schema.json --as-of 2026-07-25T08:00:00Z --valid-at 2026-06-01T00:00:00Z'
```

Verified outputs:

- Manifest JSON Schema validation (Draft 2020-12 `$id: https://w3id.org/ontogate-workbench/spec/ontology-package/0.1/schema.json`, strict RFC 3986 URI & ISO-8601 checks, and `qualityEvidence`): **PASS**
- Manifest SHA-256: `c68907b75b8d8b155d65d46250b35d09f6d974c65e183e93f07ae39932bcf2f8`
- All 6 entrypoint files (`ontology.ttl`, `shapes.ttl`, `examples.jsonld`, `provenance.ttl`, `timeline.ttl`, `tests/cq-001.rq`) match manifest SHA-256 checksums
- RDF load counts: 36 ontology triples, 5 example triples, 5 provenance triples, 16 bi-temporal timeline triples (1 `ontogate:BiTemporalFact` under `https://w3id.org/ontogate-workbench/ns/bitemporal#`)
- Parameterized SPARQL 1.1 bi-temporal reconstruction (`asOf=2026-07-25T08:00:00Z`, `validAt=2026-06-01T00:00:00Z`): `reconstructedFactCount=1`
- Independent OWL-RL deductive closure: 41 asserted triples expanded to 226 triples
- Independent `pySHACL` validation across Standard, Requirement, and Assessment shapes: `conforms=true`
