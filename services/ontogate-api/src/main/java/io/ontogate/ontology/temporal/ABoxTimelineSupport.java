// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.rdf.model.StmtIterator;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.temporal.ABoxTimelineService.CharacteristicOverlap;
import io.ontogate.ontology.temporal.ABoxTimelineService.EntityRewrite;
import io.ontogate.ontology.temporal.ABoxTimelineService.RetractedFact;

/**
 * Pure value-space comparison, interval overlap, entity-rewrite composition, characteristic overlap
 * verification, and W3C Turtle serialization helpers for {@link ABoxTimelineService}.
 */
final class ABoxTimelineSupport {
    private static final Logger LOG = LoggerFactory.getLogger(ABoxTimelineSupport.class);
    static final String PROV_NS = "http://www.w3.org/ns/prov#";
    static final String TIME_NS = "http://www.w3.org/2006/time#";
    static final String ONTOGATE_BT_NS = "https://w3id.org/ontogate-workbench/ns/bitemporal#";
    static final String XSD_DATE_TIME_STAMP = XSD.NS + "dateTimeStamp";
    static final String OWL_RATIONAL = OWL2.NS + "rational";
    static final String RDF_PLAIN_LITERAL = RDF.uri + "PlainLiteral";
    static final Pattern OWL_RATIONAL_RE = Pattern.compile("^[+-]?\\d+\\s*/\\s*[1-9]\\d*$");
    static final Set<String> XSD_DECIMAL_SUBTYPES = Set.of(
        XSD.decimal.getURI(), XSD.integer.getURI(), XSD.xlong.getURI(), XSD.xint.getURI(),
        XSD.xshort.getURI(), XSD.xbyte.getURI(), XSD.nonNegativeInteger.getURI(),
        XSD.positiveInteger.getURI(), XSD.nonPositiveInteger.getURI(), XSD.negativeInteger.getURI(),
        XSD.unsignedLong.getURI(), XSD.unsignedInt.getURI(), XSD.unsignedShort.getURI(), XSD.unsignedByte.getURI()
    );
    static final Set<String> XSD_STRING_SUBTYPES = Set.of(
        XSD.xstring.getURI(), XSD.normalizedString.getURI(), XSD.token.getURI(),
        XSD.language.getURI(), XSD.Name.getURI(), XSD.NCName.getURI(), XSD.NMTOKEN.getURI()
    );
    static final Instant FAR_FUTURE = Instant.parse("9999-12-31T23:59:59Z");
    static final String COLUMNS =
        "id, subject, predicate, object_kind, object_value, object_datatype, object_lang, "
            + "valid_from, valid_until, recorded_at, recorded_until, revision, source_changeset, superseded_by";

    private ABoxTimelineSupport() {}

    static Node toRdfNode(String kind, String value, String datatype, String lang) {
        if ("RESOURCE".equals(kind)) {
            return NodeFactory.createURI(value);
        }
        if (lang != null && !lang.isBlank()) {
            return NodeFactory.createLiteralLang(value, lang);
        }
        if (datatype != null && !datatype.isBlank()) {
            return NodeFactory.createLiteralDT(value, TypeMapper.getInstance().getSafeTypeByName(datatype));
        }
        return NodeFactory.createLiteralString(value);
    }

    static OffsetDateTime atUtc(Instant instant) {
        return ABoxTimelineService.normalizeMicros(instant).atOffset(ZoneOffset.UTC);
    }

