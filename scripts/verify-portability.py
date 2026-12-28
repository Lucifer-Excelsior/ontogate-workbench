#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Independent ontology-package loader, SHACL verifier, and SPARQL 1.1 bi-temporal reconstructor."""

import argparse
import base64
import binascii
import hashlib
import json
import math
import platform
import re
import struct
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
from fractions import Fraction
from pathlib import Path

import owlrl
import pyshacl
import rdflib

rdflib.NORMALIZE_LITERALS = False
from jsonschema import Draft202012Validator, FormatChecker
from owlrl import DeductiveClosure, OWLRL_Semantics
from pyshacl import validate

XSD_NS = "http://www.w3.org/2001/XMLSchema#"
XSD_STRING = XSD_NS + "string"
OWL_REAL = "http://www.w3.org/2002/07/owl#real"
OWL_RATIONAL = "http://www.w3.org/2002/07/owl#rational"
RDF_PLAIN_LITERAL = "http://www.w3.org/1999/02/22-rdf-syntax-ns#PlainLiteral"
RDF_LANG_STRING = "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"
RDF_LANG_RANGE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#langRange"
RDF_XML_LITERAL = "http://www.w3.org/1999/02/22-rdf-syntax-ns#XMLLiteral"
RDFS_LITERAL = "http://www.w3.org/2000/01/rdf-schema#Literal"
XSD_DATE_TIME_STAMP = XSD_NS + "dateTimeStamp"
XSD_HEX_BINARY = XSD_NS + "hexBinary"
XSD_BASE64_BINARY = XSD_NS + "base64Binary"
XSD_BINARY_DATATYPES: set[str] = {XSD_HEX_BINARY, XSD_BASE64_BINARY}
EXPLICIT_TZ_RE = re.compile(r".*(?:[Zz]|[+-]\d{2}:\d{2})$")
OWL_RATIONAL_RE = re.compile(r"^[+-]?\d+\s*/\s*[1-9]\d*$")
MIDNIGHT_24_RE = re.compile(r"^([+-]?\d{4,}-\d{2}-\d{2})T24:00:00(?:\.0+)?([Zz]|[+-]\d{2}:\d{2})?$")
XSD_DATE_RE = re.compile(r"^(-?\d{4,}-\d{2}-\d{2})([Zz]|[+-]\d{2}:\d{2})?$")
XSD_TIME_24_RE = re.compile(r"^24:00:00(?:\.0+)?([Zz]|[+-]\d{2}:\d{2})?$")
XSD_LANG_RE = re.compile(r"^[a-zA-Z]{1,8}(?:-[a-zA-Z0-9]{1,8})*\Z")
# XML 1.0 Fifth Edition NameStartChar / NameChar ranges matching Java Xerces xsd:NCName / xsd:Name / xsd:NMTOKEN.
_XML_NCNAME_START_CHARS = (
    "A-Za-z_"
    "\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u02FF"
    "\u0370-\u037D\u037F-\u1FFF\u200C-\u200D\u2070-\u218F"
    "\u2C00-\u2FEF\u3001-\uD7FF\uF900-\uFDCF\uFDF0-\uFFFD"
    "\U00010000-\U000EFFFF"
)
_XML_NCNAME_CHARS = _XML_NCNAME_START_CHARS + "0-9.\\-\u00B7\u0300-\u036F\u203F-\u2040"
XSD_NCNAME_RE = re.compile(rf"^[{_XML_NCNAME_START_CHARS}][{_XML_NCNAME_CHARS}]*\Z")
XSD_NAME_RE = re.compile(rf"^[:{_XML_NCNAME_START_CHARS}][:{_XML_NCNAME_CHARS}]*\Z")
XSD_NMTOKEN_RE = re.compile(rf"^[:{_XML_NCNAME_CHARS}]+\Z")
ISO8601_INSTANT_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$")
RFC3986_URI_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*:[^\s<>\"{}|\\^`]+$")

MANIFEST_FORMAT_CHECKER = FormatChecker()


@MANIFEST_FORMAT_CHECKER.checks("uri")
def _check_uri_format(value: object) -> bool:
    return isinstance(value, str) and bool(RFC3986_URI_RE.match(value))


@MANIFEST_FORMAT_CHECKER.checks("date-time")
def _check_datetime_format(value: object) -> bool:
    return isinstance(value, str) and bool(ISO8601_INSTANT_RE.match(value))
STATE_AT_SPARQL = """
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
PREFIX prov: <http://www.w3.org/ns/prov#>
PREFIX time: <http://www.w3.org/2006/time#>
PREFIX ontogate: <https://w3id.org/ontogate-workbench/ns/bitemporal#>

SELECT DISTINCT ?s ?p ?o WHERE {
  ?fact a rdf:Statement , ontogate:BiTemporalFact ;
        rdf:subject ?s ;
        rdf:predicate ?p ;
        rdf:object ?o ;
        prov:generatedAtTime ?recordedAt ;
        time:hasTime ?interval .
  ?interval time:hasBeginning/time:inXSDDateTimeStamp ?validFrom .
  OPTIONAL { ?fact prov:invalidatedAtTime ?recordedUntil . }
  OPTIONAL { ?interval time:hasEnd/time:inXSDDateTimeStamp ?validUntil . }
  FILTER(xsd:dateTime(STR(?recordedAt)) <= ?asOf)
  FILTER(!BOUND(?recordedUntil) || xsd:dateTime(STR(?recordedUntil)) > ?asOf)
  FILTER(xsd:dateTime(STR(?validFrom)) <= ?validAt)
  FILTER(!BOUND(?validUntil) || xsd:dateTime(STR(?validUntil)) > ?validAt)
}
ORDER BY STR(?s) STR(?p) STR(?o)
"""


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _canonical_literal_value(lit: rdflib.Literal) -> str:
    """Normalizes typed RDF 1.1 literals to canonical value-space lexical strings (matching Java/RDFLib parity)."""
    if lit.language:
        return str(lit)
    dt = str(lit.datatype) if lit.datatype else XSD_STRING
    try:
        py_val = lit.toPython()
        if dt == "http://www.w3.org/2001/XMLSchema#boolean" and isinstance(py_val, bool):
            return "true" if py_val else "false"
        if dt in (
            "http://www.w3.org/2001/XMLSchema#integer",
            "http://www.w3.org/2001/XMLSchema#int",
            "http://www.w3.org/2001/XMLSchema#long",
            "http://www.w3.org/2001/XMLSchema#short",
            "http://www.w3.org/2001/XMLSchema#byte",
            "http://www.w3.org/2001/XMLSchema#nonNegativeInteger",
            "http://www.w3.org/2001/XMLSchema#positiveInteger",
            "http://www.w3.org/2001/XMLSchema#nonPositiveInteger",
            "http://www.w3.org/2001/XMLSchema#negativeInteger",
            "http://www.w3.org/2001/XMLSchema#unsignedLong",
            "http://www.w3.org/2001/XMLSchema#unsignedInt",
            "http://www.w3.org/2001/XMLSchema#unsignedShort",
            "http://www.w3.org/2001/XMLSchema#unsignedByte",
        ) and isinstance(py_val, int):
            return str(py_val)
        if dt in (
            "http://www.w3.org/2001/XMLSchema#double",
            "http://www.w3.org/2001/XMLSchema#float",
        ) and isinstance(py_val, float):
            if dt == XSD_NS + "float" and not math.isnan(py_val) and not math.isinf(py_val):
                try:
                    py_val = struct.unpack(">f", struct.pack(">f", py_val))[0]
                except OverflowError:
                    py_val = math.copysign(math.inf, py_val)
            return repr(py_val)
        if dt == XSD_NS + "date":
            trimmed = str(lit).strip()
            if trimmed.endswith("+00:00") or trimmed.endswith("-00:00"):
                return trimmed[:-6] + "Z"
            if trimmed.endswith("z"):
                return trimmed[:-1] + "Z"
            return trimmed
        if dt == "http://www.w3.org/2001/XMLSchema#decimal":
            from decimal import Decimal
            return format(Decimal(str(py_val)).normalize(), "f")
        if dt == XSD_HEX_BINARY:
            trimmed = str(lit).strip()
            if len(trimmed) % 2 == 0 and all(c in "0123456789abcdefABCDEF" for c in trimmed):
                return trimmed.upper()
        if dt == XSD_BASE64_BINARY:
            decoded = _decode_binary_literal(str(lit), XSD_BASE64_BINARY)
            if decoded is not None:
                return base64.b64encode(decoded).decode("ascii")
        if dt == OWL_RATIONAL:
            trimmed = str(lit).strip()
            if OWL_RATIONAL_RE.match(trimmed):
                num_s, den_s = trimmed.split("/", 1)
                frac = Fraction(int(num_s.strip()), int(den_s.strip()))
                return f"{frac.numerator}/{frac.denominator}"
    except Exception:
        pass
    return str(lit)


def canonical_fact_from_node(subj: rdflib.term.Identifier, pred: rdflib.term.Identifier, obj: rdflib.term.Identifier) -> dict:
    if isinstance(obj, rdflib.Literal):
        lang = obj.language or ""
        if lang:
            datatype = "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"
        else:
            datatype = str(obj.datatype) if obj.datatype else XSD_STRING
        return {
            "subject": str(subj),
            "predicate": str(pred),
            "objectKind": "LITERAL",
            "objectValue": _canonical_literal_value(obj),
            "objectDatatype": datatype,
            "objectLang": lang,
        }
    return {
        "subject": str(subj),
        "predicate": str(pred),
        "objectKind": "RESOURCE",
        "objectValue": str(obj),
        "objectDatatype": None,
        "objectLang": None,
    }


def canonical_fact_from_api(row: dict) -> dict:
    kind = row["objectKind"]
    if kind == "LITERAL":
        lang = row.get("objectLang") or ""
        dt = row.get("objectDatatype") or (
            "http://www.w3.org/1999/02/22-rdf-syntax-ns#langString" if lang else XSD_STRING
        )
        lit = rdflib.Literal(row["objectValue"], lang=lang or None, datatype=None if lang else rdflib.URIRef(dt))
        return {
            "subject": row["subject"],
            "predicate": row["predicate"],
            "objectKind": "LITERAL",
            "objectValue": _canonical_literal_value(lit),
            "objectDatatype": dt,
            "objectLang": lang,
        }
    return {
        "subject": row["subject"],
        "predicate": row["predicate"],
        "objectKind": "RESOURCE",
        "objectValue": row["objectValue"],
        "objectDatatype": None,
        "objectLang": None,
    }


