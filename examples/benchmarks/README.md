# Standard Benchmark Ontologies (Offline-Bundled for Reproducibility)

To ensure deterministic, offline-reproducible evaluation in `npm run benchmark:paper` (Table 2B) and `npm run evaluate:gate` (W3C Corpus Mutation Suite) without external network dependencies, OntoGate bundles six widely cited, open-licensed W3C, OBO Foundry, and Semantic Web benchmark ontologies verbatim (spanning 345 to 11,705 RDF triples):

| File | Standard / Benchmark Ontology | Snapshot Version / `owl:versionIRI` | Format | Raw File Triples | Upstream Canonical URI | License & Attribution | SHA-256 Digest |
|---|---|---|---:|---|---|---|---|
| `prov-o.ttl` | W3C PROV-O (Provenance Ontology) | `prov-o-20130430` (`http://www.w3.org/ns/prov-o-20130430`) | Turtle | 1,146 | `https://www.w3.org/ns/prov-o.ttl` | W3C Software and Document License (`https://www.w3.org/copyright/software-license-2023/`); © W3C | `7d203989f67b38bca572253942acc5a1bf24ce3ccfece16f072dcb4be2b79a96` |
| `sosa.ttl` | W3C/OGC SOSA (Sensor, Observation, Sample, and Actuator) | `sosa/ssn-2017` (W3C Recommendation 19 Oct 2017) | Turtle | 345 | `https://www.w3.org/ns/sosa/sosa.ttl` | W3C Software and Document License / OGC Software License (`https://www.w3.org/copyright/software-license-2023/`, `https://www.ogc.org/ogc/Software`); © W3C & OGC | `c70b0d1c843c0047e4c98e0a89392e46a05752ff6365bda7f7f55303905a0392` |
| `ssn.ttl` | W3C/OGC SSN (Semantic Sensor Network) | `sosa/ssn-2017` (W3C Recommendation 19 Oct 2017) | Turtle | 520 | `https://www.w3.org/ns/ssn/ssn.ttl` | W3C Software and Document License / OGC Software License (`https://www.w3.org/copyright/software-license-2023/`, `https://www.ogc.org/ogc/Software`); © W3C & OGC | `184d86189191146e314cc52b1bceb96fca11e70aacbc160d71588102a5153eb9` |
| `pizza.owl` | Manchester University Pizza Ontology (OWL 2 DL Benchmark) | `pizza 2.0.0` (`http://www.co-ode.org/ontologies/pizza/2.0.0`) | RDF/XML | 1,944 | `https://protege.stanford.edu/ontologies/pizza/pizza.owl` | CC BY 3.0 (`https://creativecommons.org/licenses/by/3.0/`); © University of Manchester (Alan Rector, Nick Drummond, Matthew Horridge et al.) | `f1af596252f2e2a9f2df85bc64a9384dcf88a558084c25add5ffedca163ba45a` |
| `symp.owl` | OBO Foundry Symptom Ontology (OWL 2 EL Complete Biomedical Benchmark) | `symp 2026-07-30` (`http://purl.obolibrary.org/obo/symp/releases/2026-07-30/symp.owl`) | RDF/XML | 8,763 | `http://purl.obolibrary.org/obo/symp.owl` | CC0 1.0 Universal Public Domain Dedication (`https://creativecommons.org/publicdomain/zero/1.0/`); OBO Foundry Symptom Ontology Contributors | `9054e6a87d4af4ac18876aef953a5cf151aa0a3d82d15f8850928bd0413e5b87` |
| `ro.owl` | OBO Foundry Relation Ontology (Medium-Scale Biomedical Benchmark) | `ro 2026-09-04` (`http://purl.obolibrary.org/obo/ro/releases/2026-09-04/ro.owl`) | RDF/XML | 11,705 | `http://purl.obolibrary.org/obo/ro.owl` | CC0 1.0 Universal Public Domain Dedication (`https://creativecommons.org/publicdomain/zero/1.0/`); OBO Foundry Relation Ontology Contributors | `9a3190d49564743aa00f0b0f2e2d9c5fc5673ac7bb3c369284bf490294d42f77` |

Verify all bundled digests locally:

```bash
shasum -a 256 examples/benchmarks/prov-o.ttl examples/benchmarks/sosa.ttl examples/benchmarks/ssn.ttl examples/benchmarks/pizza.owl examples/benchmarks/symp.owl examples/benchmarks/ro.owl
```

These files are kept unmodified as external benchmark inputs to measure OntoGate's RDF/OWL ingestion latency, ELK OWL 2 EL classification/coherency checks (including explicit four-valued `owlReasoningStatus` completeness reporting and uncapped `owlProfileViolationTotalCount`), deterministic 2-hop TBox graph analytics, and real-world corpus mutation gating. (Note: when merged into a newly initialized OntoGate project workspace, 1–3 project metadata triples (`owl:Ontology` / `dcterms:title` / workspace header statements) are added alongside the raw imported statements.)

## Official W3C SHACL Core Test Suite (`examples/benchmarks/w3c-shacl-core/`)

To provide independent third-party SHACL Core specification conformance evidence beyond author-constructed scenarios, OntoGate also bundles all **98** `mf:status sht:approved` `sht:Validate` test cases across all 7 categories (`complex`, `misc`, `node`, `path`, `property`, `targets`, `validation-reports`) of the official [W3C SHACL Core Test Suite](https://github.com/w3c/data-shapes/tree/1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439/data-shapes-test-suite/tests/core) (pinned commit `1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439`, W3C Software and Document License preserved verbatim in `w3c-shacl-core/LICENSE.md`). Run `npm run evaluate:shacl-w3c` (or `W3cShaclCoreConformanceTest` in `npm run test:api`) and `python scripts/verify-w3c-shacl-parity.py` to reproduce `results/w3c-shacl-core-latest.json` offline.