    static List<CharacteristicOverlap> verifyModelCharacteristicOverlaps(
        JdbcTemplate jdbc,
        String projectId,
        Model candidateOntology,
        Instant snapshotAsOf,
        Map<String, String> iriRewrites,
        Collection<RetractedFact> retractions,
        List<FactValidityWindow> incomingWindows,
        Collection<FactValidityWindow> explicitUnwindowedAssertions
    ) {
        if (candidateOntology == null) return List.of();
        RdfCanonicalizer.PropertyRelationClosure rel = RdfCanonicalizer.computePropertyRelationClosure(candidateOntology);
        Set<String> functional = new LinkedHashSet<>();
        Set<String> inverseFunctional = new LinkedHashSet<>();
        Set<String> irreflexive = new LinkedHashSet<>();
        Set<String> asymmetric = new LinkedHashSet<>();
        Set<String> transitive = new LinkedHashSet<>();
        List<String[]> disjointPairs = collectDisjointPropertyPairs(candidateOntology);
        Set<String> disjointProps = new LinkedHashSet<>();
        for (String[] pair : disjointPairs) {
            disjointProps.add(pair[0]);
            disjointProps.add(pair[1]);
        }
        candidateOntology.listSubjectsWithProperty(RDF.type, OWL2.FunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) functional.add(r.getURI()); });
        candidateOntology.listSubjectsWithProperty(RDF.type, OWL2.InverseFunctionalProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) inverseFunctional.add(r.getURI()); });
        candidateOntology.listSubjectsWithProperty(RDF.type, OWL2.IrreflexiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) irreflexive.add(r.getURI()); });
        candidateOntology.listSubjectsWithProperty(RDF.type, OWL2.AsymmetricProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) asymmetric.add(r.getURI()); });
        candidateOntology.listSubjectsWithProperty(RDF.type, OWL2.TransitiveProperty)
            .forEachRemaining(r -> { if (r.isURIResource()) transitive.add(r.getURI()); });

        if (functional.isEmpty() && inverseFunctional.isEmpty() && irreflexive.isEmpty()
            && asymmetric.isEmpty() && disjointPairs.isEmpty()) {
            return List.of();
        }

        Set<String> constrainedSupers = new LinkedHashSet<>();
        constrainedSupers.addAll(functional);
        constrainedSupers.addAll(inverseFunctional);
        constrainedSupers.addAll(irreflexive);
        constrainedSupers.addAll(asymmetric);
        constrainedSupers.addAll(disjointProps);

        Set<String> transitiveRelevant = new LinkedHashSet<>();
        for (String t : transitive) {
            boolean touchesConstrained = rel.forwardOf(t).stream().anyMatch(constrainedSupers::contains)
                || rel.inverseOf(t).stream().anyMatch(constrainedSupers::contains);
            if (touchesConstrained) {
                transitiveRelevant.add(t);
            }
        }

        Set<String> targetProps = new LinkedHashSet<>(constrainedSupers);
        targetProps.addAll(transitiveRelevant);

        Set<String> relevantPredicates = new HashSet<>(targetProps);
        for (String prop : rel.allKnownProperties()) {
            boolean matches = rel.forwardOf(prop).stream().anyMatch(targetProps::contains)
                || rel.inverseOf(prop).stream().anyMatch(targetProps::contains);
            if (matches) {
                relevantPredicates.add(prop);
            }
        }

        Map<String, String> rewrites = iriRewrites == null ? Map.of() : iriRewrites;
        Collection<RetractedFact> retracted = retractions == null ? List.of() : retractions;
        List<FactValidityWindow> windows = incomingWindows == null ? List.of() : incomingWindows;
        Collection<FactValidityWindow> explicitUnwindowed = explicitUnwindowedAssertions == null ? List.of() : explicitUnwindowedAssertions;

        record RawOccurrence(
            String subject, String predicate, String objectKind, Node objectNode, String display,
            Instant validFrom, Instant validUntil
        ) {}

        Instant nowInstant = snapshotAsOf != null
            ? ABoxTimelineService.normalizeMicros(snapshotAsOf)
            : ABoxTimelineService.normalizeMicros(Instant.now());
        List<RawOccurrence> rawOccurrences = new ArrayList<>();
        Set<String> coveredInTimelineOrWindows = new HashSet<>();
        Set<String> explicitUnwindowedKeys = new HashSet<>();

        // Incoming unwindowed & windowed assertions already carry their final post-op IRIs (suffix rewrites applied);
        // iriRewrites maps pre-batch DB timeline rows only.
        for (FactValidityWindow u : explicitUnwindowed) {
            String subj = u.subject();
            String pred = u.predicate();
            String kind = u.objectKind();
            String val = u.objectValue();
            if (!relevantPredicates.contains(pred)) continue;
            Node node = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, val, u.objectDatatype(), u.objectLang()));
            String display = node.isLiteral() ? node.getLiteralLexicalForm() : val;
            String key = tripleKey(subj, pred, node);
            explicitUnwindowedKeys.add(key);
            rawOccurrences.add(new RawOccurrence(subj, pred, kind, node, display, nowInstant, null));
            coveredInTimelineOrWindows.add(key);
        }

        if (jdbc != null && projectId != null && !projectId.isBlank()) {
            String timelineSql = snapshotAsOf != null
                ? "SELECT subject, predicate, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                    + " FROM abox_fact_timeline WHERE project_id = ?"
                    + " AND recorded_at <= ? AND (recorded_until IS NULL OR recorded_until > ?)"
                : "SELECT subject, predicate, object_kind, object_value, object_datatype, object_lang, valid_from, valid_until"
                    + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_until IS NULL";
            Object[] timelineParams = snapshotAsOf != null
                ? new Object[]{projectId, atUtc(snapshotAsOf), atUtc(snapshotAsOf)}
                : new Object[]{projectId};
            jdbc.query(
                timelineSql,
                rs -> {
                    String origSubj = rs.getString("subject");
                    String origPred = rs.getString("predicate");
                    String kind = rs.getString("object_kind");
                    String origVal = rs.getString("object_value");
                    String dt = rs.getString("object_datatype");
                    String lang = rs.getString("object_lang");
                    Instant vf = ABoxTimelineService.normalizeMicros(rs.getObject("valid_from", OffsetDateTime.class).toInstant());
                    OffsetDateTime rawVu = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class);
                    Instant vu = rawVu == null ? null : ABoxTimelineService.normalizeMicros(rawVu.toInstant());
                    Node origNode = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, origVal, dt, lang));

                    if (isRetracted(retracted, origSubj, origPred, origNode, vf, vu)) return;

                    String newSubj = applyIriRewrite(origSubj, rewrites);
                    String newPred = applyIriRewrite(origPred, rewrites);
                    String newVal = "RESOURCE".equals(kind) ? applyIriRewrite(origVal, rewrites) : origVal;
                    Node newNode = ("RESOURCE".equals(kind) && !newVal.equals(origVal))
                        ? NodeFactory.createURI(newVal)
                        : origNode;
                    if (!newSubj.equals(origSubj) || !newPred.equals(origPred) || !newVal.equals(origVal)) {
                        if (isRetracted(retracted, newSubj, newPred, newNode, vf, vu)) return;
                    }
                    if (!relevantPredicates.contains(newPred)) return;
                    String display = newNode.isLiteral() ? newNode.getLiteralLexicalForm() : newVal;
                    rawOccurrences.add(new RawOccurrence(newSubj, newPred, kind, newNode, display, vf, vu));
                    String key = tripleKey(newSubj, newPred, newNode);
                    if (!explicitUnwindowedKeys.contains(key)) {
                        coveredInTimelineOrWindows.add(key);
                    }
                },
                timelineParams
            );
        }

        for (FactValidityWindow w : windows) {
            String subj = w.subject();
            String pred = w.predicate();
            String kind = w.objectKind();
            String val = w.objectValue();
            if (!relevantPredicates.contains(pred)) continue;
            Node node = RdfCanonicalizer.canonicalizeNode(toRdfNode(kind, val, w.objectDatatype(), w.objectLang()));
            Instant vf = w.validFrom() != null
                ? ABoxTimelineService.normalizeMicros(w.validFrom())
                : (w.validUntil() != null ? nowInstant : Instant.EPOCH);
            Instant vu = w.validUntil() != null ? ABoxTimelineService.normalizeMicros(w.validUntil()) : null;
            String display = node.isLiteral() ? node.getLiteralLexicalForm() : val;
            rawOccurrences.add(new RawOccurrence(subj, pred, kind, node, display, vf, vu));
            coveredInTimelineOrWindows.add(tripleKey(subj, pred, node));
        }

        StmtIterator candStmts = candidateOntology.listStatements();
        while (candStmts.hasNext()) {
            Statement st = candStmts.next();
            if (!st.getSubject().isURIResource()) continue;
            String pred = st.getPredicate().getURI();
            if (!relevantPredicates.contains(pred)) continue;
            RDFNode obj = st.getObject();
            if (!obj.isURIResource() && !obj.isLiteral()) continue;
            String subj = st.getSubject().getURI();
            String kind = obj.isLiteral() ? "LITERAL" : "RESOURCE";
            Node node = RdfCanonicalizer.canonicalizeNode(obj.asNode());
            if (coveredInTimelineOrWindows.contains(tripleKey(subj, pred, node))) continue;
            String display = obj.isLiteral() ? node.getLiteralLexicalForm() : obj.asResource().getURI();
            rawOccurrences.add(new RawOccurrence(subj, pred, kind, node, display, nowInstant, null));
        }

        if (rawOccurrences.isEmpty()) return List.of();

        // Normalize URI subjects and resource objects through owl:sameAs equivalence classes
        // so owl:sameAs-merged individuals do not trigger spurious functional/IFP conflicts
        // while still detecting irreflexive/asymmetric clashes across aliases.
        List<RawOccurrence> occurrences = rawOccurrences;
        Map<String, String> sameAsRep = io.ontogate.ontology.project.OntologyImportService
            .buildUriSameAsRepresentatives(candidateOntology);
        if (!sameAsRep.isEmpty()) {
            List<RawOccurrence> canonicalOccurrences = new ArrayList<>(rawOccurrences.size());
            for (RawOccurrence occ : rawOccurrences) {
                String repSubj = sameAsRep.getOrDefault(occ.subject(), occ.subject());
                Node repObjNode = occ.objectNode();
                if ("RESOURCE".equals(occ.objectKind()) && repObjNode.isURI()) {
                    String mappedObj = sameAsRep.getOrDefault(repObjNode.getURI(), repObjNode.getURI());
                    if (!mappedObj.equals(repObjNode.getURI())) {
                        repObjNode = NodeFactory.createURI(mappedObj);
                    }
                }
                canonicalOccurrences.add(new RawOccurrence(
                    repSubj, occ.predicate(), occ.objectKind(), repObjNode, occ.display(), occ.validFrom(), occ.validUntil()
                ));
            }
            occurrences = canonicalOccurrences;
        }

        // Expand every occurrence across super-property, owl:inverseOf, and symmetric closures
        record TimedEdge(String src, String dst, Instant validFrom, Instant validUntil) {}
        Map<String, List<RawOccurrence>> expandedByPred = new HashMap<>();
        Map<String, List<TimedEdge>> transEdgesByProp = new HashMap<>();
        Set<String> seenExpanded = new HashSet<>();
        for (RawOccurrence occ : occurrences) {
            String objKey = valueSpaceKey(occ.objectNode());
            for (String fwd : rel.forwardOf(occ.predicate())) {
                if (constrainedSupers.contains(fwd)) {
                    String dk = occ.subject() + "|" + fwd + "|" + objKey + "|" + occ.validFrom() + "|" + occ.validUntil();
                    if (seenExpanded.add(dk)) {
                        expandedByPred.computeIfAbsent(fwd, k -> new ArrayList<>())
                            .add(new RawOccurrence(occ.subject(), fwd, occ.objectKind(), occ.objectNode(), occ.display(), occ.validFrom(), occ.validUntil()));
                    }
                }
                if ("RESOURCE".equals(occ.objectKind()) && occ.objectNode().isURI() && transitiveRelevant.contains(fwd)) {
                    transEdgesByProp.computeIfAbsent(fwd, k -> new ArrayList<>())
                        .add(new TimedEdge(occ.subject(), occ.objectNode().getURI(), occ.validFrom(), occ.validUntil()));
                }
            }
            if ("RESOURCE".equals(occ.objectKind()) && occ.objectNode().isURI()) {
                String revSubj = occ.objectNode().getURI();
                Node revObj = NodeFactory.createURI(occ.subject());
                for (String inv : rel.inverseOf(occ.predicate())) {
                    if (constrainedSupers.contains(inv)) {
                        String rdk = revSubj + "|" + inv + "|" + revObj + "|" + occ.validFrom() + "|" + occ.validUntil();
                        if (seenExpanded.add(rdk)) {
                            expandedByPred.computeIfAbsent(inv, k -> new ArrayList<>())
                                .add(new RawOccurrence(revSubj, inv, "RESOURCE", revObj, occ.subject(), occ.validFrom(), occ.validUntil()));
                        }
                    }
                    if (transitiveRelevant.contains(inv)) {
                        transEdgesByProp.computeIfAbsent(inv, k -> new ArrayList<>())
                            .add(new TimedEdge(revSubj, occ.subject(), occ.validFrom(), occ.validUntil()));
                    }
                }
            }
        }

        // Compose timed transitive closure over overlapping validity intervals
        final int maxTransitiveDerived = 10_000;
        for (var entry : transEdgesByProp.entrySet()) {
            String transProp = entry.getKey();
            Map<String, List<TimedEdge>> outgoing = new HashMap<>();
            Set<String> seenTimed = new HashSet<>();
            Deque<TimedEdge> queue = new ArrayDeque<>();
            for (TimedEdge edge : entry.getValue()) {
                String tk = edge.src() + "|" + edge.dst() + "|" + edge.validFrom() + "|" + edge.validUntil();
                if (seenTimed.add(tk)) {
                    outgoing.computeIfAbsent(edge.src(), k -> new ArrayList<>()).add(edge);
                    queue.addLast(edge);
                }
            }
            int derivedCount = 0;
            while (!queue.isEmpty() && derivedCount < maxTransitiveDerived) {
                TimedEdge first = queue.removeFirst();
                List<TimedEdge> nextEdges = outgoing.getOrDefault(first.dst(), List.of());
                for (int i = 0; i < nextEdges.size() && derivedCount < maxTransitiveDerived; i++) {
                    TimedEdge second = nextEdges.get(i);
                    Instant s1 = first.validFrom() != null ? first.validFrom() : Instant.EPOCH;
                    Instant e1 = first.validUntil() != null ? first.validUntil() : FAR_FUTURE;
                    Instant s2 = second.validFrom() != null ? second.validFrom() : Instant.EPOCH;
                    Instant e2 = second.validUntil() != null ? second.validUntil() : FAR_FUTURE;
                    Instant interStart = s1.isAfter(s2) ? s1 : s2;
                    Instant interEnd = e1.isBefore(e2) ? e1 : e2;
                    if (!interStart.isBefore(interEnd)) continue;
                    Instant storedEnd = (first.validUntil() == null && second.validUntil() == null) ? null : interEnd;
                    String tk = first.src() + "|" + second.dst() + "|" + interStart + "|" + storedEnd;
                    if (seenTimed.add(tk)) {
                        derivedCount++;
                        TimedEdge composed = new TimedEdge(first.src(), second.dst(), interStart, storedEnd);
                        outgoing.computeIfAbsent(composed.src(), k -> new ArrayList<>()).add(composed);
                        queue.addLast(composed);
                        Node dstNode = NodeFactory.createURI(composed.dst());
                        Node srcNode = NodeFactory.createURI(composed.src());
                        for (String fwd : rel.forwardOf(transProp)) {
                            if (constrainedSupers.contains(fwd)) {
                                String dk = composed.src() + "|" + fwd + "|" + dstNode + "|" + interStart + "|" + storedEnd;
                                if (seenExpanded.add(dk)) {
                                    expandedByPred.computeIfAbsent(fwd, k -> new ArrayList<>())
                                        .add(new RawOccurrence(composed.src(), fwd, "RESOURCE", dstNode, composed.dst(), interStart, storedEnd));
                                }
                            }
                        }
                        for (String inv : rel.inverseOf(transProp)) {
                            if (constrainedSupers.contains(inv)) {
                                String rdk = composed.dst() + "|" + inv + "|" + srcNode + "|" + interStart + "|" + storedEnd;
                                if (seenExpanded.add(rdk)) {
                                    expandedByPred.computeIfAbsent(inv, k -> new ArrayList<>())
                                        .add(new RawOccurrence(composed.dst(), inv, "RESOURCE", srcNode, composed.src(), interStart, storedEnd));
                                }
                            }
                        }
                    }
                }
            }
        }

        List<CharacteristicOverlap> violations = new ArrayList<>();
        Set<String> reportedKeys = new LinkedHashSet<>();

        for (String irrProp : irreflexive) {
            for (RawOccurrence occ : expandedByPred.getOrDefault(irrProp, List.of())) {
                if ("RESOURCE".equals(occ.objectKind()) && occ.objectNode().isURI()
                    && occ.subject().equals(occ.objectNode().getURI())) {
                    String key = "IRR|" + occ.subject() + "|" + irrProp;
                    if (reportedKeys.add(key)) {
                        violations.add(new CharacteristicOverlap(
                            "IRREFLEXIVE", occ.subject(), irrProp, occ.subject(), occ.subject(),
                            "Irreflexive property self-loop on " + occ.subject() + " (<" + irrProp + ">)"
                        ));
                    }
                }
            }
        }

        for (String funcProp : functional) {
            Map<String, List<RawOccurrence>> bySubject = new HashMap<>();
            for (RawOccurrence occ : expandedByPred.getOrDefault(funcProp, List.of())) {
                bySubject.computeIfAbsent(occ.subject(), k -> new ArrayList<>()).add(occ);
            }
            for (var entry : bySubject.entrySet()) {
                List<RawOccurrence> list = entry.getValue();
                for (int i = 0; i < list.size(); i++) {
                    RawOccurrence a = list.get(i);
                    for (int j = i + 1; j < list.size(); j++) {
                        RawOccurrence b = list.get(j);
                        if (nodesValueEqual(a.objectNode(), b.objectNode())) continue;
                        if (validityIntervalsOverlap(a.validFrom(), a.validUntil(), b.validFrom(), b.validUntil())) {
                            String key = "FUNC|" + entry.getKey() + "|" + funcProp;
                            if (reportedKeys.add(key)) {
                                violations.add(new CharacteristicOverlap(
                                    "FUNCTIONAL", entry.getKey(), funcProp, a.display(), b.display(),
                                    "Overlapping owl:FunctionalProperty values (" + a.display() + " vs " + b.display()
                                        + ") on " + entry.getKey() + " (<" + funcProp + ">)"
                                ));
                            }
                        }
                    }
                }
            }
        }

        for (String ifpProp : inverseFunctional) {
            Map<String, List<RawOccurrence>> byObject = new HashMap<>();
            for (RawOccurrence occ : expandedByPred.getOrDefault(ifpProp, List.of())) {
                if ("RESOURCE".equals(occ.objectKind()) && occ.objectNode().isURI()) {
                    byObject.computeIfAbsent(occ.objectNode().getURI(), k -> new ArrayList<>()).add(occ);
                }
            }
            for (var entry : byObject.entrySet()) {
                List<RawOccurrence> list = entry.getValue();
                for (int i = 0; i < list.size(); i++) {
                    RawOccurrence a = list.get(i);
                    for (int j = i + 1; j < list.size(); j++) {
                        RawOccurrence b = list.get(j);
                        if (a.subject().equals(b.subject())) continue;
                        if (validityIntervalsOverlap(a.validFrom(), a.validUntil(), b.validFrom(), b.validUntil())) {
                            String key = "IFP|" + entry.getKey() + "|" + ifpProp;
                            if (reportedKeys.add(key)) {
                                violations.add(new CharacteristicOverlap(
                                    "INVERSE_FUNCTIONAL", a.subject(), ifpProp, a.subject(), b.subject(),
                                    "Overlapping owl:InverseFunctionalProperty subjects (" + a.subject() + " vs " + b.subject()
                                        + ") on object " + entry.getKey() + " (<" + ifpProp + ">)"
                                ));
                            }
                        }
                    }
                }
            }
        }

        for (String asymProp : asymmetric) {
            Map<String, List<RawOccurrence>> byPair = new HashMap<>();
            for (RawOccurrence occ : expandedByPred.getOrDefault(asymProp, List.of())) {
                if (!"RESOURCE".equals(occ.objectKind()) || !occ.objectNode().isURI()) continue;
                String objUri = occ.objectNode().getURI();
                if (occ.subject().equals(objUri)) {
                    String key = "ASYM_SELF|" + occ.subject() + "|" + asymProp;
                    if (reportedKeys.add(key)) {
                        violations.add(new CharacteristicOverlap(
                            "ASYMMETRIC", occ.subject(), asymProp, occ.subject(), occ.subject(),
                            "Asymmetric property self-loop on " + occ.subject() + " (<" + asymProp + ">)"
                        ));
                    }
                    continue;
                }
                String pairKey = occ.subject().compareTo(objUri) <= 0
                    ? occ.subject() + "|" + objUri
                    : objUri + "|" + occ.subject();
                byPair.computeIfAbsent(pairKey, k -> new ArrayList<>()).add(occ);
            }
            for (List<RawOccurrence> pairList : byPair.values()) {
                for (int i = 0; i < pairList.size(); i++) {
                    RawOccurrence a = pairList.get(i);
                    for (int j = i + 1; j < pairList.size(); j++) {
                        RawOccurrence b = pairList.get(j);
                        if (!a.subject().equals(b.objectNode().getURI())
                            || !a.objectNode().getURI().equals(b.subject())) {
                            continue;
                        }
                        if (validityIntervalsOverlap(a.validFrom(), a.validUntil(), b.validFrom(), b.validUntil())) {
                            String key = "ASYM|" + a.subject() + "|" + b.subject() + "|" + asymProp;
                            if (reportedKeys.add(key)) {
                                violations.add(new CharacteristicOverlap(
                                    "ASYMMETRIC", a.subject(), asymProp,
                                    b.subject() + " -> " + a.subject(),
                                    a.subject() + " -> " + b.subject(),
                                    "Overlapping owl:AsymmetricProperty reciprocal assertions between "
                                        + a.subject() + " and " + b.subject() + " (<" + asymProp + ">)"
                                ));
                            }
                        }
                    }
                }
            }
        }

        for (String[] pair : disjointPairs) {
            String p1 = pair[0];
            String p2 = pair[1];
            if (p1.equals(p2)) {
                for (RawOccurrence occ : expandedByPred.getOrDefault(p1, List.of())) {
                    String key = "DISJ_SELF|" + occ.subject() + "|" + p1 + "|" + valueSpaceKey(occ.objectNode());
                    if (reportedKeys.add(key)) {
                        violations.add(new CharacteristicOverlap(
                            "DISJOINT_PROPERTIES", occ.subject(), p1, occ.display(), occ.display(),
                            "Self-disjoint property <" + p1 + "> has an active assertion on " + occ.subject()
                        ));
                    }
                }
                continue;
            }
            List<RawOccurrence> p1List = expandedByPred.getOrDefault(p1, List.of());
            List<RawOccurrence> p2List = expandedByPred.getOrDefault(p2, List.of());
            if (p1List.isEmpty() || p2List.isEmpty()) continue;
            Map<String, List<RawOccurrence>> p1BySubject = new HashMap<>();
            for (RawOccurrence occ : p1List) {
                p1BySubject.computeIfAbsent(occ.subject(), k -> new ArrayList<>()).add(occ);
            }
            for (RawOccurrence b : p2List) {
                List<RawOccurrence> matches = p1BySubject.get(b.subject());
                if (matches == null) continue;
                for (RawOccurrence a : matches) {
                    if (!nodesValueEqual(a.objectNode(), b.objectNode())) continue;
                    if (validityIntervalsOverlap(a.validFrom(), a.validUntil(), b.validFrom(), b.validUntil())) {
                        String orderedPair = p1.compareTo(p2) <= 0 ? p1 + "|" + p2 : p2 + "|" + p1;
                        String key = "DISJ|" + b.subject() + "|" + orderedPair + "|" + valueSpaceKey(b.objectNode());
                        if (reportedKeys.add(key)) {
                            violations.add(new CharacteristicOverlap(
                                "DISJOINT_PROPERTIES", b.subject(), p2,
                                p1 + " -> " + a.display(),
                                p2 + " -> " + b.display(),
                                "Overlapping disjoint property assertions (<" + p1 + "> vs <" + p2
                                    + ">) on " + b.subject() + " (" + b.display() + ")"
                            ));
                        }
                    }
                }
            }
        }

        return List.copyOf(violations);
    }

    static List<String[]> collectDisjointPropertyPairs(Model model) {
        if (model == null) return List.of();
        List<String[]> pairs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        model.listStatements(null, OWL2.propertyDisjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String a = st.getSubject().getURI();
                String b = st.getObject().asResource().getURI();
                String k = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
                if (seen.add(k)) pairs.add(new String[]{a, b});
            }
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointProperties).forEachRemaining(adp -> {
            Statement membersStmt = model.getProperty(adp, OWL2.members);
            if (membersStmt == null) return;
            List<String> members = safeUriList(model, membersStmt.getObject());
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    String a = members.get(i);
                    String b = members.get(j);
                    String k = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
                    if (seen.add(k)) pairs.add(new String[]{a, b});
                }
            }
        });
        return pairs;
    }

    private static List<String> safeUriList(Model model, RDFNode head) {
        List<String> result = new ArrayList<>();
        Set<Resource> visited = new HashSet<>();
        RDFNode cur = head;
        while (cur != null && cur.isResource() && !RDF.nil.equals(cur) && result.size() < 4096) {
            Resource cell = cur.asResource();
            if (!visited.add(cell)) break;
            Statement first = model.getProperty(cell, RDF.first);
            if (first != null && first.getObject().isURIResource()) {
                result.add(first.getObject().asResource().getURI());
            }
            Statement rest = model.getProperty(cell, RDF.rest);
            cur = rest == null ? null : rest.getObject();
        }
        return result;
    }

    static boolean nodesValueEqual(Node a, Node b) {
        if (a == null || b == null) return false;
        Node na = normalizePlainLiteral(a);
        Node nb = normalizePlainLiteral(b);
        if (na.isLiteral() && nb.isLiteral()) {
            String dtA = na.getLiteralDatatypeURI();
            String dtB = nb.getLiteralDatatypeURI();
            // W3C OWL 2 §4.5: xsd:hexBinary and xsd:base64Binary have pairwise disjoint value spaces
            if ((XSD.hexBinary.getURI().equals(dtA) && XSD.base64Binary.getURI().equals(dtB))
                || (XSD.base64Binary.getURI().equals(dtA) && XSD.hexBinary.getURI().equals(dtB))) {
                return false;
            }
            return io.ontogate.ontology.validation.OwlDatatypeSemantics.areLiteralsValueEqual(na, nb);
        }
        return na.equals(nb);
    }

    private static Node normalizePlainLiteral(Node node) {
        if (node == null || !node.isLiteral()) return node;
        if (!RDF_PLAIN_LITERAL.equals(node.getLiteralDatatypeURI())) return node;
        String lex = node.getLiteralLexicalForm();
        int atIdx = lex.lastIndexOf('@');
        if (atIdx < 0) return node;
        String text = lex.substring(0, atIdx);
        String lang = lex.substring(atIdx + 1);
        if (lang.isEmpty()) {
            return NodeFactory.createLiteralString(text);
        }
        if (lang.equals(lang.toLowerCase(Locale.ROOT))) {
            return NodeFactory.createLiteralLang(text, lang);
        }
        return node;
    }

    static String valueSpaceKey(Node raw) {
        if (raw == null) return "null";
        Node node = normalizePlainLiteral(raw);
        if (!node.isLiteral()) return node.toString();
        String lang = node.getLiteralLanguage();
        if (lang != null && !lang.isBlank()) {
            return "LANG:" + lang.toLowerCase(Locale.ROOT) + ":" + node.getLiteralLexicalForm();
        }
        String dt = node.getLiteralDatatypeURI() != null ? node.getLiteralDatatypeURI() : XSD.xstring.getURI();
        String lex = node.getLiteralLexicalForm();
        if (XSD_STRING_SUBTYPES.contains(dt)) {
            return "STR:" + lex;
        }
        if (XSD.hexBinary.getURI().equals(dt)) {
            try {
                RDFDatatype rdfDt = TypeMapper.getInstance().getSafeTypeByName(dt);
                if (rdfDt != null && rdfDt.isValid(lex)) {
                    byte[] bytes = HexFormat.of().parseHex(lex.trim());
                    return "HEX:" + HexFormat.of().formatHex(bytes);
                }
            } catch (RuntimeException ex) {
                LOG.debug("Falling back to raw node for xsd:hexBinary literal: {}", ex.getMessage());
                return node.toString();
            }
        }
        if (XSD.base64Binary.getURI().equals(dt)) {
            try {
                RDFDatatype rdfDt = TypeMapper.getInstance().getSafeTypeByName(dt);
                if (rdfDt != null && rdfDt.isValid(lex)) {
                    byte[] bytes = Base64.getDecoder().decode(lex.trim().replaceAll("\\s+", ""));
                    return "B64:" + HexFormat.of().formatHex(bytes);
                }
            } catch (RuntimeException ex) {
                LOG.debug("Falling back to raw node for xsd:base64Binary literal: {}", ex.getMessage());
                return node.toString();
            }
        }
        if (OWL_RATIONAL.equals(dt) || XSD_DECIMAL_SUBTYPES.contains(dt)) {
            try {
                BigInteger num;
                BigInteger den;
                String trimmed = lex.trim();
                if (OWL_RATIONAL.equals(dt)) {
                    if (!OWL_RATIONAL_RE.matcher(trimmed).matches()) return node.toString();
                    String[] parts = trimmed.split("/");
                    num = new BigInteger(parts[0].trim());
                    den = new BigInteger(parts[1].trim());
                } else {
                    BigDecimal bd = new BigDecimal(trimmed);
                    if (bd.scale() >= 0) {
                        num = bd.unscaledValue();
                        den = BigInteger.TEN.pow(bd.scale());
                    } else {
                        num = bd.unscaledValue().multiply(BigInteger.TEN.pow(-bd.scale()));
                        den = BigInteger.ONE;
                    }
                }
                if (den.signum() < 0) {
                    num = num.negate();
                    den = den.negate();
                }
                if (num.signum() == 0) return "NUM:0/1";
                BigInteger gcd = num.abs().gcd(den);
                return "NUM:" + num.divide(gcd) + "/" + den.divide(gcd);
            } catch (RuntimeException ex) {
                LOG.debug("Falling back to raw node for numeric literal canonicalization: {}", ex.getMessage());
                return node.toString();
            }
        }
        if (XSD.dateTime.getURI().equals(dt) || XSD_DATE_TIME_STAMP.equals(dt)) {
            Node canon = RdfCanonicalizer.canonicalizeNode(node);
            String clex = canon.getLiteralLexicalForm();
            return clex.endsWith("Z") ? "DTZ:" + clex : "DT:" + clex;
        }
        return RdfCanonicalizer.canonicalizeNode(node).toString();
    }

    static boolean validityIntervalsOverlap(Instant s1, Instant e1, Instant s2, Instant e2) {
        Instant start1 = s1 != null ? s1 : Instant.EPOCH;
        Instant end1 = e1 != null ? e1 : FAR_FUTURE;
        Instant start2 = s2 != null ? s2 : Instant.EPOCH;
        Instant end2 = e2 != null ? e2 : FAR_FUTURE;
        return start1.isBefore(end2) && end1.isAfter(start2);
    }

    static Map<String, String> composeEntityRewrites(List<EntityRewrite> rewrites) {
        if (rewrites == null || rewrites.isEmpty()) return Map.of();
        Map<String, String> composed = new LinkedHashMap<>();
        for (EntityRewrite rw : rewrites) {
            if (rw == null || rw.oldIri() == null || rw.newIri() == null) continue;
            String u = rw.oldIri();
            String v = rw.newIri();
            if (u.equals(v)) continue;
            List<String> sources = new ArrayList<>();
            for (var entry : composed.entrySet()) {
                if (u.equals(entry.getValue())) {
                    sources.add(entry.getKey());
                }
            }
            if (!composed.containsKey(u)) {
                sources.add(u);
            }
            for (String orig : sources) {
                if (orig.equals(v)) {
                    composed.remove(orig);
                } else {
                    composed.put(orig, v);
                }
            }
        }
        return composed.isEmpty() ? Map.of() : composed;
    }

    static boolean isRetracted(
        Collection<RetractedFact> retracted, String subject, String predicate, Node objNode, Instant vf, Instant vu
    ) {
        for (RetractedFact rf : retracted) {
            if (rf.subject().equals(subject)
                && rf.predicate().equals(predicate)
                && nodesValueEqual(rf.node(), objNode)
                && rf.matchesWindow(vf, vu)) {
                return true;
            }
        }
        return false;
    }

    static String applyIriRewrite(String iri, Map<String, String> rewrites) {
        if (iri == null || rewrites == null || rewrites.isEmpty()) return iri;
        return rewrites.getOrDefault(iri, iri);
    }

    static String tripleKey(String subject, String predicate, Node canonicalObj) {
        return subject + "|" + predicate + "|" + valueSpaceKey(canonicalObj);
    }

    static byte[] exportTimelineTurtle(JdbcTemplate jdbc, String projectId, Instant snapshotCutoff) {
        Model model = ModelFactory.createDefaultModel();
        model.setNsPrefix("rdf", RDF.uri);
        model.setNsPrefix("xsd", XSD.NS);
        model.setNsPrefix("prov", PROV_NS);
        model.setNsPrefix("time", TIME_NS);
        model.setNsPrefix("ontogate", ONTOGATE_BT_NS);

        Resource biTemporalFactClass = model.createResource(ONTOGATE_BT_NS + "BiTemporalFact");
        Resource provEntityClass = model.createResource(PROV_NS + "Entity");
        Resource provActivityClass = model.createResource(PROV_NS + "Activity");
        Resource timeIntervalClass = model.createResource(TIME_NS + "Interval");
        Resource timeInstantClass = model.createResource(TIME_NS + "Instant");
        Property provGeneratedAt = model.createProperty(PROV_NS, "generatedAtTime");
        Property provInvalidatedAt = model.createProperty(PROV_NS, "invalidatedAtTime");
        Property provWasGeneratedBy = model.createProperty(PROV_NS, "wasGeneratedBy");
        Property timeHasTime = model.createProperty(TIME_NS, "hasTime");
        Property timeHasBeginning = model.createProperty(TIME_NS, "hasBeginning");
        Property timeHasEnd = model.createProperty(TIME_NS, "hasEnd");
        Property timeInXsdStamp = model.createProperty(TIME_NS, "inXSDDateTimeStamp");
        Property revisionProp = model.createProperty(ONTOGATE_BT_NS, "revision");
        Property supersededByProp = model.createProperty(ONTOGATE_BT_NS, "supersededBy");
        var stampType = TypeMapper.getInstance().getSafeTypeByName(XSD_DATE_TIME_STAMP);

        int[] count = {0};
        String sql = snapshotCutoff != null
            ? "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ? AND recorded_at <= ?"
                + " ORDER BY recorded_at, subject, predicate, object_value, id"
            : "SELECT " + COLUMNS + " FROM abox_fact_timeline WHERE project_id = ?"
                + " ORDER BY recorded_at, subject, predicate, object_value, id";
        Object[] params = snapshotCutoff != null
            ? new Object[]{projectId, atUtc(snapshotCutoff)}
            : new Object[]{projectId};
        jdbc.query(
            sql,
            rs -> {
                count[0]++;
                Resource fact = model.createResource(rs.getString("id"));
                fact.addProperty(RDF.type, RDF.Statement);
                fact.addProperty(RDF.type, biTemporalFactClass);
                fact.addProperty(RDF.type, provEntityClass);
                fact.addProperty(RDF.subject, model.createResource(rs.getString("subject")));
                fact.addProperty(RDF.predicate, model.createResource(rs.getString("predicate")));
                String kind = rs.getString("object_kind");
                String val = rs.getString("object_value");
                String dt = rs.getString("object_datatype");
                String lang = rs.getString("object_lang");
                if ("RESOURCE".equals(kind)) {
                    fact.addProperty(RDF.object, model.createResource(val));
                } else if (lang != null && !lang.isBlank()) {
                    fact.addProperty(RDF.object, model.createLiteral(val, lang));
                } else if (dt != null && !dt.isBlank()) {
                    fact.addProperty(RDF.object, model.createTypedLiteral(val, TypeMapper.getInstance().getSafeTypeByName(dt)));
                } else {
                    fact.addProperty(RDF.object, model.createLiteral(val));
                }

                Instant validFrom = rs.getObject("valid_from", OffsetDateTime.class).toInstant();
                Instant validUntil = rs.getObject("valid_until") == null ? null : rs.getObject("valid_until", OffsetDateTime.class).toInstant();
                Instant recordedAt = rs.getObject("recorded_at", OffsetDateTime.class).toInstant();
                Instant recordedUntil = rs.getObject("recorded_until") == null ? null : rs.getObject("recorded_until", OffsetDateTime.class).toInstant();
                boolean invalidatedWithinSnapshot = recordedUntil != null
                    && (snapshotCutoff == null || !recordedUntil.isAfter(snapshotCutoff));

                fact.addProperty(provGeneratedAt, model.createTypedLiteral(recordedAt.toString(), stampType));
                if (invalidatedWithinSnapshot) {
                    fact.addProperty(provInvalidatedAt, model.createTypedLiteral(recordedUntil.toString(), stampType));
                }
                String cs = rs.getString("source_changeset");
                if (cs != null && !cs.isBlank()) {
                    String csIri = cs.matches("^[A-Za-z][A-Za-z0-9+.-]*:[^\\s<>\"{}|\\\\^`]+$")
                        ? cs
                        : "urn:changeset:" + java.net.URLEncoder.encode(cs, StandardCharsets.UTF_8).replace("+", "%20");
                    Resource csResource = model.createResource(csIri);
                    csResource.addProperty(RDF.type, provActivityClass);
                    fact.addProperty(provWasGeneratedBy, csResource);
                }
                String rev = rs.getString("revision");
                if (rev != null && !rev.isBlank()) {
                    fact.addProperty(revisionProp, rev);
                }
                String sup = rs.getString("superseded_by");
                if (sup != null && !sup.isBlank() && invalidatedWithinSnapshot) {
                    fact.addProperty(supersededByProp, model.createResource(sup));
                }

                Resource interval = model.createResource();
                interval.addProperty(RDF.type, timeIntervalClass);
                Resource beginNode = model.createResource();
                beginNode.addProperty(RDF.type, timeInstantClass);
                beginNode.addProperty(timeInXsdStamp, model.createTypedLiteral(validFrom.toString(), stampType));
                interval.addProperty(timeHasBeginning, beginNode);
                if (validUntil != null) {
                    Resource endNode = model.createResource();
                    endNode.addProperty(RDF.type, timeInstantClass);
                    endNode.addProperty(timeInXsdStamp, model.createTypedLiteral(validUntil.toString(), stampType));
                    interval.addProperty(timeHasEnd, endNode);
                }
                fact.addProperty(timeHasTime, interval);
            },
            params
        );

        if (count[0] == 0) {
            String empty = "@prefix rdf: <" + RDF.uri + "> .\n"
                + "@prefix xsd: <" + XSD.NS + "> .\n"
                + "@prefix prov: <" + PROV_NS + "> .\n"
                + "@prefix time: <" + TIME_NS + "> .\n"
                + "@prefix ontogate: <" + ONTOGATE_BT_NS + "> .\n"
                + "# No bi-temporal ABox assertions recorded for this project yet.\n";
            return empty.getBytes(StandardCharsets.UTF_8);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RDFDataMgr.write(out, model, Lang.TURTLE);
        return out.toByteArray();
    }
}
