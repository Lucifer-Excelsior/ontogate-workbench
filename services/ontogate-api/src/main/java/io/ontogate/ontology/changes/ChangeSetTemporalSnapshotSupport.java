// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;

import io.ontogate.ontology.project.OntologyImportService;
import io.ontogate.ontology.project.RdfCanonicalizer;
import io.ontogate.ontology.temporal.ABoxTimelineService;
import io.ontogate.ontology.temporal.FactValidityWindow;

/**
 * Order-independent flat-TDB2 snapshot projection for bi-temporal property characteristics
 * ({@code owl:FunctionalProperty}, {@code owl:InverseFunctionalProperty}, {@code owl:AsymmetricProperty},
 * and {@code owl:propertyDisjointWith}/{@code owl:AllDisjointProperties}) and post-rewrite bounded eviction.
 */
final class ChangeSetTemporalSnapshotSupport {
    private ChangeSetTemporalSnapshotSupport() {}

    private record PredicateFamilies(Set<String> forward, Set<String> inverse) {
        static final PredicateFamilies EMPTY = new PredicateFamilies(Set.of(), Set.of());
    }

    private static PredicateFamilies buildPredicateFamilies(
        String pred,
        RdfCanonicalizer.PropertyRelationClosure propRel,
        Set<String> directFwdConstrained,
        Set<String> directInvConstrained
    ) {
        Set<String> sharedFwd = new HashSet<>();
        for (String sup : propRel.forwardOf(pred)) {
            if (directFwdConstrained.contains(sup)) sharedFwd.add(sup);
        }
        Set<String> sharedInv = new HashSet<>();
        for (String inv : propRel.inverseOf(pred)) {
            if (directInvConstrained.contains(inv)) sharedInv.add(inv);
        }
        Set<String> fwdFamily = new HashSet<>();
        fwdFamily.add(pred);
        fwdFamily.addAll(sharedFwd);
        Set<String> invFamily = new HashSet<>(sharedInv);
        for (String q : propRel.allKnownProperties()) {
            boolean fwdMatch = propRel.forwardOf(q).stream().anyMatch(sharedFwd::contains)
                || propRel.inverseOf(q).stream().anyMatch(sharedInv::contains);
            if (fwdMatch) fwdFamily.add(q);
            boolean invMatch = propRel.inverseOf(q).stream().anyMatch(sharedFwd::contains)
                || propRel.forwardOf(q).stream().anyMatch(sharedInv::contains);
            if (invMatch) invFamily.add(q);
        }
        return new PredicateFamilies(fwdFamily, invFamily);
    }