def _normalize_iso_micros(ts: str, flag_name: str) -> str:
    """Normalizes an ISO-8601 instant to UTC microsecond precision (half-up rounding matching PostgreSQL TIMESTAMPTZ)."""
    if not ISO8601_INSTANT_RE.match(ts):
        raise ValueError(f"Invalid ISO-8601 timestamp for {flag_name}: {ts}")
    m = re.match(
        r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})$",
        ts,
    )
    if not m:
        raise ValueError(f"Invalid ISO-8601 timestamp for {flag_name}: {ts}")
    base_str, frac_str, tz_str = m.group(1), m.group(2) or "", m.group(3)
    tz_norm = "+00:00" if tz_str == "Z" else tz_str
    dt = datetime.fromisoformat(f"{base_str}{tz_norm}").astimezone(timezone.utc)
    if frac_str:
        padded9 = (frac_str + "000000000")[:9]
        nanos = int(padded9)
        rounded_micros = (nanos + 500) // 1000
        dt = dt + timedelta(microseconds=rounded_micros)
    return dt.strftime("%Y-%m-%dT%H:%M:%S.%fZ")


METACLASS_TYPES = {
    "http://www.w3.org/2002/07/owl#Class",
    "http://www.w3.org/2000/01/rdf-schema#Class",
    "http://www.w3.org/2002/07/owl#Restriction",
    "http://www.w3.org/2002/07/owl#Ontology",
    "http://www.w3.org/2002/07/owl#ObjectProperty",
    "http://www.w3.org/2002/07/owl#DatatypeProperty",
    "http://www.w3.org/2002/07/owl#AnnotationProperty",
    "http://www.w3.org/2002/07/owl#FunctionalProperty",
    "http://www.w3.org/2002/07/owl#InverseFunctionalProperty",
    "http://www.w3.org/2002/07/owl#TransitiveProperty",
    "http://www.w3.org/2002/07/owl#SymmetricProperty",
    "http://www.w3.org/2002/07/owl#AsymmetricProperty",
    "http://www.w3.org/2002/07/owl#ReflexiveProperty",
    "http://www.w3.org/2002/07/owl#IrreflexiveProperty",
    "http://www.w3.org/2002/07/owl#AllDisjointClasses",
    "http://www.w3.org/2002/07/owl#AllDifferent",
    "http://www.w3.org/1999/02/22-rdf-syntax-ns#Property",
    "http://www.w3.org/2000/01/rdf-schema#Datatype",
}


def _rdf_list_members(data: rdflib.Graph, head: rdflib.term.Node, limit: int = 4096) -> list[rdflib.term.Node]:
    members: list[rdflib.term.Node] = []
    seen: set[rdflib.term.Node] = set()
    cur = head
    while cur and cur != rdflib.RDF.nil and cur not in seen and len(members) < limit:
        seen.add(cur)
        first = next(data.objects(cur, rdflib.RDF.first), None)
        if first is not None and not isinstance(first, rdflib.Literal):
            members.append(first)
        cur = next(data.objects(cur, rdflib.RDF.rest), None)
    return members


def _transitive_closure(edges: dict[rdflib.term.Node, set[rdflib.term.Node]]) -> None:
    changed = True
    while changed:
        changed = False
        for src, targets in list(edges.items()):
            extra: set[rdflib.term.Node] = set()
            for mid in list(targets):
                for dst in edges.get(mid, ()):
                    if dst != src and dst not in targets:
                        extra.add(dst)
            if extra:
                targets.update(extra)
                changed = True


def _is_boolean_true_literal(val: rdflib.term.Node) -> bool:
    if not isinstance(val, rdflib.Literal):
        return False
    if val.toPython() is True:
        return True
    return val.datatype in (None, rdflib.XSD.boolean) and str(val).strip().lower() in ("true", "1")


def _expand_owl_el_schema_subsumptions(data: rdflib.Graph) -> bool:
    """Materializes OWL 2 EL schema subsumptions (joint scm-svf1+2, scm-hv/hv->svf, hasSelf, converse scm-int) omitted from OWL 2 RL."""
    owl = rdflib.OWL
    rdfs = rdflib.RDFS
    owl_thing = owl.Thing
    has_self_prop = rdflib.URIRef(str(owl) + "hasSelf")

    all_exprs: set[rdflib.term.Node] = set()
    super_classes: dict[rdflib.term.Node, set[rdflib.term.Node]] = {}
    super_props: dict[rdflib.term.Node, set[rdflib.term.Node]] = {}
    intersections: list[tuple[rdflib.term.Node, list[rdflib.term.Node]]] = []
    svf_rules: list[tuple[rdflib.term.Node, rdflib.URIRef, rdflib.term.Node, tuple | None]] = []
    avf_rules: list[tuple[rdflib.term.Node, rdflib.URIRef, rdflib.term.Node]] = []
    hv_rules: list[tuple[rdflib.term.Node, rdflib.URIRef, rdflib.term.Node]] = []
    hs_rules: list[tuple[rdflib.term.Node, rdflib.URIRef]] = []

    for cls in data.subjects(rdflib.RDF.type, owl.Class):
        if not isinstance(cls, rdflib.Literal):
            all_exprs.add(cls)
    for cls in data.subjects(rdflib.RDF.type, rdfs.Class):
        if not isinstance(cls, rdflib.Literal):
            all_exprs.add(cls)
    for cls, _, _ in data.triples((None, owl.oneOf, None)):
        if not isinstance(cls, rdflib.Literal):
            all_exprs.add(cls)

    for expr, _, list_head in data.triples((None, owl.intersectionOf, None)):
        if isinstance(expr, rdflib.Literal):
            continue
        members = _rdf_list_members(data, list_head)
        if members:
            all_exprs.add(expr)
            all_exprs.update(members)
            intersections.append((expr, members))
            super_classes.setdefault(expr, set()).update(members)

    for union_pred in (owl.unionOf, owl.disjointUnionOf):
        for expr, _, list_head in data.triples((None, union_pred, None)):
            if isinstance(expr, rdflib.Literal):
                continue
            members = _rdf_list_members(data, list_head)
            if members:
                all_exprs.add(expr)
                all_exprs.update(members)
                for m in members:
                    super_classes.setdefault(m, set()).add(expr)
                    if (m, rdfs.subClassOf, expr) not in data:
                        data.add((m, rdfs.subClassOf, expr))

    for restr, _, on_prop in data.triples((None, owl.onProperty, None)):
        if isinstance(restr, rdflib.Literal) or not isinstance(on_prop, rdflib.URIRef):
            continue
        all_exprs.add(restr)
        prop_is_dt = (on_prop, rdflib.RDF.type, owl.DatatypeProperty) in data
        for filler in data.objects(restr, owl.someValuesFrom):
            if not isinstance(filler, rdflib.Literal):
                dt_ctx = (
                    prop_is_dt
                    or (isinstance(filler, rdflib.URIRef) and _is_datatype_uri(str(filler)))
                    or (filler, owl.onDatatype, None) in data
                    or (filler, owl.datatypeComplementOf, None) in data
                    or (filler, rdflib.RDF.type, rdflib.RDFS.Datatype) in data
                )
                resolved_dt = _resolve_datatype_range(data, filler, set(), dt_ctx)
                if resolved_dt is None and not (isinstance(filler, rdflib.URIRef) and _is_datatype_uri(str(filler))):
                    all_exprs.add(filler)
                svf_rules.append((restr, on_prop, filler, resolved_dt))
        for filler in data.objects(restr, owl.allValuesFrom):
            if not isinstance(filler, rdflib.Literal):
                all_exprs.add(filler)
                avf_rules.append((restr, on_prop, filler))
        for val in data.objects(restr, owl.hasValue):
            hv_rules.append((restr, on_prop, val))
        for val in data.objects(restr, has_self_prop):
            if _is_boolean_true_literal(val):
                hs_rules.append((restr, on_prop))

    for sub_c, _, sup_c in data.triples((None, rdfs.subClassOf, None)):
        if not isinstance(sub_c, rdflib.Literal) and not isinstance(sup_c, rdflib.Literal):
            all_exprs.add(sub_c)
            all_exprs.add(sup_c)
            super_classes.setdefault(sub_c, set()).add(sup_c)
    for left, _, right in data.triples((None, owl.equivalentClass, None)):
        if not isinstance(left, rdflib.Literal) and not isinstance(right, rdflib.Literal):
            all_exprs.add(left)
            all_exprs.add(right)
            super_classes.setdefault(left, set()).add(right)
            super_classes.setdefault(right, set()).add(left)

    domains: dict[rdflib.term.Node, set[rdflib.term.Node]] = {}
    for prop, _, dom in data.triples((None, rdfs.domain, None)):
        if not isinstance(dom, rdflib.Literal):
            all_exprs.add(dom)
            if isinstance(prop, rdflib.URIRef) and not (isinstance(dom, rdflib.URIRef) and _is_datatype_uri(str(dom))):
                domains.setdefault(prop, set()).add(dom)
    for _, _, rng in data.triples((None, rdfs.range, None)):
        if not isinstance(rng, rdflib.Literal) and not str(rng).startswith(str(rdflib.XSD)):
            all_exprs.add(rng)

    for sub_p, _, sup_p in data.triples((None, rdfs.subPropertyOf, None)):
        if isinstance(sub_p, rdflib.URIRef) and isinstance(sup_p, rdflib.URIRef):
            super_props.setdefault(sub_p, set()).add(sup_p)
    for left_p, _, right_p in data.triples((None, owl.equivalentProperty, None)):
        if isinstance(left_p, rdflib.URIRef) and isinstance(right_p, rdflib.URIRef):
            super_props.setdefault(left_p, set()).add(right_p)
            super_props.setdefault(right_p, set()).add(left_p)

    _transitive_closure(super_props)
    _transitive_closure(super_classes)

    def sub_or_eq(closure: dict[rdflib.term.Node, set[rdflib.term.Node]], a: rdflib.term.Node, b: rdflib.term.Node) -> bool:
        return a == b or b in closure.get(a, ())

    added = False
    local_changed = True
    while local_changed:
        local_changed = False
        # OWL 2 Direct Semantics domain propagation: ∃p.D / ∃p.{v} / ∃p.Self ⊑ Domain(q) for all q ⊒ p
        for r1, p1 in (
            [(r, p) for r, p, _, _ in svf_rules]
            + [(r, p) for r, p, _ in hv_rules]
            + [(r, p) for r, p in hs_rules]
        ):
            for sp in ({p1} | super_props.get(p1, set())):
                for dom in domains.get(sp, ()):
                    if dom not in super_classes.setdefault(r1, set()):
                        super_classes[r1].add(dom)
                        local_changed = True
                    if (r1, rdfs.subClassOf, dom) not in data:
                        data.add((r1, rdfs.subClassOf, dom))
                        added = True
        for r1, p1, f1, dt1 in svf_rules:
            for r2, p2, f2, dt2 in svf_rules:
                if r1 == r2 or not sub_or_eq(super_props, p1, p2):
                    continue
                if dt1 is not None and dt2 is not None:
                    filler_subsumed = (
                        not dt2[1]
                        and not dt2[2]
                        and not dt2[3]
                        and not dt2[4]
                        and len(dt2[0]) == 1
                        and any(_is_datatype_subsumed(b, dt2[0][0]) for b in dt1[0])
                    )
                else:
                    filler_subsumed = (
                        dt1 is None
                        and dt2 is None
                        and (f2 == owl_thing or sub_or_eq(super_classes, f1, f2))
                    )
                if filler_subsumed:
                    if r2 not in super_classes.setdefault(r1, set()):
                        super_classes[r1].add(r2)
                        local_changed = True
                    if (r1, rdfs.subClassOf, r2) not in data:
                        data.add((r1, rdfs.subClassOf, r2))
                        added = True
        for r1, p1, f1 in avf_rules:
            for r2, p2, f2 in avf_rules:
                if r1 == r2 or not sub_or_eq(super_props, p2, p1):
                    continue
                if f2 == owl_thing or sub_or_eq(super_classes, f1, f2):
                    if r2 not in super_classes.setdefault(r1, set()):
                        super_classes[r1].add(r2)
                        local_changed = True
                    if (r1, rdfs.subClassOf, r2) not in data:
                        data.add((r1, rdfs.subClassOf, r2))
                        added = True
        for r1, p1 in hs_rules:
            for r2, p2 in hs_rules:
                if r1 == r2 or not sub_or_eq(super_props, p1, p2):
                    continue
                if r2 not in super_classes.setdefault(r1, set()):
                    super_classes[r1].add(r2)
                    local_changed = True
                if (r1, rdfs.subClassOf, r2) not in data:
                    data.add((r1, rdfs.subClassOf, r2))
                    added = True
            for r2, p2, f2, dt2 in svf_rules:
                if dt2 is None and f2 == owl_thing and sub_or_eq(super_props, p1, p2):
                    if r2 not in super_classes.setdefault(r1, set()):
                        super_classes[r1].add(r2)
                        local_changed = True
                    if (r1, rdfs.subClassOf, r2) not in data:
                        data.add((r1, rdfs.subClassOf, r2))
                        added = True
        for r1, p1, v1 in hv_rules:
            for r2, p2, v2 in hv_rules:
                if r1 == r2 or not sub_or_eq(super_props, p1, p2):
                    continue
                same_val = (
                    _literals_same_value(v1, v2)
                    if (isinstance(v1, rdflib.Literal) and isinstance(v2, rdflib.Literal))
                    else (v1 == v2)
                )
                if same_val:
                    if r2 not in super_classes.setdefault(r1, set()):
                        super_classes[r1].add(r2)
                        local_changed = True
                    if (r1, rdfs.subClassOf, r2) not in data:
                        data.add((r1, rdfs.subClassOf, r2))
                        added = True
            if not isinstance(v1, rdflib.Literal):
                for r2, p2, f2, dt2 in svf_rules:
                    if dt2 is not None:
                        continue
                    if not sub_or_eq(super_props, p1, p2):
                        continue
                    if f2 == owl_thing or (v1, rdflib.RDF.type, f2) in data:
                        if r2 not in super_classes.setdefault(r1, set()):
                            super_classes[r1].add(r2)
                            local_changed = True
                        if (r1, rdfs.subClassOf, r2) not in data:
                            data.add((r1, rdfs.subClassOf, r2))
                            added = True
            else:
                for r2, p2, f2, dt2 in svf_rules:
                    if dt2 is None:
                        continue
                    if not sub_or_eq(super_props, p1, p2):
                        continue
                    if _satisfies_resolved_datatype(v1, dt2):
                        if r2 not in super_classes.setdefault(r1, set()):
                            super_classes[r1].add(r2)
                            local_changed = True
                        if (r1, rdfs.subClassOf, r2) not in data:
                            data.add((r1, rdfs.subClassOf, r2))
                            added = True
        for target_cls, members in intersections:
            for cand in all_exprs:
                if cand == target_cls:
                    continue
                if all(m == owl_thing or sub_or_eq(super_classes, cand, m) for m in members):
                    if target_cls not in super_classes.setdefault(cand, set()):
                        super_classes[cand].add(target_cls)
                        local_changed = True
                    if (cand, rdfs.subClassOf, target_cls) not in data:
                        data.add((cand, rdfs.subClassOf, target_cls))
                        added = True
        if local_changed:
            _transitive_closure(super_classes)
    # Materialize deduced named-class subsumptions into data so SHACL shapes over rdfs:subClassOf match Java
    for cand in all_exprs:
        if not isinstance(cand, rdflib.URIRef):
            continue
        for sup in super_classes.get(cand, ()):
            if isinstance(sup, rdflib.URIRef) and (cand, rdfs.subClassOf, sup) not in data:
                data.add((cand, rdfs.subClassOf, sup))
                added = True
    return added


