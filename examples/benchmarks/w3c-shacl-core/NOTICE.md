# Official W3C SHACL Core Test Suite (Offline Snapshot)

- **Upstream Repository:** `https://github.com/w3c/data-shapes` (`data-shapes-test-suite/tests/core/`)
- **Pinned Commit SHA:** `1dcbcbdf7bb5c8c887cca63bded4ef6666f8e439` (`gh-pages`)
- **License:** W3C Software and Document License (`LICENSE.md` preserved verbatim alongside this directory; `https://www.w3.org/Consortium/Legal/copyright-software`)
- **Scope:** All **98** `mf:status sht:approved` `sht:Validate` test cases across all 7 W3C SHACL Core categories (`complex`: 2, `misc`: 5, `node`: 32, `path`: 13, `property`: 38, `targets`: 7, `validation-reports`: 1).
- **Reproducibility:**
  - Java Layer-4 evaluator & JUnit regression test: `npm run evaluate:shacl-w3c` (or `W3cShaclCoreConformanceTest` inside `npm run test:api`) writing `results/w3c-shacl-core-latest.json`.
  - Independent Python (`RDFLib` / `OWL-RL` / `pySHACL`) cross-check: `python scripts/verify-w3c-shacl-parity.py`.