    private static List<String[]> collectDisjointPropertyPairs(Model ontology) {
        List<String[]> pairs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        ontology.listStatements(null, OWL2.propertyDisjointWith, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String a = st.getSubject().getURI();
                String b = st.getObject().asResource().getURI();
                String k = a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
                if (seen.add(k)) pairs.add(new String[]{a, b});
            }
        });
        ontology.listSubjectsWithProperty(RDF.type, OWL2.AllDisjointProperties).forEachRemaining(adp -> {
            Statement membersStmt = ontology.getProperty(adp, OWL2.members);
            if (membersStmt == null) return;
            List<String> members = new ArrayList<>();
            Set<Resource> visited = new HashSet<>();
            RDFNode cur = membersStmt.getObject();
            while (cur != null && cur.isResource() && !RDF.nil.equals(cur) && members.size() < 4096) {
                Resource cell = cur.asResource();
                if (!visited.add(cell)) break;
                Statement first = ontology.getProperty(cell, RDF.first);
                if (first != null && first.getObject().isURIResource()) {
                    members.add(first.getObject().asResource().getURI());
                }
                Statement rest = ontology.getProperty(cell, RDF.rest);
                cur = rest == null ? null : rest.getObject();
            }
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

    private static PredicateFamilies buildDisjointFamilies(
        String pred,
        RdfCanonicalizer.PropertyRelationClosure propRel,
        List<String[]> disjointPairs
    ) {
        if (disjointPairs == null || disjointPairs.isEmpty()) return PredicateFamilies.EMPTY;
        Set<String> predFwd = propRel.forwardOf(pred);
        Set<String> predInv = propRel.inverseOf(pred);
        Set<String> targetFwd = new HashSet<>();
        Set<String> targetInv = new HashSet<>();
        Set<String> candidates = new HashSet<>(propRel.allKnownProperties());
        for (String[] pair : disjointPairs) {
            if (pair[0].equals(pair[1])) continue;
            candidates.add(pair[0]);
            candidates.add(pair[1]);
            if (predFwd.contains(pair[0])) targetFwd.add(pair[1]);
            if (predFwd.contains(pair[1])) targetFwd.add(pair[0]);
            if (predInv.contains(pair[0])) targetInv.add(pair[1]);
            if (predInv.contains(pair[1])) targetInv.add(pair[0]);
        }
        if (targetFwd.isEmpty() && targetInv.isEmpty()) return PredicateFamilies.EMPTY;
        Set<String> fwdFamily = new HashSet<>();
        Set<String> invFamily = new HashSet<>();
        for (String q : candidates) {
            Set<String> qFwd = propRel.forwardOf(q);
            Set<String> qInv = propRel.inverseOf(q);
            if (qFwd.stream().anyMatch(targetFwd::contains) || qInv.stream().anyMatch(targetInv::contains)) {
                fwdFamily.add(q);
            }
            if (qInv.stream().anyMatch(targetFwd::contains) || qFwd.stream().anyMatch(targetInv::contains)) {
                invFamily.add(q);
            }
        }
        return (fwdFamily.isEmpty() && invFamily.isEmpty()) ? PredicateFamilies.EMPTY : new PredicateFamilies(fwdFamily, invFamily);
    }

    static Set<ABoxTimelineService.FactKey> adjustFunctionalSnapshot(
        ABoxTimelineService timeline,
        String projectId, Model ontology, List<FactValidityWindow> windows,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> rewriteMap
    ) {
        Set<ABoxTimelineService.FactKey> preserved = new HashSet<>();
        RdfCanonicalizer.PropertyRelationClosure propRel = RdfCanonicalizer.computePropertyRelationClosure(ontology);
        Set<String> directFunctional = new HashSet<>();
        Set<String> directInverseFunctional = new HashSet<>();
        Set<String> directIrreflexive = new HashSet<>();
        Set<String> directAsymmetric = new HashSet<>();
        ChangeSetService.collectPropertyCharacteristics(
            ontology, directFunctional, directInverseFunctional, directIrreflexive, directAsymmetric
        );
        List<String[]> disjointPairs = collectDisjointPropertyPairs(ontology);

        Set<String> functionalProps = new HashSet<>(directFunctional);
        Set<String> inverseFunctionalProps = new HashSet<>(directInverseFunctional);
        Set<String> irreflexiveProps = new HashSet<>(directIrreflexive);
        Set<String> asymmetricProps = new HashSet<>(directAsymmetric);
        ChangeSetService.propagateCharacteristicsToSubproperties(
            propRel, functionalProps, inverseFunctionalProps, irreflexiveProps, asymmetricProps
        );

        Map<String, String> sameAsRep = OntologyImportService.buildUriSameAsRepresentatives(ontology);
        Map<String, Set<String>> sameAsGroups = buildSameAsGroups(sameAsRep);

        for (FactValidityWindow window : windows) {
            boolean isFunc = functionalProps.contains(window.predicate());
            boolean isInvFunc = "RESOURCE".equals(window.objectKind()) && inverseFunctionalProps.contains(window.predicate());
            boolean isAsym = "RESOURCE".equals(window.objectKind()) && asymmetricProps.contains(window.predicate());
            PredicateFamilies disjFamilies = buildDisjointFamilies(window.predicate(), propRel, disjointPairs);
            boolean hasDisj = !disjFamilies.forward().isEmpty() || !disjFamilies.inverse().isEmpty();
            if (!isFunc && !isInvFunc && !isAsym && !hasDisj) continue;

            Statement incomingStmt = ChangeSetService.statementForWindow(ontology, window);
            if (incomingStmt == null) continue;
            Node incomingNode = incomingStmt.getObject().asNode();

            PredicateFamilies funcFamilies = isFunc
                ? buildPredicateFamilies(window.predicate(), propRel, directFunctional, directInverseFunctional)
                : PredicateFamilies.EMPTY;
            PredicateFamilies ifpFamilies = isInvFunc
                ? buildPredicateFamilies(window.predicate(), propRel, directInverseFunctional, directFunctional)
                : PredicateFamilies.EMPTY;
            PredicateFamilies asymFamilies = isAsym
                ? buildPredicateFamilies(window.predicate(), propRel, directAsymmetric, directAsymmetric)
                : PredicateFamilies.EMPTY;

            boolean supersededByFunc = isFunc && window.validUntil() != null
                && isWindowSuperseded(timeline, projectId, ontology, window, incomingNode, funcFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
            boolean supersededByInvFunc = isInvFunc && window.validUntil() != null
                && isInverseFunctionalWindowSuperseded(timeline, projectId, window, ifpFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
            boolean supersededByAsym = isAsym && window.validUntil() != null
                && isAsymmetricWindowSuperseded(timeline, projectId, window, asymFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
            boolean supersededByDisj = hasDisj && window.validUntil() != null
                && isDisjointPropertyWindowSuperseded(timeline, projectId, ontology, window, incomingNode, disjFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);

            if (supersededByFunc || supersededByInvFunc || supersededByAsym || supersededByDisj) {
                boolean hasUnsupersededRecurringSameFact = windows.stream().anyMatch(other -> {
                    if (other == window
                        || !window.subject().equals(other.subject())
                        || !window.predicate().equals(other.predicate())) {
                        return false;
                    }
                    Statement otherStmt = ChangeSetService.statementForWindow(ontology, other);
                    if (otherStmt == null || !ABoxTimelineService.nodesValueEqual(otherStmt.getObject().asNode(), incomingNode)) return false;
                    if (other.validUntil() == null) return true;
                    boolean otherSupFunc = isFunc && isWindowSuperseded(timeline, projectId, ontology, other, otherStmt.getObject().asNode(), funcFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
                    boolean otherSupInv = isInvFunc && isInverseFunctionalWindowSuperseded(timeline, projectId, other, ifpFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
                    boolean otherSupAsym = isAsym && isAsymmetricWindowSuperseded(timeline, projectId, other, asymFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
                    boolean otherSupDisj = hasDisj && isDisjointPropertyWindowSuperseded(timeline, projectId, ontology, other, otherStmt.getObject().asNode(), disjFamilies, windows, retractedFacts, sameAsRep, sameAsGroups);
                    return !(otherSupFunc || otherSupInv || otherSupAsym || otherSupDisj);
                });
                if (!hasUnsupersededRecurringSameFact && ontology.contains(incomingStmt)) {
                    ontology.remove(incomingStmt);
                }
                preserved.add(ABoxTimelineService.FactKey.of(window));
                continue;
            }

            if (window.validFrom() != null) {
                List<Statement> expiredPriors = new ArrayList<>();
                if (isFunc) {
                    for (String peerSubjUri : sameAsPeers(window.subject(), sameAsRep, sameAsGroups)) {
                        Resource peerRes = ontology.createResource(peerSubjUri);
                        ontology.listStatements(peerRes, null, (RDFNode) null).forEachRemaining(existing -> {
                            String exPred = existing.getPredicate().getURI();
                            if (!funcFamilies.forward().contains(exPred)) return;
                            if (exPred.equals(window.predicate())
                                && sameNodeOrAlias(existing.getObject().asNode(), incomingNode, sameAsRep)) {
                                return;
                            }
                            if (timeline.hasExpiredDisjointPrior(projectId, peerSubjUri, exPred,
                                    existing.getObject().asNode(), window.validFrom())) {
                                expiredPriors.add(existing);
                            }
                        });
                        if (!funcFamilies.inverse().isEmpty()) {
                            ontology.listStatements(null, null, peerRes).forEachRemaining(existing -> {
                                if (!existing.getSubject().isURIResource()) return;
                                String exPred = existing.getPredicate().getURI();
                                if (!funcFamilies.inverse().contains(exPred)) return;
                                if (incomingNode.isURI()
                                    && sameAlias(existing.getSubject().getURI(), incomingNode.getURI(), sameAsRep)) {
                                    return;
                                }
                                if (timeline.hasExpiredDisjointPrior(projectId, existing.getSubject().getURI(), exPred,
                                        peerRes.asNode(), window.validFrom())) {
                                    expiredPriors.add(existing);
                                }
                            });
                        }
                    }
                }
                if (isInvFunc) {
                    for (String peerObjUri : sameAsPeers(window.objectValue(), sameAsRep, sameAsGroups)) {
                        Resource peerObjRes = ontology.createResource(peerObjUri);
                        ontology.listStatements(null, null, peerObjRes).forEachRemaining(existing -> {
                            if (!existing.getSubject().isURIResource()
                                || sameAlias(existing.getSubject().getURI(), window.subject(), sameAsRep)) {
                                return;
                            }
                            String exPred = existing.getPredicate().getURI();
                            if (!ifpFamilies.forward().contains(exPred)) return;
                            if (timeline.hasExpiredDisjointPrior(projectId, existing.getSubject().getURI(), exPred,
                                    existing.getObject().asNode(), window.validFrom())) {
                                expiredPriors.add(existing);
                            }
                        });
                        if (!ifpFamilies.inverse().isEmpty()) {
                            ontology.listStatements(peerObjRes, null, (RDFNode) null).forEachRemaining(existing -> {
                                String exPred = existing.getPredicate().getURI();
                                if (!ifpFamilies.inverse().contains(exPred)) return;
                                if (existing.getObject().isURIResource()
                                    && sameAlias(existing.getObject().asResource().getURI(), window.subject(), sameAsRep)) {
                                    return;
                                }
                                if (timeline.hasExpiredDisjointPrior(projectId, peerObjUri, exPred,
                                        existing.getObject().asNode(), window.validFrom())) {
                                    expiredPriors.add(existing);
                                }
                            });
                        }
                    }
                }
                if (isAsym && !sameAlias(window.subject(), window.objectValue(), sameAsRep)) {
                    for (String peerSubjUri : sameAsPeers(window.subject(), sameAsRep, sameAsGroups)) {
                        Resource peerSubjRes = ontology.createResource(peerSubjUri);
                        for (String peerObjUri : sameAsPeers(window.objectValue(), sameAsRep, sameAsGroups)) {
                            Resource peerObjRes = ontology.createResource(peerObjUri);
                            ontology.listStatements(peerObjRes, null, peerSubjRes).forEachRemaining(existing -> {
                                String exPred = existing.getPredicate().getURI();
                                if (!asymFamilies.forward().contains(exPred)) return;
                                if (timeline.hasExpiredDisjointPrior(projectId, peerObjUri, exPred,
                                        peerSubjRes.asNode(), window.validFrom())) {
                                    expiredPriors.add(existing);
                                }
                            });
                            if (!asymFamilies.inverse().isEmpty()) {
                                ontology.listStatements(peerSubjRes, null, peerObjRes).forEachRemaining(existing -> {
                                    String exPred = existing.getPredicate().getURI();
                                    if (!asymFamilies.inverse().contains(exPred)) return;
                                    if (timeline.hasExpiredDisjointPrior(projectId, peerSubjUri, exPred,
                                            peerObjRes.asNode(), window.validFrom())) {
                                        expiredPriors.add(existing);
                                    }
                                });
                            }
                        }
                    }
                }
                if (hasDisj) {
                    for (String peerSubjUri : sameAsPeers(window.subject(), sameAsRep, sameAsGroups)) {
                        Resource peerRes = ontology.createResource(peerSubjUri);
                        ontology.listStatements(peerRes, null, (RDFNode) null).forEachRemaining(existing -> {
                            String exPred = existing.getPredicate().getURI();
                            if (!disjFamilies.forward().contains(exPred)) return;
                            if (!sameNodeOrAlias(existing.getObject().asNode(), incomingNode, sameAsRep)) return;
                            if (timeline.hasExpiredDisjointPrior(projectId, peerSubjUri, exPred,
                                    existing.getObject().asNode(), window.validFrom())) {
                                expiredPriors.add(existing);
                            }
                        });
                    }
                    if (!disjFamilies.inverse().isEmpty() && incomingNode.isURI()) {
                        for (String peerObjUri : sameAsPeers(incomingNode.getURI(), sameAsRep, sameAsGroups)) {
                            Resource peerObjRes = ontology.createResource(peerObjUri);
                            ontology.listStatements(peerObjRes, null, (RDFNode) null).forEachRemaining(existing -> {
                                String exPred = existing.getPredicate().getURI();
                                if (!disjFamilies.inverse().contains(exPred)) return;
                                if (!existing.getObject().isURIResource()
                                    || !sameAlias(existing.getObject().asResource().getURI(), window.subject(), sameAsRep)) {
                                    return;
                                }
                                if (timeline.hasExpiredDisjointPrior(projectId, peerObjUri, exPred,
                                        existing.getObject().asNode(), window.validFrom())) {
                                    expiredPriors.add(existing);
                                }
                            });
                        }
                    }
                }
                for (Statement expired : expiredPriors) {
                    ontology.remove(expired);
                    preserved.add(ABoxTimelineService.FactKey.of(expired));
                }
            }
        }
        if (rewriteMap != null && !rewriteMap.isEmpty()) {
            evictSupersededRewrittenFlatTriples(
                timeline, projectId, ontology, rewriteMap, windows, retractedFacts, propRel,
                directFunctional, directInverseFunctional, directAsymmetric, disjointPairs,
                sameAsRep, preserved
            );
        }
        return preserved;
    }

    private static boolean isDisjointPropertyWindowSuperseded(
        ABoxTimelineService timeline,
        String projectId, Model ontology, FactValidityWindow window, Node windowNode, PredicateFamilies families,
        List<FactValidityWindow> windows, List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> sameAsRep, Map<String, Set<String>> sameAsGroups
    ) {
        if (window.validUntil() == null) return false;
        boolean hasInBatchNewer = windows.stream().anyMatch(other -> {
            if (other == window || other.validFrom() == null || other.validFrom().isBefore(window.validUntil())) {
                return false;
            }
            if (sameAlias(window.subject(), other.subject(), sameAsRep) && families.forward().contains(other.predicate())) {
                Statement otherStmt = ChangeSetService.statementForWindow(ontology, other);
                if (otherStmt != null && sameNodeOrAlias(otherStmt.getObject().asNode(), windowNode, sameAsRep)) {
                    return true;
                }
            }
            return !families.inverse().isEmpty()
                && windowNode.isURI()
                && "RESOURCE".equals(other.objectKind())
                && families.inverse().contains(other.predicate())
                && sameAlias(windowNode.getURI(), other.subject(), sameAsRep)
                && sameAlias(window.subject(), other.objectValue(), sameAsRep);
        });
        if (hasInBatchNewer) return true;
        for (String peerSubjUri : sameAsPeers(window.subject(), sameAsRep, sameAsGroups)) {
            if (!families.forward().isEmpty()) {
                if (windowNode.isURI()) {
                    for (String peerObjUri : sameAsPeers(windowNode.getURI(), sameAsRep, sameAsGroups)) {
                        if (timeline.hasNewerDisjointActiveMatchingFact(
                                projectId, peerSubjUri, families.forward(), NodeFactory.createURI(peerObjUri), window.validUntil(), retractedFacts)) {
                            return true;
                        }
                    }
                } else if (timeline.hasNewerDisjointActiveMatchingFact(
                        projectId, peerSubjUri, families.forward(), windowNode, window.validUntil(), retractedFacts)) {
                    return true;
                }
            }
            if (!families.inverse().isEmpty() && windowNode.isURI()) {
                for (String peerObjUri : sameAsPeers(windowNode.getURI(), sameAsRep, sameAsGroups)) {
                    if (timeline.hasNewerDisjointActiveMatchingFact(
                            projectId, peerObjUri, families.inverse(), NodeFactory.createURI(peerSubjUri), window.validUntil(), retractedFacts)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void evictSupersededRewrittenFlatTriples(
        ABoxTimelineService timeline,
        String projectId,
        Model ontology,
        Map<String, String> rewriteMap,
        List<FactValidityWindow> incomingWindows,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        RdfCanonicalizer.PropertyRelationClosure propRel,
        Set<String> directFunctional,
        Set<String> directInverseFunctional,
        Set<String> directAsymmetric,
        List<String[]> disjointPairs,
        Map<String, String> sameAsRep,
        Set<ABoxTimelineService.FactKey> preserved
    ) {
        if (directFunctional.isEmpty() && directInverseFunctional.isEmpty()
            && directAsymmetric.isEmpty() && disjointPairs.isEmpty()) {
            return;
        }
        List<FactValidityWindow> activeRows = timeline.listActiveTimelineFacts(projectId);
        List<FactValidityWindow> inBatch = incomingWindows == null ? List.of() : incomingWindows;
        if (activeRows.isEmpty() && inBatch.isEmpty()) return;
        List<ABoxTimelineService.RetractedFact> retracted = retractedFacts == null ? List.of() : retractedFacts;

        record TimedFactBounds(boolean allBounded, Instant earliestStart, Instant latestEnd) {}
        Map<String, List<FactValidityWindow>> rowsByTriple = new HashMap<>();
        for (FactValidityWindow row : activeRows) {
            Node origNode = RdfCanonicalizer.canonicalizeNode(nodeForWindow(row));
            boolean origRetracted = retracted.stream().anyMatch(rf ->
                rf.subject().equals(row.subject())
                    && rf.predicate().equals(row.predicate())
                    && ABoxTimelineService.nodesValueEqual(rf.node(), origNode)
                    && rf.matchesWindow(row.validFrom(), row.validUntil()));
            if (origRetracted) continue;

            String newSubj = rewriteMap.getOrDefault(row.subject(), row.subject());
            String newPred = rewriteMap.getOrDefault(row.predicate(), row.predicate());
            String newVal = "RESOURCE".equals(row.objectKind())
                ? rewriteMap.getOrDefault(row.objectValue(), row.objectValue())
                : row.objectValue();
            Node newNode = ("RESOURCE".equals(row.objectKind()) && !newVal.equals(row.objectValue()))
                ? NodeFactory.createURI(newVal)
                : origNode;
            if (!newSubj.equals(row.subject()) || !newPred.equals(row.predicate()) || !newVal.equals(row.objectValue())) {
                boolean rwRetracted = retracted.stream().anyMatch(rf ->
                    rf.subject().equals(newSubj)
                        && rf.predicate().equals(newPred)
                        && ABoxTimelineService.nodesValueEqual(rf.node(), newNode)
                        && rf.matchesWindow(row.validFrom(), row.validUntil()));
                if (rwRetracted) continue;
            }
            String key = newSubj + "\0" + newPred + "\0" + ABoxTimelineService.valueSpaceKey(newNode);
            rowsByTriple.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        for (FactValidityWindow w : inBatch) {
            Node n = RdfCanonicalizer.canonicalizeNode(nodeForWindow(w));
            String key = w.subject() + "\0" + w.predicate() + "\0" + ABoxTimelineService.valueSpaceKey(n);
            rowsByTriple.computeIfAbsent(key, k -> new ArrayList<>()).add(w);
        }
        if (rowsByTriple.isEmpty()) return;

        record FlatTimedFact(Statement stmt, String subj, String pred, Node objNode, TimedFactBounds bounds) {}
        List<FlatTimedFact> flatFacts = new ArrayList<>();
        ontology.listStatements().forEachRemaining(st -> {
            if (!st.getSubject().isURIResource()) return;
            RDFNode obj = st.getObject();
            if (!obj.isURIResource() && !obj.isLiteral()) return;
            String s = st.getSubject().getURI();
            String p = st.getPredicate().getURI();
            Node n = RdfCanonicalizer.canonicalizeNode(obj.asNode());
            String key = s + "\0" + p + "\0" + ABoxTimelineService.valueSpaceKey(n);
            List<FactValidityWindow> matched = rowsByTriple.get(key);
            if (matched == null || matched.isEmpty()) return;
            boolean allBounded = true;
            Instant earliest = null;
            Instant latestEnd = null;
            for (FactValidityWindow w : matched) {
                Instant vf = w.validFrom() != null ? w.validFrom() : Instant.EPOCH;
                if (earliest == null || vf.isBefore(earliest)) earliest = vf;
                if (w.validUntil() == null) {
                    allBounded = false;
                } else if (latestEnd == null || w.validUntil().isAfter(latestEnd)) {
                    latestEnd = w.validUntil();
                }
            }
            flatFacts.add(new FlatTimedFact(st, s, p, n, new TimedFactBounds(allBounded, earliest, allBounded ? latestEnd : null)));
        });
        if (flatFacts.size() < 2) return;

        List<Statement> toEvict = new ArrayList<>();
        for (FlatTimedFact cand : flatFacts) {
            if (!cand.bounds().allBounded() || cand.bounds().latestEnd() == null) continue;
            PredicateFamilies funcFam = buildPredicateFamilies(cand.pred(), propRel, directFunctional, directInverseFunctional);
            PredicateFamilies ifpFam = cand.objNode().isURI()
                ? buildPredicateFamilies(cand.pred(), propRel, directInverseFunctional, directFunctional)
                : PredicateFamilies.EMPTY;
            PredicateFamilies asymFam = cand.objNode().isURI()
                ? buildPredicateFamilies(cand.pred(), propRel, directAsymmetric, directAsymmetric)
                : PredicateFamilies.EMPTY;
            PredicateFamilies disjFam = buildDisjointFamilies(cand.pred(), propRel, disjointPairs);

            boolean superseded = false;
            for (FlatTimedFact other : flatFacts) {
                if (other == cand) continue;
                if (other.bounds().earliestStart().isBefore(cand.bounds().latestEnd())) continue;

                boolean funcClash = (!funcFam.forward().isEmpty()
                        && sameAlias(cand.subj(), other.subj(), sameAsRep)
                        && funcFam.forward().contains(other.pred())
                        && !(cand.pred().equals(other.pred()) && sameNodeOrAlias(cand.objNode(), other.objNode(), sameAsRep)))
                    || (!funcFam.inverse().isEmpty()
                        && other.objNode().isURI()
                        && funcFam.inverse().contains(other.pred())
                        && sameAlias(cand.subj(), other.objNode().getURI(), sameAsRep)
                        && !(cand.objNode().isURI() && sameAlias(other.subj(), cand.objNode().getURI(), sameAsRep)));

                boolean ifpClash = cand.objNode().isURI() && (
                    (!ifpFam.forward().isEmpty()
                        && other.objNode().isURI()
                        && ifpFam.forward().contains(other.pred())
                        && sameAlias(cand.objNode().getURI(), other.objNode().getURI(), sameAsRep)
                        && !sameAlias(cand.subj(), other.subj(), sameAsRep))
                    || (!ifpFam.inverse().isEmpty()
                        && ifpFam.inverse().contains(other.pred())
                        && sameAlias(cand.objNode().getURI(), other.subj(), sameAsRep)
                        && !(other.objNode().isURI() && sameAlias(cand.subj(), other.objNode().getURI(), sameAsRep)))
                );

                boolean asymClash = cand.objNode().isURI() && other.objNode().isURI()
                    && !sameAlias(cand.subj(), cand.objNode().getURI(), sameAsRep) && (
                    (!asymFam.forward().isEmpty()
                        && asymFam.forward().contains(other.pred())
                        && sameAlias(cand.subj(), other.objNode().getURI(), sameAsRep)
                        && sameAlias(cand.objNode().getURI(), other.subj(), sameAsRep))
                    || (!asymFam.inverse().isEmpty()
                        && asymFam.inverse().contains(other.pred())
                        && sameAlias(cand.subj(), other.subj(), sameAsRep)
                        && sameAlias(cand.objNode().getURI(), other.objNode().getURI(), sameAsRep))
                );

                boolean disjClash = (!disjFam.forward().isEmpty()
                        && disjFam.forward().contains(other.pred())
                        && sameAlias(cand.subj(), other.subj(), sameAsRep)
                        && sameNodeOrAlias(cand.objNode(), other.objNode(), sameAsRep))
                    || (!disjFam.inverse().isEmpty()
                        && cand.objNode().isURI()
                        && other.objNode().isURI()
                        && disjFam.inverse().contains(other.pred())
                        && sameAlias(cand.objNode().getURI(), other.subj(), sameAsRep)
                        && sameAlias(cand.subj(), other.objNode().getURI(), sameAsRep));

                if (funcClash || ifpClash || asymClash || disjClash) {
                    superseded = true;
                    break;
                }
            }
            if (superseded) {
                toEvict.add(cand.stmt());
            }
        }
        for (Statement st : toEvict) {
            ontology.remove(st);
            preserved.add(ABoxTimelineService.FactKey.of(st));
        }
    }

    private static Node nodeForWindow(FactValidityWindow w) {
        if ("RESOURCE".equals(w.objectKind())) {
            return NodeFactory.createURI(w.objectValue());
        }
        if (w.objectLang() != null && !w.objectLang().isBlank()) {
            return NodeFactory.createLiteralLang(w.objectValue(), w.objectLang());
        }
        if (w.objectDatatype() != null && !w.objectDatatype().isBlank()) {
            return NodeFactory.createLiteralDT(w.objectValue(), TypeMapper.getInstance().getSafeTypeByName(w.objectDatatype()));
        }
        return NodeFactory.createLiteralString(w.objectValue());
    }

    private static Map<String, Set<String>> buildSameAsGroups(Map<String, String> sameAsRep) {
        if (sameAsRep == null || sameAsRep.isEmpty()) return Map.of();
        Map<String, Set<String>> groups = new HashMap<>();
        for (var entry : sameAsRep.entrySet()) {
            groups.computeIfAbsent(entry.getValue(), k -> new LinkedHashSet<>()).add(entry.getKey());
        }
        return groups;
    }

    private static Set<String> sameAsPeers(String uri, Map<String, String> sameAsRep, Map<String, Set<String>> sameAsGroups) {
        if (sameAsRep == null || sameAsRep.isEmpty()) return Set.of(uri);
        String rep = sameAsRep.get(uri);
        if (rep == null) return Set.of(uri);
        return sameAsGroups.getOrDefault(rep, Set.of(uri));
    }

    private static boolean sameAlias(String a, String b, Map<String, String> sameAsRep) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        if (sameAsRep == null || sameAsRep.isEmpty()) return false;
        return sameAsRep.getOrDefault(a, a).equals(sameAsRep.getOrDefault(b, b));
    }

    private static boolean sameNodeOrAlias(Node a, Node b, Map<String, String> sameAsRep) {
        if (ABoxTimelineService.nodesValueEqual(a, b)) return true;
        if (sameAsRep == null || sameAsRep.isEmpty()) return false;
        return a != null && b != null && a.isURI() && b.isURI()
            && sameAlias(a.getURI(), b.getURI(), sameAsRep);
    }

    private static boolean isInverseFunctionalWindowSuperseded(
        ABoxTimelineService timeline,
        String projectId, FactValidityWindow window, PredicateFamilies families, List<FactValidityWindow> windows,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> sameAsRep, Map<String, Set<String>> sameAsGroups
    ) {
        if (window.validUntil() == null || !"RESOURCE".equals(window.objectKind())) return false;
        boolean hasInBatchNewer = windows.stream().anyMatch(other -> {
            if (other == window || other.validFrom() == null || other.validFrom().isBefore(window.validUntil())) {
                return false;
            }
            boolean forwardMatch = "RESOURCE".equals(other.objectKind())
                && families.forward().contains(other.predicate())
                && sameAlias(window.objectValue(), other.objectValue(), sameAsRep)
                && !sameAlias(window.subject(), other.subject(), sameAsRep);
            if (forwardMatch) return true;
            return !families.inverse().isEmpty()
                && families.inverse().contains(other.predicate())
                && sameAlias(window.objectValue(), other.subject(), sameAsRep)
                && !("RESOURCE".equals(other.objectKind()) && sameAlias(window.subject(), other.objectValue(), sameAsRep));
        });
        if (hasInBatchNewer) return true;
        for (String peerObjUri : sameAsPeers(window.objectValue(), sameAsRep, sameAsGroups)) {
            if (timeline.hasNewerDisjointActiveInverseFact(
                    projectId, window.subject(), families.forward(), peerObjUri, window.validUntil(), retractedFacts)) {
                return true;
            }
            if (!families.inverse().isEmpty() && timeline.hasNewerDisjointActiveFact(
                    projectId, peerObjUri, null, families.inverse(),
                    NodeFactory.createURI(window.subject()), window.validUntil(), retractedFacts)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAsymmetricWindowSuperseded(
        ABoxTimelineService timeline,
        String projectId, FactValidityWindow window, PredicateFamilies families, List<FactValidityWindow> windows,
        List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> sameAsRep, Map<String, Set<String>> sameAsGroups
    ) {
        if (window.validUntil() == null || !"RESOURCE".equals(window.objectKind())) return false;
        boolean hasInBatchNewer = windows.stream().anyMatch(other -> {
            if (other == window
                || !"RESOURCE".equals(other.objectKind())
                || other.validFrom() == null
                || other.validFrom().isBefore(window.validUntil())) {
                return false;
            }
            boolean forwardMatch = families.forward().contains(other.predicate())
                && sameAlias(window.subject(), other.objectValue(), sameAsRep)
                && sameAlias(window.objectValue(), other.subject(), sameAsRep);
            if (forwardMatch) return true;
            return !families.inverse().isEmpty()
                && families.inverse().contains(other.predicate())
                && sameAlias(window.subject(), other.subject(), sameAsRep)
                && sameAlias(window.objectValue(), other.objectValue(), sameAsRep);
        });
        if (hasInBatchNewer) return true;
        Set<String> subjPeers = sameAsPeers(window.subject(), sameAsRep, sameAsGroups);
        Set<String> objPeers = sameAsPeers(window.objectValue(), sameAsRep, sameAsGroups);
        for (String peerSubj : subjPeers) {
            for (String peerObj : objPeers) {
                if (timeline.hasNewerDisjointActiveReverseFact(
                        projectId, peerSubj, families.forward(), peerObj, window.validUntil(), retractedFacts)) {
                    return true;
                }
                if (!families.inverse().isEmpty() && timeline.hasNewerDisjointActiveReverseFact(
                        projectId, peerObj, families.inverse(), peerSubj, window.validUntil(), retractedFacts)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isWindowSuperseded(
        ABoxTimelineService timeline,
        String projectId, Model ontology, FactValidityWindow window, Node windowNode, PredicateFamilies families,
        List<FactValidityWindow> windows, List<ABoxTimelineService.RetractedFact> retractedFacts,
        Map<String, String> sameAsRep, Map<String, Set<String>> sameAsGroups
    ) {
        if (window.validUntil() == null) return false;
        boolean hasInBatchNewer = windows.stream().anyMatch(other -> {
            if (other == window || other.validFrom() == null || other.validFrom().isBefore(window.validUntil())) {
                return false;
            }
            if (sameAlias(window.subject(), other.subject(), sameAsRep) && families.forward().contains(other.predicate())) {
                Statement otherStmt = ChangeSetService.statementForWindow(ontology, other);
                if (otherStmt != null && (!window.predicate().equals(other.predicate()) || !sameNodeOrAlias(otherStmt.getObject().asNode(), windowNode, sameAsRep))) {
                    return true;
                }
            }
            return !families.inverse().isEmpty()
                && "RESOURCE".equals(other.objectKind())
                && families.inverse().contains(other.predicate())
                && sameAlias(window.subject(), other.objectValue(), sameAsRep)
                && !(windowNode.isURI() && sameAlias(other.subject(), windowNode.getURI(), sameAsRep));
        });
        if (hasInBatchNewer) return true;
        String excludedSubj = windowNode.isURI() ? windowNode.getURI() : "";
        for (String peerSubjUri : sameAsPeers(window.subject(), sameAsRep, sameAsGroups)) {
            if (timeline.hasNewerDisjointActiveFact(
                    projectId, peerSubjUri, window.predicate(), families.forward(), windowNode, window.validUntil(), retractedFacts)) {
                return true;
            }
            if (!families.inverse().isEmpty() && timeline.hasNewerDisjointActiveInverseFact(
                    projectId, excludedSubj, families.inverse(), peerSubjUri, window.validUntil(), retractedFacts)) {
                return true;
            }
        }
        return false;
    }
}