XSD_INTEGER_BOUNDS: dict[str, tuple[int | None, int | None]] = {
    XSD_NS + "integer": (None, None),
    XSD_NS + "long": (-(1 << 63), (1 << 63) - 1),
    XSD_NS + "int": (-(1 << 31), (1 << 31) - 1),
    XSD_NS + "short": (-32768, 32767),
    XSD_NS + "byte": (-128, 127),
    XSD_NS + "nonNegativeInteger": (0, None),
    XSD_NS + "positiveInteger": (1, None),
    XSD_NS + "nonPositiveInteger": (None, 0),
    XSD_NS + "negativeInteger": (None, -1),
    XSD_NS + "unsignedLong": (0, (1 << 64) - 1),
    XSD_NS + "unsignedInt": (0, (1 << 32) - 1),
    XSD_NS + "unsignedShort": (0, 65535),
    XSD_NS + "unsignedByte": (0, 255),
}

XSD_DECIMAL_SUBTYPES: set[str] = set(XSD_INTEGER_BOUNDS.keys()) | {XSD_NS + "decimal"}

XSD_STRING_SUBTYPES: set[str] = {
    XSD_NS + "string",
    XSD_NS + "normalizedString",
    XSD_NS + "token",
    XSD_NS + "language",
    XSD_NS + "Name",
    XSD_NS + "NCName",
    XSD_NS + "NMTOKEN",
}

DIRECT_DATATYPE_SUPERTYPES: dict[str, set[str]] = {
    OWL_RATIONAL: {OWL_REAL},
    XSD_NS + "decimal": {OWL_RATIONAL, OWL_REAL},
    XSD_NS + "integer": {XSD_NS + "decimal"},
    XSD_NS + "long": {XSD_NS + "integer"},
    XSD_NS + "int": {XSD_NS + "long"},
    XSD_NS + "short": {XSD_NS + "int"},
    XSD_NS + "byte": {XSD_NS + "short"},
    XSD_NS + "nonNegativeInteger": {XSD_NS + "integer"},
    XSD_NS + "positiveInteger": {XSD_NS + "nonNegativeInteger"},
    XSD_NS + "unsignedLong": {XSD_NS + "nonNegativeInteger"},
    XSD_NS + "unsignedInt": {XSD_NS + "unsignedLong"},
    XSD_NS + "unsignedShort": {XSD_NS + "unsignedInt"},
    XSD_NS + "unsignedByte": {XSD_NS + "unsignedShort"},
    XSD_NS + "nonPositiveInteger": {XSD_NS + "integer"},
    XSD_NS + "negativeInteger": {XSD_NS + "nonPositiveInteger"},
    XSD_NS + "string": {RDF_PLAIN_LITERAL},
    RDF_LANG_STRING: {RDF_PLAIN_LITERAL},
    XSD_NS + "normalizedString": {XSD_NS + "string"},
    XSD_NS + "token": {XSD_NS + "normalizedString"},
    XSD_NS + "language": {XSD_NS + "token"},
    XSD_NS + "NMTOKEN": {XSD_NS + "token"},
    XSD_NS + "Name": {XSD_NS + "token"},
    XSD_NS + "NCName": {XSD_NS + "Name"},
    XSD_DATE_TIME_STAMP: {XSD_NS + "dateTime"},
    XSD_NS + "yearMonthDuration": {XSD_NS + "duration"},
    XSD_NS + "dayTimeDuration": {XSD_NS + "duration"},
}


def _is_datatype_uri(uri: str | None) -> bool:
    if not uri:
        return False
    return (
        uri.startswith(XSD_NS)
        or uri in (RDF_LANG_STRING, RDF_PLAIN_LITERAL, RDF_XML_LITERAL, RDFS_LITERAL, OWL_REAL, OWL_RATIONAL)
    )


def _is_datatype_subsumed(sub_uri: str | None, sup_uri: str | None) -> bool:
    if not sub_uri or not sup_uri:
        return False
    if sup_uri == RDFS_LITERAL or sub_uri == sup_uri:
        return True
    for parent in DIRECT_DATATYPE_SUPERTYPES.get(sub_uri, ()):
        if _is_datatype_subsumed(parent, sup_uri):
            return True
    return False


def _decode_binary_literal(lex: str, dt_uri: str) -> bytes | None:
    if dt_uri == XSD_HEX_BINARY:
        trimmed = lex.strip()
        if len(trimmed) % 2 != 0:
            return None
        try:
            return bytes.fromhex(trimmed)
        except ValueError:
            return None
    if dt_uri == XSD_BASE64_BINARY:
        compact = re.sub(r"\s+", "", lex)
        if not compact:
            return b""
        try:
            return base64.b64decode(compact, validate=True)
        except (binascii.Error, ValueError):
            return None
    return None


def _literal_datatype_uri(lit: rdflib.Literal) -> str:
    if lit.language:
        return RDF_LANG_STRING
    return str(lit.datatype) if lit.datatype else XSD_STRING


def _integer_fits_range(val: int, range_uri: str) -> bool:
    bounds = XSD_INTEGER_BOUNDS.get(range_uri)
    if bounds is None:
        return False
    lo, hi = bounds
    if lo is not None and val < lo:
        return False
    if hi is not None and val > hi:
        return False
    return True


def _is_terminating_decimal_denominator(den: int) -> bool:
    if den <= 0:
        return False
    while den % 2 == 0:
        den //= 2
    while den % 5 == 0:
        den //= 5
    return den == 1


def _string_fits_subtype(lex: str, target_uri: str) -> bool:
    if target_uri == XSD_NS + "string":
        return True
    if target_uri == XSD_NS + "normalizedString":
        return "\r" not in lex and "\n" not in lex and "\t" not in lex
    if target_uri == XSD_NS + "token":
        return (
            "\r" not in lex
            and "\n" not in lex
            and "\t" not in lex
            and not lex.startswith(" ")
            and not lex.endswith(" ")
            and "  " not in lex
        )
    if target_uri == XSD_NS + "language":
        return bool(XSD_LANG_RE.match(lex))
    if target_uri == XSD_NS + "NCName":
        return bool(XSD_NCNAME_RE.match(lex))
    if target_uri == XSD_NS + "Name":
        return bool(XSD_NAME_RE.match(lex))
    if target_uri == XSD_NS + "NMTOKEN":
        return bool(XSD_NMTOKEN_RE.match(lex))
    return False


