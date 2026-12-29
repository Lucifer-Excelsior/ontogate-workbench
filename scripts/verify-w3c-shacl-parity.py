#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Independent Python (RDFLib + OWL-RL + pySHACL) cross-check of the official W3C SHACL Core
Test Suite (98 approved tests) against OntoGate's recorded Layer-4 report
(results/w3c-shacl-core-latest.json)."""

from __future__ import annotations

import json
import sys
import warnings
from pathlib import Path
from urllib.parse import unquote, urlparse

import pyshacl
import rdflib

warnings.filterwarnings("ignore")

SH = rdflib.Namespace("http://www.w3.org/ns/shacl#")
MF = rdflib.Namespace("http://www.w3.org/2001/sw/DataAccess/tests/test-manifest#")
SHT = rdflib.Namespace("http://www.w3.org/ns/shacl-test#")


def main() -> int:
    repo_root = Path(__file__).resolve().parent.parent
    suite_root = repo_root / "examples" / "benchmarks" / "w3c-shacl-core"
    java_report_path = repo_root / "results" / "w3c-shacl-core-latest.json"
    out_path = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else None

    java_report = json.loads(java_report_path.read_text(encoding="utf-8"))
    tests = java_report["allTests"]
    assert len(tests) == 98, f"Expected 98 approved W3C SHACL Core tests, got {len(tests)}"

    none_conforms = 0
    none_conforms_count = 0
    owlrl_conforms = 0
    owlrl_conforms_count = 0
    parity_owlrl_conforms = 0
    parity_owlrl_conforms_count = 0
    parity_diffs = []

    for t in tests:
        mp = (suite_root / t["relativePath"]).resolve()
        mg = rdflib.Graph().parse(str(mp), format="turtle", publicID=mp.as_uri())
        action = next(mg.objects(None, MF.action))
        dp = Path(unquote(urlparse(str(mg.value(action, SHT.dataGraph))).path))
        sp = Path(unquote(urlparse(str(mg.value(action, SHT.shapesGraph))).path))

        dg1 = rdflib.Graph().parse(str(dp), format="turtle", publicID=dp.as_uri())
        sg1 = dg1 if dp == sp else rdflib.Graph().parse(str(sp), format="turtle", publicID=sp.as_uri())
        c1, rg1, _ = pyshacl.validate(dg1, shacl_graph=sg1, inference="none", abort_on_first=False, meta_shacl=False)
        n1 = len(list(rg1.objects(None, SH.result)))
        if c1 == t["expectedConforms"]:
            none_conforms += 1
        if c1 == t["expectedConforms"] and n1 == t["expectedResultCount"]:
            none_conforms_count += 1

        dg2 = rdflib.Graph().parse(str(dp), format="turtle", publicID=dp.as_uri())
        sg2 = dg2 if dp == sp else rdflib.Graph().parse(str(sp), format="turtle", publicID=sp.as_uri())
        c2, rg2, _ = pyshacl.validate(dg2, shacl_graph=sg2, inference="owlrl", abort_on_first=False, meta_shacl=False)
        n2 = len(list(rg2.objects(None, SH.result)))
        if c2 == t["expectedConforms"]:
            owlrl_conforms += 1
        if c2 == t["expectedConforms"] and n2 == t["expectedResultCount"]:
            owlrl_conforms_count += 1

        jf = t["fullLayer4PreClosure"]
        if jf["actualConforms"] == c2:
            parity_owlrl_conforms += 1
        if jf["actualConforms"] == c2 and jf["actualResultCount"] == n2:
            parity_owlrl_conforms_count += 1
        else:
            parity_diffs.append({
                "id": t["id"],
                "expected": {"conforms": t["expectedConforms"], "results": t["expectedResultCount"]},
                "ontogateFullLayer4": {"conforms": jf["actualConforms"], "results": jf["actualResultCount"]},
                "pyshaclOwlrl": {"conforms": c2, "results": n2},
            })

    summary = {
        "totalApprovedTests": len(tests),
        "pyshaclVersion": getattr(pyshacl, "__version__", "unknown"),
        "rdflibVersion": getattr(rdflib, "__version__", "unknown"),
        "pyshaclNone": {
            "conformsPass": none_conforms,
            "conformsAndCountPass": none_conforms_count,
        },
        "pyshaclOwlrl": {
            "conformsPass": owlrl_conforms,
            "conformsAndCountPass": owlrl_conforms_count,
        },
        "ontogateFullLayer4VsPyshaclOwlrlParity": {
            "conformsParity": parity_owlrl_conforms,
            "conformsAndCountParity": parity_owlrl_conforms_count,
            "diffs": parity_diffs,
        },
    }

    payload = json.dumps(summary, indent=2)
    if out_path is not None:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(payload + "\n", encoding="utf-8")
    print(payload)

    assert none_conforms_count == 97, f"Unexpected pySHACL(none) pass count: {none_conforms_count}"
    assert owlrl_conforms == 96 and owlrl_conforms_count == 93, (
        f"Unexpected pySHACL(owlrl) counts: {owlrl_conforms}/{owlrl_conforms_count}"
    )
    assert parity_owlrl_conforms == 97 and parity_owlrl_conforms_count == 97, (
        f"Unexpected cross-engine parity: {parity_owlrl_conforms}/{parity_owlrl_conforms_count}"
    )
    assert [d["id"] for d in parity_diffs] == ["property/uniqueLang-002"], (
        f"Unexpected cross-engine diff set: {parity_diffs}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
