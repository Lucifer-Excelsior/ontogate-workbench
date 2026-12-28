# Multi-Format Document Evidence Fixtures

This directory provides self-authored, copyright-free fixtures for reproducing the governed document-to-ontology pipeline:
**Upload → Parse → Evidence Locator → Candidate Review → Atomic ChangeSet → PROV-O Provenance**.

Source documents are provided in Markdown, HTML, and plain text. Run the following command (no external dependencies required) to regenerate the semantically equivalent PDF and DOCX binary fixtures:

```bash
python3 examples/document-evidence/generate_binary_fixtures.py
```

All five formats produce heading, body, and table/field evidence blocks. The baseline candidate set in `expected-candidates.json` verifies evidence localization and entity-type coverage without conflating candidate acceptance rates with LLM accuracy.