def _parse_plain_literal(lit: rdflib.Literal) -> tuple[str, str] | None:
    if isinstance(lit.value, rdflib.Literal):
        text = str(lit.value)
        lang = (lit.value.language or "").lower()
        if lang and not XSD_LANG_RE.match(lang):
            return None
        return (text, lang)
    lex = str(lit)
    at_idx = lex.rfind("@")
    if at_idx < 0:
        return None
    text = lex[:at_idx]
    lang = lex[at_idx + 1 :]
    if not lang:
        return (text, "")
    if lang != lang.lower() or not XSD_LANG_RE.match(lang):
        return None
    return (text, lang)


def _is_literal_in_datatype_range(lit: rdflib.Literal, expected_uri: str) -> bool:
    actual_dt = _literal_datatype_uri(lit)
    lex = str(lit)
    if actual_dt == RDF_PLAIN_LITERAL:
        parts = _parse_plain_literal(lit)
        if parts is None:
            return False
        text, lang = parts
        if expected_uri in (RDFS_LITERAL, RDF_PLAIN_LITERAL):
            return True
        if not lang:
            return expected_uri in XSD_STRING_SUBTYPES and _string_fits_subtype(text, expected_uri)
        return expected_uri == RDF_LANG_STRING
    if actual_dt in XSD_BINARY_DATATYPES:
        if expected_uri in (RDFS_LITERAL, actual_dt):
            return _decode_binary_literal(lex, actual_dt) is not None
        return False
    if expected_uri == RDFS_LITERAL or expected_uri == actual_dt or _is_datatype_subsumed(actual_dt, expected_uri):
        return True
    if actual_dt in XSD_DECIMAL_SUBTYPES and expected_uri in XSD_INTEGER_SUBTYPES_SET:
        try:
            dec = Decimal(lex.strip())
            if dec != dec.to_integral_value():
                return False
            return _integer_fits_range(int(dec), expected_uri)
        except (InvalidOperation, ValueError):
            return False
    if actual_dt == OWL_RATIONAL and (expected_uri == XSD_NS + "decimal" or expected_uri in XSD_INTEGER_SUBTYPES_SET):
        trimmed = lex.strip()
        if not OWL_RATIONAL_RE.match(trimmed):
            return False
        num_s, den_s = trimmed.split("/", 1)
        frac = Fraction(int(num_s.strip()), int(den_s.strip()))
        if expected_uri == XSD_NS + "decimal":
            return _is_terminating_decimal_denominator(frac.denominator)
        return frac.denominator == 1 and _integer_fits_range(frac.numerator, expected_uri)
    if actual_dt in XSD_STRING_SUBTYPES and expected_uri in XSD_STRING_SUBTYPES:
        return _string_fits_subtype(lex, expected_uri)
    if actual_dt == XSD_NS + "dateTime" and expected_uri == XSD_DATE_TIME_STAMP:
        return bool(EXPLICIT_TZ_RE.match(lex.strip()))
    return False


XSD_INTEGER_SUBTYPES_SET: set[str] = set(XSD_INTEGER_BOUNDS.keys())


def _parse_exact_fraction(lit: rdflib.Literal) -> Fraction | None:
    dt = _literal_datatype_uri(lit)
    trimmed = str(lit).strip()
    try:
        if dt == OWL_RATIONAL:
            if not OWL_RATIONAL_RE.match(trimmed):
                return None
            num_s, den_s = trimmed.split("/", 1)
            return Fraction(int(num_s.strip()), int(den_s.strip()))
        if dt in XSD_DECIMAL_SUBTYPES or dt == OWL_REAL:
            return Fraction(Decimal(trimmed))
    except (InvalidOperation, ValueError, ZeroDivisionError):
        return None
    return None


def _normalize_midnight_24(trimmed: str) -> str:
    m = MIDNIGHT_24_RE.match(trimmed)
    if not m:
        return trimmed[:-1] + "Z" if trimmed.endswith("z") else trimmed
    next_day = date.fromisoformat(m.group(1)) + timedelta(days=1)
    tz = m.group(2) or ""
    if tz == "z":
        tz = "Z"
    return f"{next_day.isoformat()}T00:00:00{tz}"


def _parse_ieee_value(raw: str, dt: str) -> tuple[str, float] | None:
    t = raw.strip()
    if t == "NaN":
        return ("NAN", 0.0)
    if t in ("INF", "+INF", "Infinity"):
        return ("INF", 1.0)
    if t in ("-INF", "-Infinity"):
        return ("INF", -1.0)
    try:
        v = float(t)
    except ValueError:
        return None
    if math.isnan(v):
        return ("NAN", 0.0)
    if math.isinf(v):
        return ("INF", 1.0 if v > 0 else -1.0)
    if dt == XSD_NS + "float":
        try:
            v = struct.unpack(">f", struct.pack(">f", v))[0]
        except OverflowError:
            return ("INF", 1.0 if math.copysign(1.0, v) > 0 else -1.0)
        if math.isinf(v):
            return ("INF", 1.0 if v > 0 else -1.0)
    if v == 0.0:
        # W3C OWL 2 Syntax §4.2: +0.0 and -0.0 are distinct in floating-point value-space identity
        return ("ZERO", -1.0 if math.copysign(1.0, v) < 0 else 1.0)
    return ("FIN", v)


def _literals_same_value(a: rdflib.Literal, b: rdflib.Literal) -> bool:
    dt_a = _literal_datatype_uri(a)
    dt_b = _literal_datatype_uri(b)
    lex_a = str(a)
    lex_b = str(b)
    lang_a = a.language or ""
    lang_b = b.language or ""
    if dt_a == RDF_PLAIN_LITERAL:
        parts_a = _parse_plain_literal(a)
        if parts_a is None:
            return False
        lex_a, lang_a = parts_a
        dt_a = RDF_LANG_STRING if lang_a else XSD_STRING
    if dt_b == RDF_PLAIN_LITERAL:
        parts_b = _parse_plain_literal(b)
        if parts_b is None:
            return False
        lex_b, lang_b = parts_b
        dt_b = RDF_LANG_STRING if lang_b else XSD_STRING
    if lang_a or lang_b:
        return bool(lang_a and lang_b and lang_a.lower() == lang_b.lower() and lex_a == lex_b)
    if (dt_a in XSD_DECIMAL_SUBTYPES or dt_a in (OWL_RATIONAL, OWL_REAL)) and (
        dt_b in XSD_DECIMAL_SUBTYPES or dt_b in (OWL_RATIONAL, OWL_REAL)
    ):
        fa = _parse_exact_fraction(a)
        fb = _parse_exact_fraction(b)
        return fa is not None and fb is not None and fa == fb
    if dt_a == dt_b == XSD_NS + "boolean":
        norm = lambda s: s.strip().lower() in ("true", "1")
        return norm(lex_a) == norm(lex_b)
    if dt_a in XSD_STRING_SUBTYPES and dt_b in XSD_STRING_SUBTYPES:
        return lex_a == lex_b
    if dt_a in XSD_BINARY_DATATYPES or dt_b in XSD_BINARY_DATATYPES:
        if dt_a != dt_b:
            return False
        ba = _decode_binary_literal(lex_a, dt_a)
        bb = _decode_binary_literal(lex_b, dt_b)
        return ba is not None and bb is not None and ba == bb
    if dt_a in (XSD_NS + "float", XSD_NS + "double") or dt_b in (XSD_NS + "float", XSD_NS + "double"):
        if dt_a != dt_b:
            return False
        va = _parse_ieee_value(lex_a, dt_a)
        vb = _parse_ieee_value(lex_b, dt_b)
        return va is not None and vb is not None and va == vb
    if dt_a in (XSD_NS + "dateTime", XSD_DATE_TIME_STAMP) and dt_b in (XSD_NS + "dateTime", XSD_DATE_TIME_STAMP):
        sa = _normalize_midnight_24(lex_a.strip())
        sb = _normalize_midnight_24(lex_b.strip())
        tz_a, tz_b = bool(EXPLICIT_TZ_RE.match(sa)), bool(EXPLICIT_TZ_RE.match(sb))
        if tz_a != tz_b:
            return False
        try:
            if tz_a:
                da = datetime.fromisoformat(sa.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
                db = datetime.fromisoformat(sb.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
                return da == db
            return datetime.fromisoformat(sa) == datetime.fromisoformat(sb)
        except ValueError:
            pass
    if dt_a == dt_b == XSD_NS + "date":
        ma, mb = XSD_DATE_RE.match(lex_a.strip()), XSD_DATE_RE.match(lex_b.strip())
        if ma and mb:
            tz_a, tz_b = bool(ma.group(2)), bool(mb.group(2))
            if tz_a != tz_b:
                return False
            cmp = _compare_ordered_literals(a, b)
            return cmp is not None and cmp == 0
    if dt_a == dt_b == XSD_NS + "time":
        la, rb = lex_a.strip(), lex_b.strip()
        tz_a, tz_b = bool(EXPLICIT_TZ_RE.match(la)), bool(EXPLICIT_TZ_RE.match(rb))
        if tz_a != tz_b:
            return False
        cmp = _compare_ordered_literals(a, b)
        return cmp is not None and cmp == 0
    return a == b


def _rdf_node_list(data: rdflib.Graph, head: rdflib.term.Node, limit: int = 4096) -> list[rdflib.term.Node] | None:
    if not isinstance(head, (rdflib.URIRef, rdflib.BNode)):
        return None
    items: list[rdflib.term.Node] = []
    seen: set[rdflib.term.Node] = set()
    cur = head
    while cur != rdflib.RDF.nil:
        if cur in seen or len(items) >= limit or not isinstance(cur, (rdflib.URIRef, rdflib.BNode)):
            return None
        seen.add(cur)
        first = next(data.objects(cur, rdflib.RDF.first), None)
        if first is None:
            return None
        items.append(first)
        cur = next(data.objects(cur, rdflib.RDF.rest), None)
    return items


def _merge_resolved_datatypes(parts: list[tuple]) -> tuple:
    bases: list[str] = []
    facets: list[tuple[str, rdflib.Literal]] = []
    enums: list[list[rdflib.Literal]] = []
    complements: list[tuple] = []
    unions: list[list[tuple]] = []
    for rb, rf, re_, rc, ru in parts:
        for b in rb:
            if b not in bases:
                bases.append(b)
        facets.extend(rf)
        enums.extend(re_)
        complements.extend(rc)
        unions.extend(ru)
    return (bases, facets, enums, complements, unions)


def _resolve_datatype_range(
    data: rdflib.Graph,
    node: rdflib.term.Node,
    visiting: set[rdflib.term.Node],
    dt_ctx: bool,
) -> tuple | None:
    if not isinstance(node, (rdflib.URIRef, rdflib.BNode)) or node in visiting:
        return None
    visiting.add(node)
    owl = rdflib.OWL
    try:
        on_dt = next(data.objects(node, owl.onDatatype), None)
        if on_dt is not None and isinstance(on_dt, (rdflib.URIRef, rdflib.BNode)):
            local_facets: list[tuple[str, rdflib.Literal]] = []
            with_restr = next(data.objects(node, owl.withRestrictions), None)
            if with_restr is not None:
                for fnode in _rdf_list_members(data, with_restr):
                    for _, fpred, fval in data.triples((fnode, None, None)):
                        if fpred != rdflib.RDF.type and isinstance(fval, rdflib.Literal):
                            local_facets.append((str(fpred), fval))
            base = _resolve_datatype_range(data, on_dt, visiting, True)
            if base is None:
                return None
            return (base[0], base[1] + local_facets, base[2], base[3], base[4])

        comp = next(data.objects(node, owl.datatypeComplementOf), None)
        if comp is not None and isinstance(comp, (rdflib.URIRef, rdflib.BNode)):
            inner = _resolve_datatype_range(data, comp, visiting, True)
            if inner is not None:
                return ([], [], [], [inner], [])

        is_dt = dt_ctx or (node, rdflib.RDF.type, rdflib.RDFS.Datatype) in data
        one_of = next(data.objects(node, owl.oneOf), None)
        if one_of is not None:
            items = _rdf_node_list(data, one_of)
            if items is not None:
                if not items and is_dt:
                    return ([], [], [[]], [], [])
                if items and all(isinstance(it, rdflib.Literal) for it in items):
                    return ([], [], [items], [], [])

        inter = next(data.objects(node, owl.intersectionOf), None)
        if inter is not None:
            members = _rdf_list_members(data, inter)
            if members:
                resolved_parts = []
                for m in members:
                    rm = _resolve_datatype_range(data, m, visiting, is_dt)
                    if rm is None:
                        resolved_parts = []
                        break
                    resolved_parts.append(rm)
                if resolved_parts:
                    return _merge_resolved_datatypes(resolved_parts)

        union_obj = next(data.objects(node, owl.unionOf), None)
        if union_obj is not None:
            members = _rdf_list_members(data, union_obj)
            if members:
                resolved_parts = []
                for m in members:
                    rm = _resolve_datatype_range(data, m, visiting, is_dt)
                    if rm is None:
                        resolved_parts = []
                        break
                    resolved_parts.append(rm)
                if resolved_parts:
                    return ([], [], [], [], [resolved_parts])

        equiv_neighbors = list(data.objects(node, owl.equivalentClass)) + list(data.subjects(owl.equivalentClass, node))
        resolved_equivs = []
        for nb in equiv_neighbors:
            rn = _resolve_datatype_range(data, nb, visiting, is_dt)
            if rn is not None:
                resolved_equivs.append(rn)
        if resolved_equivs:
            if isinstance(node, rdflib.URIRef) and _is_datatype_uri(str(node)):
                resolved_equivs.append(([str(node)], [], [], [], []))
            return resolved_equivs[0] if len(resolved_equivs) == 1 else _merge_resolved_datatypes(resolved_equivs)

        if isinstance(node, rdflib.URIRef) and _is_datatype_uri(str(node)):
            return ([str(node)], [], [], [], [])
        return None
    finally:
        visiting.discard(node)


def _compare_ordered_literals(left: rdflib.Literal, right: rdflib.Literal) -> int | None:
    ldt = _literal_datatype_uri(left)
    rdt = _literal_datatype_uri(right)
    num_types = XSD_DECIMAL_SUBTYPES | {OWL_RATIONAL, OWL_REAL, XSD_NS + "float", XSD_NS + "double"}
    if ldt in num_types and rdt in num_types:
        def _num_val(lit: rdflib.Literal, dt: str):
            s = str(lit).strip()
            if dt in (XSD_NS + "float", XSD_NS + "double"):
                if s == "NaN":
                    return None
                if s in ("INF", "+INF", "Infinity"):
                    return (1, Fraction(0))
                if s in ("-INF", "-Infinity"):
                    return (-1, Fraction(0))
                try:
                    v = float(s)
                except ValueError:
                    return None
                if math.isnan(v):
                    return None
                if math.isinf(v):
                    return (1 if v > 0 else -1, Fraction(0))
                if dt == XSD_NS + "float":
                    try:
                        v = struct.unpack(">f", struct.pack(">f", v))[0]
                    except OverflowError:
                        return (1 if math.copysign(1.0, v) > 0 else -1, Fraction(0))
                    if math.isinf(v):
                        return (1 if v > 0 else -1, Fraction(0))
                if v == 0.0:
                    return (0, Fraction(0))
                return (0, Fraction(Decimal(str(v))))
            f = _parse_exact_fraction(lit)
            return None if f is None else (0, f)
        va, vb = _num_val(left, ldt), _num_val(right, rdt)
        if va is None or vb is None:
            return None
        return -1 if va < vb else (1 if va > vb else 0)
    if ldt in (XSD_NS + "dateTime", XSD_DATE_TIME_STAMP) and rdt in (XSD_NS + "dateTime", XSD_DATE_TIME_STAMP):
        sa = _normalize_midnight_24(str(left).strip())
        sb = _normalize_midnight_24(str(right).strip())
        tz_a, tz_b = bool(EXPLICIT_TZ_RE.match(sa)), bool(EXPLICIT_TZ_RE.match(sb))
        try:
            if tz_a and tz_b:
                da = datetime.fromisoformat(sa.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
                db = datetime.fromisoformat(sb.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
                return -1 if da < db else (1 if da > db else 0)
            if not tz_a and not tz_b:
                da, db = datetime.fromisoformat(sa), datetime.fromisoformat(sb)
                return -1 if da < db else (1 if da > db else 0)
            if tz_a:
                li = datetime.fromisoformat(sa.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
                r_earliest = datetime.fromisoformat(f"{sb}+14:00").astimezone(timezone.utc)
                r_latest = datetime.fromisoformat(f"{sb}-14:00").astimezone(timezone.utc)
                if li < r_earliest:
                    return -1
                if li > r_latest:
                    return 1
                return None
            ri = datetime.fromisoformat(sb.replace("Z", "+00:00").replace("z", "+00:00")).astimezone(timezone.utc)
            l_earliest = datetime.fromisoformat(f"{sa}+14:00").astimezone(timezone.utc)
            l_latest = datetime.fromisoformat(f"{sa}-14:00").astimezone(timezone.utc)
            if l_latest < ri:
                return -1
            if l_earliest > ri:
                return 1
            return None
        except ValueError:
            return None
    if ldt == XSD_NS + "date" and rdt == XSD_NS + "date":
        ml, mr = XSD_DATE_RE.match(str(left).strip()), XSD_DATE_RE.match(str(right).strip())
        if not ml or not mr:
            return None
        ld, ltz, rd_, rtz = ml.group(1), ml.group(2), mr.group(1), mr.group(2)
        try:
            if ltz and rtz:
                da = datetime.fromisoformat(f"{ld}T00:00:00{'+00:00' if ltz in ('Z', 'z') else ltz}").astimezone(timezone.utc)
                db = datetime.fromisoformat(f"{rd_}T00:00:00{'+00:00' if rtz in ('Z', 'z') else rtz}").astimezone(timezone.utc)
                return -1 if da < db else (1 if da > db else 0)
            if not ltz and not rtz:
                da, db = date.fromisoformat(ld), date.fromisoformat(rd_)
                return -1 if da < db else (1 if da > db else 0)
            if ltz:
                li = datetime.fromisoformat(f"{ld}T00:00:00{'+00:00' if ltz in ('Z', 'z') else ltz}").astimezone(timezone.utc)
                r_earliest = datetime.fromisoformat(f"{rd_}T00:00:00+14:00").astimezone(timezone.utc)
                r_latest = datetime.fromisoformat(f"{rd_}T00:00:00-14:00").astimezone(timezone.utc)
                if li < r_earliest:
                    return -1
                if li > r_latest:
                    return 1
                return None
            ri = datetime.fromisoformat(f"{rd_}T00:00:00{'+00:00' if rtz in ('Z', 'z') else rtz}").astimezone(timezone.utc)
            l_earliest = datetime.fromisoformat(f"{ld}T00:00:00+14:00").astimezone(timezone.utc)
            l_latest = datetime.fromisoformat(f"{ld}T00:00:00-14:00").astimezone(timezone.utc)
            if l_latest < ri:
                return -1
            if l_earliest > ri:
                return 1
            return None
        except ValueError:
            return None
    if ldt == XSD_NS + "time" and rdt == XSD_NS + "time":
        def _norm_time_str(raw: str) -> str:
            s = raw.strip()
            m24 = XSD_TIME_24_RE.match(s)
            if m24:
                tz = m24.group(1) or ""
                tz_norm = "+00:00" if tz in ("Z", "z") else tz
                return f"00:00:00{tz_norm}"
            if s.endswith(("Z", "z")):
                return s[:-1] + "+00:00"
            return s

        la, rb = _norm_time_str(str(left)), _norm_time_str(str(right))
        tz_a, tz_b = bool(EXPLICIT_TZ_RE.match(la)), bool(EXPLICIT_TZ_RE.match(rb))
        try:
            if tz_a and tz_b:
                da = datetime.fromisoformat(f"2000-01-01T{la}").astimezone(timezone.utc)
                db = datetime.fromisoformat(f"2000-01-01T{rb}").astimezone(timezone.utc)
                return -1 if da < db else (1 if da > db else 0)
            if not tz_a and not tz_b:
                da = datetime.fromisoformat(f"2000-01-01T{la}")
                db = datetime.fromisoformat(f"2000-01-01T{rb}")
                return -1 if da < db else (1 if da > db else 0)
            if tz_a:
                li = datetime.fromisoformat(f"2000-01-01T{la}").astimezone(timezone.utc)
                r_earliest = datetime.fromisoformat(f"2000-01-01T{rb}+14:00").astimezone(timezone.utc)
                r_latest = datetime.fromisoformat(f"2000-01-01T{rb}-14:00").astimezone(timezone.utc)
                if li < r_earliest:
                    return -1
                if li > r_latest:
                    return 1
                return None
            ri = datetime.fromisoformat(f"2000-01-01T{rb}").astimezone(timezone.utc)
            l_earliest = datetime.fromisoformat(f"2000-01-01T{la}+14:00").astimezone(timezone.utc)
            l_latest = datetime.fromisoformat(f"2000-01-01T{la}-14:00").astimezone(timezone.utc)
            if l_latest < ri:
                return -1
            if l_earliest > ri:
                return 1
            return None
        except ValueError:
            return None
    return None


def _satisfies_facet_restriction(lit: rdflib.Literal, facet_uri: str, facet_val: rdflib.Literal) -> bool:
    lex = str(lit)
    flex = str(facet_val)
    if facet_uri in (XSD_NS + "minLength", XSD_NS + "maxLength", XSD_NS + "length"):
        try:
            bound = int(flex.strip())
        except ValueError:
            return False
        dt = _literal_datatype_uri(lit)
        if dt == RDF_PLAIN_LITERAL:
            parts = _parse_plain_literal(lit)
            if parts is None:
                return False
            actual_len = len(parts[0])
        elif dt in XSD_BINARY_DATATYPES:
            decoded = _decode_binary_literal(lex, dt)
            if decoded is None:
                return False
            actual_len = len(decoded)
        else:
            actual_len = len(lex)
        if facet_uri == XSD_NS + "minLength":
            return actual_len >= bound
        if facet_uri == XSD_NS + "maxLength":
            return actual_len <= bound
        return actual_len == bound
    if facet_uri == XSD_NS + "pattern":
        target = lex
        if _literal_datatype_uri(lit) == RDF_PLAIN_LITERAL:
            parts = _parse_plain_literal(lit)
            if parts is None:
                return False
            target = parts[0]
        try:
            return re.fullmatch(flex, target) is not None
        except re.error:
            return False
    if facet_uri == RDF_LANG_RANGE:
        rng = flex.strip()
        if not rng:
            return False
        lang = (lit.language or "").strip()
        if not lang and _literal_datatype_uri(lit) == RDF_PLAIN_LITERAL:
            parts = _parse_plain_literal(lit)
            if parts is None:
                return False
            lang = parts[1]
        if not lang:
            return False
        if rng == "*":
            return True
        nl, nr = lang.lower(), rng.lower()
        return nl == nr or nl.startswith(nr + "-")
    if facet_uri in (XSD_NS + "minInclusive", XSD_NS + "maxInclusive", XSD_NS + "minExclusive", XSD_NS + "maxExclusive"):
        cmp = _compare_ordered_literals(lit, facet_val)
        if cmp is None:
            return False
        if facet_uri == XSD_NS + "minInclusive":
            return cmp >= 0
        if facet_uri == XSD_NS + "maxInclusive":
            return cmp <= 0
        if facet_uri == XSD_NS + "minExclusive":
            return cmp > 0
        return cmp < 0
    return True


def _satisfies_resolved_datatype(
    lit: rdflib.Literal,
    resolved: tuple,
) -> bool:
    bases, facets, enums, complements, unions = resolved
    for base_uri in bases:
        if not _is_literal_in_datatype_range(lit, base_uri):
            return False
    for f_uri, f_val in facets:
        if not _satisfies_facet_restriction(lit, f_uri, f_val):
            return False
    for allowed in enums:
        if not any(_literals_same_value(lit, opt) for opt in allowed):
            return False
    for excluded in complements:
        if _satisfies_resolved_datatype(lit, excluded):
            return False
    for union_branches in unions:
        if not any(_satisfies_resolved_datatype(lit, branch) for branch in union_branches):
            return False
    return True


def _expand_owl_el_datatype_restrictions(data: rdflib.Graph) -> bool:
    """Materializes OWL 2 EL DataSomeValuesFrom (including faceted owl:onDatatype) & cross-datatype DataHasValue."""
    owl = rdflib.OWL
    svf_dt_rules: list[tuple[rdflib.term.Node, rdflib.URIRef, tuple]] = []
    hv_lit_rules: list[tuple[rdflib.term.Node, rdflib.URIRef, rdflib.Literal]] = []
    for restr, _, on_prop in data.triples((None, owl.onProperty, None)):
        if isinstance(restr, rdflib.Literal) or not isinstance(on_prop, rdflib.URIRef):
            continue
        prop_is_dt = (on_prop, rdflib.RDF.type, owl.DatatypeProperty) in data
        for filler in data.objects(restr, owl.someValuesFrom):
            if isinstance(filler, (rdflib.URIRef, rdflib.BNode)):
                dt_ctx = (
                    prop_is_dt
                    or (isinstance(filler, rdflib.URIRef) and _is_datatype_uri(str(filler)))
                    or (filler, owl.onDatatype, None) in data
                    or (filler, owl.datatypeComplementOf, None) in data
                    or (filler, rdflib.RDF.type, rdflib.RDFS.Datatype) in data
                )
                resolved = _resolve_datatype_range(data, filler, set(), dt_ctx)
                if resolved is not None:
                    svf_dt_rules.append((restr, on_prop, resolved))
        for val in data.objects(restr, owl.hasValue):
            if isinstance(val, rdflib.Literal):
                hv_lit_rules.append((restr, on_prop, val))
    if not svf_dt_rules and not hv_lit_rules:
        return False

    added = False
    for restr, prop, resolved_dt in svf_dt_rules:
        for subj, _, obj in list(data.triples((None, prop, None))):
            if not isinstance(subj, rdflib.Literal) and isinstance(obj, rdflib.Literal):
                if _satisfies_resolved_datatype(obj, resolved_dt):
                    if (subj, rdflib.RDF.type, restr) not in data:
                        data.add((subj, rdflib.RDF.type, restr))
                        added = True
    for restr, prop, target_lit in hv_lit_rules:
        for subj, _, obj in list(data.triples((None, prop, None))):
            if not isinstance(subj, rdflib.Literal) and isinstance(obj, rdflib.Literal):
                if _literals_same_value(obj, target_lit):
                    if (subj, rdflib.RDF.type, restr) not in data:
                        data.add((subj, rdflib.RDF.type, restr))
                        added = True
    return added


def _expand_owl_el_has_self(data: rdflib.Graph) -> bool:
    """Materializes W3C OWL 2 EL ObjectHasSelf (owl:hasSelf true): x in Exists P.Self <=> (x, P, x)."""
    owl = rdflib.OWL
    has_self_prop = rdflib.URIRef(str(owl) + "hasSelf")
    rules: list[tuple[rdflib.term.Node, rdflib.URIRef]] = []
    for restr, _, val in data.triples((None, has_self_prop, None)):
        if isinstance(restr, rdflib.Literal) or not isinstance(val, rdflib.Literal):
            continue
        if str(val).strip().lower() not in ("true", "1"):
            continue
        for on_prop in data.objects(restr, owl.onProperty):
            if isinstance(on_prop, rdflib.URIRef):
                rules.append((restr, on_prop))
    if not rules:
        return False

    added = False
    for restr, prop in rules:
        for subj in list(data.subjects(rdflib.RDF.type, restr)):
            if not isinstance(subj, rdflib.Literal) and (subj, prop, subj) not in data:
                data.add((subj, prop, subj))
                added = True
        for subj, _, obj in list(data.triples((None, prop, None))):
            if not isinstance(subj, rdflib.Literal) and subj == obj and (subj, rdflib.RDF.type, restr) not in data:
                data.add((subj, rdflib.RDF.type, restr))
                added = True
    return added


def _expand_owl_el_reflexive_properties(data: rdflib.Graph) -> bool:
    """Materializes OWL 2 EL owl:ReflexiveProperty over ABox individuals (excluded from W3C OWL 2 RL table)."""
    owl_ns = "http://www.w3.org/2002/07/owl#"
    rdf_ns = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    rdfs_ns = "http://www.w3.org/2000/01/rdf-schema#"
    shacl_ns = "http://www.w3.org/ns/shacl#"
    reflexive_type = rdflib.URIRef(owl_ns + "ReflexiveProperty")
    named_ind = rdflib.URIRef(owl_ns + "NamedIndividual")
    owl_thing = rdflib.URIRef(owl_ns + "Thing")

    reflexive_props = [s for s in data.subjects(rdflib.RDF.type, reflexive_type) if isinstance(s, rdflib.URIRef)]
    if not reflexive_props:
        return False

    individuals: set[rdflib.term.Node] = set()
    metaclass_nodes: set[rdflib.term.Node] = set()
    annotation_props: set[rdflib.URIRef] = set()
    ann_prop_type = rdflib.URIRef(owl_ns + "AnnotationProperty")
    npa_type = rdflib.URIRef(owl_ns + "NegativePropertyAssertion")
    source_ind_prop = rdflib.URIRef(owl_ns + "sourceIndividual")
    target_ind_prop = rdflib.URIRef(owl_ns + "targetIndividual")

    for subj, _, obj in data.triples((None, rdflib.RDF.type, None)):
        if isinstance(subj, rdflib.Literal) or isinstance(obj, rdflib.Literal):
            continue
        if obj == ann_prop_type and isinstance(subj, rdflib.URIRef):
            annotation_props.add(subj)
        if obj == named_ind:
            individuals.add(subj)
            continue
        if isinstance(obj, rdflib.URIRef):
            t_uri = str(obj)
            if (
                t_uri in METACLASS_TYPES
                or t_uri.startswith(shacl_ns)
                or t_uri.startswith(rdf_ns)
                or t_uri.startswith(rdfs_ns)
                or (t_uri.startswith(owl_ns) and obj != owl_thing)
            ):
                metaclass_nodes.add(subj)
                continue
        individuals.add(subj)

    npa_nodes: set[rdflib.term.Node] = set(data.subjects(rdflib.RDF.type, npa_type)) | set(
        data.subjects(source_ind_prop, None)
    )
    for npa in npa_nodes:
        for src in data.objects(npa, source_ind_prop):
            if not isinstance(src, rdflib.Literal):
                individuals.add(src)
        for tgt in data.objects(npa, target_ind_prop):
            if not isinstance(tgt, rdflib.Literal):
                individuals.add(tgt)

    def _is_excluded_untyped_individual(node: rdflib.term.Node) -> bool:
        if isinstance(node, rdflib.Literal) or node in metaclass_nodes:
            return True
        if isinstance(node, rdflib.URIRef):
            u = str(node)
            return (
                u.startswith(rdf_ns)
                or u.startswith(rdfs_ns)
                or u.startswith(owl_ns)
                or u.startswith(XSD_NS)
                or u.startswith(shacl_ns)
            )
        return False

    for subj, pred, obj in data:
        if not isinstance(pred, rdflib.URIRef):
            continue
        p_uri = str(pred)
        identity_assertion = pred in (rdflib.OWL.sameAs, rdflib.OWL.differentFrom)
        if not identity_assertion and (
            p_uri.startswith(rdf_ns)
            or p_uri.startswith(rdfs_ns)
            or p_uri.startswith(owl_ns)
            or p_uri.startswith(XSD_NS)
            or p_uri.startswith(shacl_ns)
            or pred in annotation_props
        ):
            continue
        if not _is_excluded_untyped_individual(subj):
            individuals.add(subj)
        if not isinstance(obj, rdflib.Literal) and not _is_excluded_untyped_individual(obj):
            individuals.add(obj)

    added = False
    for rp in reflexive_props:
        for ind in individuals:
            triple = (ind, rp, ind)
            if triple not in data:
                data.add(triple)
                added = True
    return added


def reconstruct_state_at(timeline: rdflib.Graph, as_of: str, valid_at: str) -> list[dict]:
    """Reconstruct point-in-time active ABox facts strictly via parameterized W3C SPARQL 1.1 over timeline.ttl."""
    norm_as_of = _normalize_iso_micros(as_of, "--as-of")
    norm_valid_at = _normalize_iso_micros(valid_at, "--valid-at")
    bindings = {
        "asOf": rdflib.Literal(norm_as_of, datatype=rdflib.XSD.dateTime),
        "validAt": rdflib.Literal(norm_valid_at, datatype=rdflib.XSD.dateTime),
    }
    return [canonical_fact_from_node(row.s, row.p, row.o) for row in timeline.query(STATE_AT_SPARQL, initBindings=bindings)]


def _validate_shacl_rdf_list(
    graph: rdflib.Graph, head, min_len: int, context: str, path_list: bool = False
) -> tuple[list | None, str | None]:
    sh = rdflib.Namespace("http://www.w3.org/ns/shacl#")
    complex_path_preds = (
        sh.alternativePath,
        sh.inversePath,
        sh.zeroOrMorePath,
        sh.oneOrMorePath,
        sh.zeroOrOnePath,
    )
    items = []
    seen = set()
    curr = head
    while curr != rdflib.RDF.nil:
        if curr in seen:
            return None, f"{context}: cyclic rdf:List detected"
        seen.add(curr)
        if not isinstance(curr, (rdflib.URIRef, rdflib.BNode)):
            return None, f"{context}: expected rdf:List node"
        if path_list:
            if isinstance(curr, rdflib.URIRef):
                return None, f"{context}: path rdf:List nodes must be blank nodes, not IRIs"
            for cpred in complex_path_preds:
                if any(graph.objects(curr, cpred)):
                    return None, f"{context}: rdf:List cell cannot carry SHACL path constructor {cpred}"
        firsts = list(graph.objects(curr, rdflib.RDF.first))
        rests = list(graph.objects(curr, rdflib.RDF.rest))
        if len(firsts) != 1 or len(rests) != 1:
            return None, f"{context}: malformed rdf:List (expected 1 rdf:first and 1 rdf:rest)"
        items.append(firsts[0])
        curr = rests[0]
    if len(items) < min_len:
        return None, f"{context}: rdf:List requires at least {min_len} element(s), found {len(items)}"
    return items, None


def _validate_shacl_path_node(
    graph: rdflib.Graph, node, ancestors: set, errors: list[str], inspected: set | None = None
) -> None:
    if node in ancestors:
        errors.append("SHACL path contains a cycle")
        return
    sh = rdflib.Namespace("http://www.w3.org/ns/shacl#")
    complex_preds = (
        sh.alternativePath,
        sh.inversePath,
        sh.zeroOrMorePath,
        sh.oneOrMorePath,
        sh.zeroOrOnePath,
    )
    if isinstance(node, rdflib.URIRef):
        if node == rdflib.RDF.nil:
            errors.append("SHACL sequence path cannot be empty (rdf:nil)")
            return
        has_complex = (
            any(graph.objects(node, rdflib.RDF.first))
            or any(graph.objects(node, rdflib.RDF.rest))
            or any(any(graph.objects(node, p)) for p in complex_preds)
        )
        if has_complex:
            if inspected is not None:
                inspected.add(node)
            errors.append("SHACL complex property paths must be blank nodes, not IRIs")
        return
    if not isinstance(node, rdflib.BNode):
        errors.append("SHACL path node must be an IRI or blank node")
        return
    if inspected is not None:
        inspected.add(node)
    next_anc = ancestors | {node}
    constructor_count = 0
    if any(graph.objects(node, rdflib.RDF.first)) or any(graph.objects(node, rdflib.RDF.rest)):
        constructor_count += 1
        items, err = _validate_shacl_rdf_list(graph, node, 2, "sh:path sequence", path_list=True)
        if err:
            errors.append(err)
        else:
            for item in items:
                _validate_shacl_path_node(graph, item, next_anc, errors, inspected)
    for alt in graph.objects(node, sh.alternativePath):
        constructor_count += 1
        items, err = _validate_shacl_rdf_list(graph, alt, 2, "sh:alternativePath", path_list=True)
        if err:
            errors.append(err)
        else:
            for item in items:
                _validate_shacl_path_node(graph, item, next_anc, errors, inspected)
    for pred in (sh.inversePath, sh.zeroOrMorePath, sh.oneOrMorePath, sh.zeroOrOnePath):
        for target in graph.objects(node, pred):
            constructor_count += 1
            _validate_shacl_path_node(graph, target, next_anc, errors, inspected)
    if constructor_count != 1:
        errors.append(f"SHACL blank-node path must define exactly 1 path constructor, found {constructor_count}")


def _validate_shacl_rdf_list_syntax(shapes: rdflib.Graph) -> list[str]:
    sh = rdflib.Namespace("http://www.w3.org/ns/shacl#")
    errors: list[str] = []
    inspected: set = set()
    for _, _, obj in shapes.triples((None, sh.path, None)):
        _validate_shacl_path_node(shapes, obj, set(), errors, inspected)
    for pred in (sh.alternativePath, sh.inversePath, sh.zeroOrMorePath, sh.oneOrMorePath, sh.zeroOrOnePath):
        for subj in set(shapes.subjects(pred, None)):
            if subj in inspected:
                continue
            _validate_shacl_path_node(shapes, subj, set(), errors, inspected)
    for pred_name, pred in (("sh:or", sh["or"]), ("sh:and", sh["and"]), ("sh:xone", sh.xone)):
        for _, _, obj in shapes.triples((None, pred, None)):
            items, err = _validate_shacl_rdf_list(shapes, obj, 1, pred_name)
            if err:
                errors.append(err)
            elif any(not isinstance(it, (rdflib.URIRef, rdflib.BNode)) for it in items):
                errors.append(f"{pred_name}: list members must be shape resources")
    for _, _, obj in shapes.triples((None, sh["in"], None)):
        _, err = _validate_shacl_rdf_list(shapes, obj, 0, "sh:in")
        if err:
            errors.append(err)
    for _, _, obj in shapes.triples((None, sh.languageIn, None)):
        items, err = _validate_shacl_rdf_list(shapes, obj, 0, "sh:languageIn")
        if err:
            errors.append(err)
        elif any(
            not isinstance(it, rdflib.Literal)
            or bool(it.language)
            or (it.datatype not in (None, rdflib.XSD.string))
            for it in items
        ):
            errors.append("sh:languageIn: list members must be plain xsd:string literals without language tags")
    for _, _, obj in shapes.triples((None, sh.ignoredProperties, None)):
        items, err = _validate_shacl_rdf_list(shapes, obj, 0, "sh:ignoredProperties")
        if err:
            errors.append(err)
        elif any(not isinstance(it, rdflib.URIRef) for it in items):
            errors.append("sh:ignoredProperties: list members must be IRIs")
    return sorted(set(errors))


def _parse_xsd_datetime_stamp(lex: str) -> datetime:
    trimmed = _normalize_midnight_24(str(lex).strip())
    if not EXPLICIT_TZ_RE.match(trimmed):
        raise ValueError(f"xsd:dateTimeStamp requires explicit timezone: {lex}")
    if trimmed.endswith(("Z", "z")):
        trimmed = trimmed[:-1] + "+00:00"
    dt = datetime.fromisoformat(trimmed)
    if dt.tzinfo is None:
        raise ValueError(f"xsd:dateTimeStamp requires explicit timezone: {lex}")
    return dt


def _format_xsd_datetime_stamp(dt: datetime) -> str:
    return dt.isoformat().replace("+00:00", "Z")


def _rebind_xsd_datetime_stamp_graph(graph: rdflib.Graph) -> rdflib.Graph:
    dts_uri = rdflib.URIRef(XSD_DATE_TIME_STAMP)
    needs_rebuild = any(
        isinstance(o, rdflib.Literal) and o.datatype == dts_uri and o.value is None
        for _, _, o in graph
    )
    if not needs_rebuild:
        return graph
    rebuilt = rdflib.Graph()
    for pfx, ns in graph.namespaces():
        rebuilt.bind(pfx, ns)
    for s, p, o in graph:
        if isinstance(o, rdflib.Literal) and o.datatype == dts_uri and o.value is None:
            try:
                o = rdflib.Literal(str(o), datatype=dts_uri, normalize=False)
            except ValueError:
                pass
        rebuilt.add((s, p, o))
    return rebuilt


_PYSHACL_SPARQL_ORDERING_PATCHED = False


def _is_ieee_nan_literal(lit: rdflib.Literal) -> bool:
    dt = _literal_datatype_uri(lit)
    if dt not in (XSD_NS + "float", XSD_NS + "double"):
        return False
    parsed = _parse_ieee_value(str(lit), dt)
    return parsed is None or parsed[0] == "NAN"


def _patch_pyshacl_sparql_ordering() -> None:
    """Aligns pyshacl value-range and property-pair comparisons with W3C SHACL Core §4.4/§4.5 & SPARQL 1.1 §17.3."""
    global _PYSHACL_SPARQL_ORDERING_PATCHED
    if _PYSHACL_SPARQL_ORDERING_PATCHED:
        return
    from pyshacl.constraints.core import property_pair_constraints as _ppc_mod
    from pyshacl.constraints.core import value_range_constraints as _vrc_mod
    from pyshacl.rdfutil import compare as _cmp_mod

    _orig_compare_literal = _cmp_mod.compare_literal
    num_types = XSD_DECIMAL_SUBTYPES | {OWL_RATIONAL, OWL_REAL, XSD_NS + "float", XSD_NS + "double"}
    temporal_types = {XSD_NS + "dateTime", XSD_DATE_TIME_STAMP, XSD_NS + "date", XSD_NS + "time"}
    duration_types = {XSD_NS + "duration", XSD_NS + "dayTimeDuration", XSD_NS + "yearMonthDuration"}

    def _sparql_compare_literal(l1, l2):
        if not (isinstance(l1, rdflib.Literal) and isinstance(l2, rdflib.Literal)):
            raise TypeError("SPARQL 1.1 ordering requires literals")
        if _is_ieee_nan_literal(l1) or _is_ieee_nan_literal(l2):
            raise TypeError("IEEE-754 NaN is unordered in SPARQL 1.1")
        if l1.language or l2.language:
            raise TypeError("Language-tagged literals are unordered in SPARQL 1.1")
        dt1 = _literal_datatype_uri(l1)
        dt2 = _literal_datatype_uri(l2)
        if dt1 == RDF_LANG_STRING or dt2 == RDF_LANG_STRING:
            raise TypeError("rdf:langString literals are unordered in SPARQL 1.1")
        if dt1 == XSD_NS + "anyURI" or dt2 == XSD_NS + "anyURI":
            raise TypeError("xsd:anyURI literals are unordered in SPARQL 1.1")
        if dt1 in num_types and dt2 in num_types:
            cmp = _compare_ordered_literals(l1, l2)
            if cmp is None:
                raise TypeError("Numeric literals are incomparable")
            return cmp
        if dt1 in num_types or dt2 in num_types:
            raise TypeError("Numeric and non-numeric literals are incomparable")
        if dt1 in temporal_types or dt2 in temporal_types:
            cmp = _compare_ordered_literals(l1, l2)
            if cmp is None:
                raise TypeError("Temporal literals are incomparable")
            return cmp
        if dt1 == XSD_NS + "boolean" and dt2 == XSD_NS + "boolean":
            def _parse_bool(lit: rdflib.Literal) -> bool:
                s = str(lit).strip()
                if s in ("true", "1"):
                    return True
                if s in ("false", "0"):
                    return False
                raise TypeError(f"Invalid xsd:boolean literal: {lit}")

            b1, b2 = _parse_bool(l1), _parse_bool(l2)
            return -1 if b1 < b2 else (1 if b1 > b2 else 0)
        if dt1 in XSD_STRING_SUBTYPES and dt2 in XSD_STRING_SUBTYPES:
            s1, s2 = str(l1), str(l2)
            return -1 if s1 < s2 else (1 if s1 > s2 else 0)
        if dt1 == dt2 and dt1 in duration_types:
            return _orig_compare_literal(l1, l2)
        raise TypeError(f"Incomparable SPARQL 1.1 literal datatypes: {dt1} vs {dt2}")

    def _make_pair_comparator(allow_equal: bool):
        def _compare_pair(self, value_node_set, compare_values, datagraph, f):
            non_conformant = False
            reports = []
            for value_node in iter(value_node_set):
                orig_value_node = value_node
                for compare_value in compare_values:
                    ok = False
                    if isinstance(value_node, rdflib.Literal) and isinstance(compare_value, rdflib.Literal):
                        try:
                            cmp = _sparql_compare_literal(value_node, compare_value)
                            ok = (cmp <= 0) if allow_equal else (cmp < 0)
                        except (TypeError, NotImplementedError):
                            ok = False
                    if not ok:
                        non_conformant = True
                        reports.append(self.make_v_result(datagraph, f, value_node=orig_value_node))
            return non_conformant, reports

        return _compare_pair

    _cmp_mod.compare_literal = _sparql_compare_literal
    _vrc_mod.compare_literal = _sparql_compare_literal
    _ppc_mod.LessThanConstraintComponent._compare_lt = _make_pair_comparator(False)
    _ppc_mod.LessThanOrEqualsConstraintComponent._compare_ltoe = _make_pair_comparator(True)
    _PYSHACL_SPARQL_ORDERING_PATCHED = True


def verify(
    package_dir: Path,
    schema_path: Path,
    as_of: str | None = None,
    valid_at: str | None = None,
    expected_state_path: Path | None = None,
) -> dict:
    rdflib.NORMALIZE_LITERALS = False
    manifest_path = package_dir / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    schema = json.loads(schema_path.read_text(encoding="utf-8"))
    schema_errors = sorted(
        error.message for error in Draft202012Validator(schema, format_checker=MANIFEST_FORMAT_CHECKER).iter_errors(manifest)
    )

    integrity = {}
    for relative, expected in sorted(manifest["integrity"].items()):
        actual = sha256(package_dir / relative)
        integrity[relative] = {"expected": expected, "actual": actual, "matches": expected == actual}

    ontology = rdflib.Graph().parse(package_dir / manifest["entrypoints"]["ontology"], format="turtle")
    shapes = (
        rdflib.Graph().parse(package_dir / manifest["entrypoints"]["shapes"], format="turtle")
        if manifest["entrypoints"].get("shapes")
        else rdflib.Graph()
    )
    examples = (
        rdflib.Graph().parse(package_dir / manifest["entrypoints"]["examples"], format="json-ld")
        if manifest["entrypoints"].get("examples")
        else rdflib.Graph()
    )
    provenance = (
        rdflib.Graph().parse(package_dir / manifest["entrypoints"]["provenance"], format="turtle")
        if manifest["entrypoints"].get("provenance")
        else rdflib.Graph()
    )
    timeline = (
        rdflib.Graph().parse(package_dir / manifest["entrypoints"]["timeline"], format="turtle")
        if manifest["entrypoints"].get("timeline")
        else rdflib.Graph()
    )
    timeline_facts = list(
        timeline.query(
            """
            PREFIX ontogate: <https://w3id.org/ontogate-workbench/ns/bitemporal#>
            PREFIX time: <http://www.w3.org/2006/time#>
            SELECT ?fact ?begin WHERE {
              ?fact a ontogate:BiTemporalFact ;
                    time:hasTime/time:hasBeginning/time:inXSDDateTimeStamp ?begin .
            }
            """
        )
    )

    state_roundtrip = None
    roundtrip_valid = True
    if as_of and valid_at:
        reconstructed = reconstruct_state_at(timeline, as_of, valid_at)
        state_roundtrip = {
            "asOf": as_of,
            "validAt": valid_at,
            "reconstructedFactCount": len(reconstructed),
        }
        if expected_state_path:
            expected_payload = json.loads(expected_state_path.read_text(encoding="utf-8"))
            expected_rows = expected_payload.get("facts", expected_payload) if isinstance(expected_payload, dict) else expected_payload
            expected_canonical = sorted(
                (canonical_fact_from_api(item) for item in expected_rows),
                key=lambda x: json.dumps(x, sort_keys=True),
            )
            reconstructed_canonical = sorted(
                reconstructed,
                key=lambda x: json.dumps(x, sort_keys=True),
            )
            matches = expected_canonical == reconstructed_canonical
            roundtrip_valid = matches
            state_roundtrip["expectedFactCount"] = len(expected_canonical)
            state_roundtrip["semanticEquivalence"] = matches
            if not matches:
                state_roundtrip["reconstructedSample"] = reconstructed_canonical[:5]
                state_roundtrip["expectedSample"] = expected_canonical[:5]

    data = ontology + examples
    asserted = len(data)
    DeductiveClosure(OWLRL_Semantics).expand(data)
    for _ in range(16):
        changed_refl = _expand_owl_el_reflexive_properties(data)
        changed_self = _expand_owl_el_has_self(data)
        changed_dt = _expand_owl_el_datatype_restrictions(data)
        changed_schema = _expand_owl_el_schema_subsumptions(data)
        if not (changed_refl or changed_self or changed_dt or changed_schema):
            break
        DeductiveClosure(OWLRL_Semantics).expand(data)
    # owlrl.OWLRL_Semantics clobbers rdflib's xsd:dateTimeStamp parser to return None, crashing pyshacl
    # sh:lessThan / sh:lessThanOrEquals comparisons; rebind xsd:dateTimeStamp and rebuild affected graphs.
    rdflib.term.bind(
        rdflib.URIRef(XSD_DATE_TIME_STAMP),
        datetime,
        constructor=_parse_xsd_datetime_stamp,
        lexicalizer=_format_xsd_datetime_stamp,
        datatype_specific=True,
    )
    data = _rebind_xsd_datetime_stamp_graph(data)
    shapes = _rebind_xsd_datetime_stamp_graph(shapes)
    ontology = _rebind_xsd_datetime_stamp_graph(ontology)
    shacl_syntax_errors = _validate_shacl_rdf_list_syntax(shapes)
    shacl_error = None
    if shacl_syntax_errors:
        conforms = False
        report_graph = rdflib.Graph()
        shacl_error = "; ".join(shacl_syntax_errors)
        report_text = f"SHACL shape syntax violation: {shacl_error}"
    else:
        try:
            _patch_pyshacl_sparql_ordering()
            # data already merges ontology + examples and applies OWL-RL/EL closure above;
            # passing ont_graph=None avoids pyshacl inoculate() re-cloning literals under NORMALIZE_LITERALS=True.
            conforms, report_graph, report_text = validate(
                data_graph=data,
                shacl_graph=shapes,
                ont_graph=None,
                inference="none",
                abort_on_first=False,
                allow_infos=True,
                allow_warnings=True,
            )
        except Exception as exc:
            conforms = False
            report_graph = rdflib.Graph()
            shacl_error = f"{type(exc).__name__}: {exc}"
            report_text = shacl_error
        finally:
            rdflib.NORMALIZE_LITERALS = False
    shacl_result = {
        "conforms": bool(conforms),
        "reportTriples": len(report_graph),
        "summary": report_text.splitlines()[0] if report_text else "",
    }
    if shacl_error:
        shacl_result["error"] = shacl_error
    return {
        "package": f'{manifest["id"]}@{manifest["version"]}',
        "tools": {
            "python": platform.python_version(),
            "rdflib": rdflib.__version__,
            "owlrl": getattr(owlrl, "__version__", "unknown"),
            "pyshacl": pyshacl.__version__,
        },
        "schemaValid": not schema_errors,
        "schemaErrors": schema_errors,
        "integrityValid": all(item["matches"] for item in integrity.values()),
        "integrity": integrity,
        "rdfLoad": {
            "ontologyTriples": len(ontology),
            "exampleTriples": len(examples),
            "provenanceTriples": len(provenance),
            "timelineTriples": len(timeline),
            "biTemporalFacts": len(timeline_facts),
            "assertedDataTriples": asserted,
            "owlRlExpandedTriples": len(data),
        },
        "biTemporalRoundTrip": state_roundtrip,
        "shacl": shacl_result,
        "manifestSha256": sha256(manifest_path),
        "valid": (
            not schema_errors
            and all(item["matches"] for item in integrity.values())
            and bool(conforms)
            and roundtrip_valid
        ),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Verify W3C Ontology Package portability and bi-temporal SPARQL 1.1 round-trip.")
    parser.add_argument("package_dir", type=Path, help="Path to extracted ontology package directory")
    parser.add_argument("schema_path", type=Path, help="Path to ontology-package.schema.json")
    parser.add_argument("--as-of", dest="as_of", default=None, help="ISO-8601 transaction time for SPARQL 1.1 state-at reconstruction")
    parser.add_argument("--valid-at", dest="valid_at", default=None, help="ISO-8601 domain validity time for SPARQL 1.1 state-at reconstruction")
    parser.add_argument("--expected-state-json", dest="expected_state", type=Path, default=None, help="JSON output from OntoGate /abox/state-at for semantic round-trip equivalence check")
    args = parser.parse_args()
    result = verify(
        args.package_dir.resolve(),
        args.schema_path.resolve(),
        as_of=args.as_of,
        valid_at=args.valid_at,
        expected_state_path=args.expected_state.resolve() if args.expected_state else None,
    )
    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
    raise SystemExit(0 if result["valid"] else 1)


if __name__ == "__main__":
    main()
