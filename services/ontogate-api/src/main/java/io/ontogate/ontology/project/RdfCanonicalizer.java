// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.sparql.util.FmtUtils;
import org.apache.jena.tdb2.store.NodeId;
import org.apache.jena.tdb2.store.NodeIdInline;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared RDF 1.1 canonicalization and graph-hygiene utilities:
 * <ul>
 *   <li>XSD / TDB2 inline literal canonicalization (including XSD {@code dateTime} / {@code dateTimeStamp}
 *       UTC value-space normalization before TDB2 inline packing) so in-memory Jena graphs, TDB2 revisions,
 *       and PostgreSQL {@code abox_fact_timeline} rows share identical lexical forms;</li>
 *   <li>Automorphism-invariant blank-node Weisfeiler-Lehman + bounded Individualization-and-Refinement
 *       (W3C RDFC-1.0 principle) so RDF-isomorphic graphs — including symmetric blank-node cycles and
 *       permuted twin components — produce identical content-addressed {@code sha256} revisions and zero
 *       phantom semantic diffs;</li>
 *   <li>Reference-counted orphan blank-node garbage collection after conflict-filtered RDF imports;</li>
 *   <li>Transitive {@code rdfs:subPropertyOf} / {@code owl:equivalentProperty} closure.</li>
 * </ul>
 */
public final class RdfCanonicalizer {
    private static final Logger LOG = LoggerFactory.getLogger(RdfCanonicalizer.class);
    private static final String XSD_DATE_TIME_STAMP = XSD.NS + "dateTimeStamp";
    private static final String OWL_RATIONAL = OWL2.NS + "rational";
    private static final String RDF_PLAIN_LITERAL = RDF.uri + "PlainLiteral";
    private static final Pattern EXPLICIT_TZ_RE = Pattern.compile(".*(?:[Zz]|[+-]\\d{2}:\\d{2})$");
    private static final Pattern MIDNIGHT_24_RE = Pattern.compile(
        "^([+-]?\\d{4,}-\\d{2}-\\d{2})T24:00:00(?:\\.0+)?([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final Pattern XSD_DATE_RE = Pattern.compile(
        "^(-?\\d{4,}-\\d{2}-\\d{2})([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final Pattern XSD_TIME_24_RE = Pattern.compile(
        "^24:00:00(?:\\.0+)?([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final int MAX_REFINEMENT_SEARCH_STATES = 2048;

    private static final Set<String> INTEGER_DATATYPES = Set.of(
        XSD.integer.getURI(), XSD.xlong.getURI(), XSD.xint.getURI(),
        XSD.xshort.getURI(), XSD.xbyte.getURI(), XSD.nonNegativeInteger.getURI(),
        XSD.positiveInteger.getURI(), XSD.nonPositiveInteger.getURI(), XSD.negativeInteger.getURI(),
        XSD.unsignedLong.getURI(), XSD.unsignedInt.getURI(), XSD.unsignedShort.getURI(), XSD.unsignedByte.getURI()
    );

    private RdfCanonicalizer() {}

    /**
     * Canonicalizes valid XSD typed literals and language tags to a unique RDF 1.1 value-space lexical
     * form compatible with Jena TDB2 inline extraction, leaving ill-typed literals untouched so downstream
     * datatype consistency checks reject them.
     */
    public static Node canonicalizeNode(Node node) {
        if (node == null || !node.isLiteral()) return node;
        String lang = node.getLiteralLanguage();
        if (lang != null && !lang.isBlank()) {
            String lowerLang = lang.toLowerCase(Locale.ROOT);
            return lowerLang.equals(lang) ? node : NodeFactory.createLiteralLang(node.getLiteralLexicalForm(), lowerLang);
        }
        RDFDatatype dt = node.getLiteralDatatype();
        if (dt == null || dt.getURI() == null) return node;
        String lex = node.getLiteralLexicalForm();
        String dtUri = dt.getURI();
        if (XSD.time.getURI().equals(dtUri)) {
            if (!io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidXsdTimeLexical(lex)) {
                return node;
            }
        } else if (!dt.isValid(lex)) {
            return node;
        }
        if (RDF_PLAIN_LITERAL.equals(dtUri)) {
            if (!io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidPlainLiteralLexical(lex)) {
                return node;
            }
            int atIdx = lex.lastIndexOf('@');
            String text = lex.substring(0, atIdx);
            String plainLang = lex.substring(atIdx + 1);
            return plainLang.isEmpty()
                ? NodeFactory.createLiteralString(text)
                : NodeFactory.createLiteralLang(text, plainLang.toLowerCase(Locale.ROOT));
        }

        Node candidate = node;
        // Pre-normalize timezoned xsd:dateTime / xsd:dateTimeStamp to canonical UTC 'Z' before TDB2 NodeIdInline,
        // because NodeIdInline preserves raw timezone offset bits and rejects >3 fractional second digits.
        // Leave ill-typed xsd:dateTimeStamp (missing explicit timezone) untouched so validation rejects it
        // instead of NodeIdInline silently widening it to xsd:dateTime.
        if (XSD_DATE_TIME_STAMP.equals(dtUri)) {
            if (!io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidDateTimeStampLexical(lex)) {
                return node;
            }
            String normalizedDt = canonicalizeDateTimeLexical(lex);
            if (!normalizedDt.equals(lex)) {
                candidate = NodeFactory.createLiteralDT(normalizedDt, dt);
                lex = normalizedDt;
            }
        } else if (XSD.dateTime.getURI().equals(dtUri)) {
            String normalizedDt = canonicalizeDateTimeLexical(lex);
            if (!normalizedDt.equals(lex)) {
                candidate = NodeFactory.createLiteralDT(normalizedDt, dt);
                lex = normalizedDt;
            }
        } else if (XSD.date.getURI().equals(dtUri)) {
            String normalizedDate = canonicalizeDateLexical(lex);
            if (!normalizedDate.equals(lex)) {
                candidate = NodeFactory.createLiteralDT(normalizedDate, dt);
                lex = normalizedDate;
            }
        } else if (XSD.time.getURI().equals(dtUri)) {
            String normalizedTime = canonicalizeTimeLexical(lex);
            if (!normalizedTime.equals(lex)) {
                candidate = NodeFactory.createLiteralDT(normalizedTime, dt);
                lex = normalizedTime;
            }
        }

        try {
            NodeId inlined = NodeIdInline.inline(candidate);
            if (inlined != null) {
                Node extracted = NodeIdInline.extract(inlined);
                if (extracted != null) {
                    if (XSD_DATE_TIME_STAMP.equals(dtUri)
                        && !XSD_DATE_TIME_STAMP.equals(extracted.getLiteralDatatypeURI())) {
                        return NodeFactory.createLiteralDT(extracted.getLiteralLexicalForm(), dt);
                    }
                    if (XSD.date.getURI().equals(dtUri)) {
                        String extLex = extracted.getLiteralLexicalForm();
                        String canonExt = canonicalizeDateLexical(extLex);
                        if (!canonExt.equals(extLex)) {
                            return NodeFactory.createLiteralDT(canonExt, dt);
                        }
                    }
                    if (XSD.time.getURI().equals(dtUri)) {
                        String extLex = extracted.getLiteralLexicalForm();
                        String canonExt = canonicalizeTimeLexical(extLex);
                        if (!canonExt.equals(extLex)) {
                            return NodeFactory.createLiteralDT(canonExt, dt);
                        }
                    }
                    return extracted;
                }
            }
        } catch (RuntimeException ex) {
            LOG.debug("Falling back to standard XSD canonicalization: {}", ex.getMessage());
        }

        try {
            if (INTEGER_DATATYPES.contains(dtUri)) {
                String canonical = new BigInteger(lex.trim()).toString();
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.decimal.getURI().equals(dtUri)) {
                BigDecimal bd = new BigDecimal(lex.trim()).stripTrailingZeros();
                String canonical = bd.scale() <= 0 ? bd.toPlainString() + ".0" : bd.toPlainString();
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.xdouble.getURI().equals(dtUri)) {
                String canonical = canonicalizeDoubleLexical(lex);
                if (canonical == null) return node;
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.xfloat.getURI().equals(dtUri)) {
                String canonical = canonicalizeFloatLexical(lex);
                if (canonical == null) return node;
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.xboolean.getURI().equals(dtUri)) {
                String trimmed = lex.trim();
                String canonical = ("true".equalsIgnoreCase(trimmed) || "1".equals(trimmed)) ? "true" : "false";
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.hexBinary.getURI().equals(dtUri)) {
                String canonical = lex.trim().toUpperCase(Locale.ROOT);
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (XSD.base64Binary.getURI().equals(dtUri)) {
                String compact = lex.replaceAll("\\s+", "");
                byte[] decoded = Base64.getDecoder().decode(compact);
                String canonical = Base64.getEncoder().encodeToString(decoded);
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
            if (OWL_RATIONAL.equals(dtUri)) {
                if (!io.ontogate.ontology.validation.OwlDatatypeSemantics.isValidOwlRationalLexical(lex)) {
                    return node;
                }
                String[] parts = lex.trim().split("/");
                BigInteger num = new BigInteger(parts[0].trim());
                BigInteger den = new BigInteger(parts[1].trim());
                if (den.signum() <= 0) return node;
                if (num.signum() == 0) {
                    den = BigInteger.ONE;
                } else {
                    BigInteger gcd = num.abs().gcd(den);
                    num = num.divide(gcd);
                    den = den.divide(gcd);
                }
                String canonical = num + "/" + den;
                return canonical.equals(lex) ? candidate : NodeFactory.createLiteralDT(canonical, dt);
            }
        } catch (RuntimeException ex) {
            LOG.debug("Keeping uncanonicalized literal after datatype normalization failure: {}", ex.getMessage());
            return candidate;
        }
        return candidate;
    }

    private static String canonicalizeDateLexical(String rawLex) {
        String trimmed = rawLex.trim();
        Matcher matcher = XSD_DATE_RE.matcher(trimmed);
        if (!matcher.matches()) {
            if (trimmed.endsWith("+00:00") || trimmed.endsWith("-00:00")) {
                return trimmed.substring(0, trimmed.length() - 6) + "Z";
            }
            if (trimmed.endsWith("z")) {
                return trimmed.substring(0, trimmed.length() - 1) + "Z";
            }
            return trimmed;
        }
        String tz = matcher.group(2);
        if (tz == null) return trimmed;
        try {
            LocalDate date = LocalDate.parse(matcher.group(1));
            ZoneOffset offset = "Z".equalsIgnoreCase(tz) ? ZoneOffset.UTC : ZoneOffset.of(tz);
            int totalMinutes = offset.getTotalSeconds() / 60;
            while (totalMinutes > 720) {
                date = date.minusDays(1);
                totalMinutes -= 1440;
            }
            while (totalMinutes <= -720) {
                date = date.plusDays(1);
                totalMinutes += 1440;
            }
            if (totalMinutes == 0) {
                return date + "Z";
            }
            int absMinutes = Math.abs(totalMinutes);
            return String.format(Locale.ROOT, "%s%s%02d:%02d",
                date, totalMinutes > 0 ? "+" : "-", absMinutes / 60, absMinutes % 60);
        } catch (RuntimeException ex) {
            return trimmed;
        }
    }

    private static boolean hasJavaOnlyFloatToken(String trimmed) {
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == 'x' || c == 'X' || c == 'f' || c == 'F' || c == 'd' || c == 'D' || c == 'p' || c == 'P') {
                return true;
            }
        }
        return false;
    }

    private static String canonicalizeDoubleLexical(String rawLex) {
        if (rawLex == null) return null;
        String trimmed = rawLex.trim();
        if ("NaN".equals(trimmed)) return "NaN";
        if ("INF".equals(trimmed) || "+INF".equals(trimmed)) return "INF";
        if ("-INF".equals(trimmed)) return "-INF";
        if (hasJavaOnlyFloatToken(trimmed)) return null;
        try {
            double d = Double.parseDouble(trimmed);
            if (Double.isNaN(d)) return "NaN";
            if (Double.isInfinite(d)) return d > 0 ? "INF" : "-INF";
            return Double.toString(d);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String canonicalizeFloatLexical(String rawLex) {
        if (rawLex == null) return null;
        String trimmed = rawLex.trim();
        if ("NaN".equals(trimmed)) return "NaN";
        if ("INF".equals(trimmed) || "+INF".equals(trimmed)) return "INF";
        if ("-INF".equals(trimmed)) return "-INF";
        if (hasJavaOnlyFloatToken(trimmed)) return null;
        try {
            float f = Float.parseFloat(trimmed);
            if (Float.isNaN(f)) return "NaN";
            if (Float.isInfinite(f)) return f > 0 ? "INF" : "-INF";
            return Float.toString(f);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String canonicalizeTimeLexical(String rawLex) {
        String trimmed = rawLex.trim();
        Matcher m24 = XSD_TIME_24_RE.matcher(trimmed);
        if (m24.matches()) {
            String rawTz = m24.group(1);
            String tz = rawTz == null ? "" : ("z".equals(rawTz) ? "Z" : rawTz);
            trimmed = "00:00:00" + tz;
        } else if (trimmed.endsWith("z")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1) + "Z";
        }
        try {
            if (EXPLICIT_TZ_RE.matcher(trimmed).matches()) {
                OffsetTime parsed = OffsetTime.parse(trimmed);
                int localSeconds = parsed.toLocalTime().toSecondOfDay();
                int offsetSeconds = parsed.getOffset().getTotalSeconds();
                int utcSeconds = localSeconds - offsetSeconds;
                // W3C XSD 1.1 §3.3.8 orders xsd:time on a single fixed reference date: only normalize
                // to 'Z' when the UTC instant remains on the same reference day [0, 86400).
                if (utcSeconds >= 0 && utcSeconds < 86_400) {
                    LocalTime utcLocal = LocalTime.ofSecondOfDay(utcSeconds).withNano(parsed.getNano());
                    return formatLocalTimeCanonical(utcLocal) + "Z";
                }
                return formatLocalTimeCanonical(parsed.toLocalTime()) + formatOffsetCanonical(parsed.getOffset());
            }
            return formatLocalTimeCanonical(LocalTime.parse(trimmed));
        } catch (RuntimeException parseFallback) {
            return rawLex;
        }
    }

    private static String formatOffsetCanonical(ZoneOffset offset) {
        int totalSeconds = offset.getTotalSeconds();
        if (totalSeconds == 0) return "Z";
        int absMinutes = Math.abs(totalSeconds) / 60;
        return String.format(Locale.ROOT, "%s%02d:%02d",
            totalSeconds > 0 ? "+" : "-", absMinutes / 60, absMinutes % 60);
    }

    private static String formatLocalTimeCanonical(LocalTime t) {
        String base = String.format(Locale.ROOT, "%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond());
        int nano = t.getNano();
        if (nano == 0) return base;
        String frac = String.format(Locale.ROOT, "%09d", nano);
        int end = frac.length();
        while (end > 0 && frac.charAt(end - 1) == '0') end--;
        return base + "." + frac.substring(0, end);
    }

    private static String canonicalizeDateTimeLexical(String rawLex) {
        String trimmed = normalizeMidnight24(rawLex.trim());
        try {
            if (EXPLICIT_TZ_RE.matcher(trimmed).matches()) {
                Instant instant = OffsetDateTime.parse(trimmed).toInstant();
                String iso = DateTimeFormatter.ISO_INSTANT.format(instant);
                return trimIsoFractionZeros(iso, true);
            }
            return trimIsoFractionZeros(trimmed, false);
        } catch (RuntimeException parseFallback) {
            return rawLex;
        }
    }

    private static String normalizeMidnight24(String trimmed) {
        var matcher = MIDNIGHT_24_RE.matcher(trimmed);
        if (!matcher.matches()) return trimmed;
        LocalDate nextDay = LocalDate.parse(matcher.group(1)).plusDays(1);
        String rawTz = matcher.group(2);
        String tz = rawTz == null ? "" : ("z".equals(rawTz) ? "Z" : rawTz);
        return nextDay + "T00:00:00" + tz;
    }

    private static String trimIsoFractionZeros(String iso, boolean hasTrailingZ) {
        String core = hasTrailingZ && iso.endsWith("Z") ? iso.substring(0, iso.length() - 1) : iso;
        int dot = core.indexOf('.');
        if (dot >= 0) {
            int end = core.length();
            while (end > dot + 1 && core.charAt(end - 1) == '0') {
                end--;
            }
            core = (end == dot + 1) ? core.substring(0, dot) : core.substring(0, end);
        }
        return hasTrailingZ ? core + "Z" : core;
    }

    public static Literal canonicalizeLiteral(Model model, Literal literal) {
        if (literal == null) return null;
        Node canonical = canonicalizeNode(literal.asNode());
        if (canonical == literal.asNode() && canonical.getLiteralLexicalForm().equals(literal.getLexicalForm())) {
            return literal;
        }
        return model.asRDFNode(canonical).asLiteral();
    }

    public static void canonicalizeLiteralsInPlace(Model model) {
        if (model == null || model.isEmpty()) return;
        List<Statement> toRemove = new ArrayList<>();
        List<Triple> toAdd = new ArrayList<>();
        model.listStatements().forEachRemaining(st -> {
            if (!st.getObject().isLiteral()) return;
            Node orig = st.getObject().asNode();
            Node canon = canonicalizeNode(orig);
            if (!orig.equals(canon)) {
                toRemove.add(st);
                toAdd.add(Triple.create(st.getSubject().asNode(), st.getPredicate().asNode(), canon));
            }
        });
        if (!toRemove.isEmpty()) {
            model.remove(toRemove);
            for (Triple t : toAdd) {
                model.getGraph().add(t);
            }
        }
    }

    /**
     * Standardizes all blank nodes in {@code source} apart by remapping every distinct blank node
     * to a fresh blank node while preserving internal co-references and namespace prefixes
     * (W3C RDF 1.1 Semantics §1.5).
     */
    public static Model standardizeBlankNodesApart(Model source) {
        return standardizeBlankNodesApart(source, new HashMap<>());
    }

    /**
     * Standardizes all blank nodes in {@code source} apart using a shared {@code remap} table so
     * related graphs split from the same RDF document keep consistent co-references while remaining
     * strictly disjoint from blank-node IDs in any existing target graph.
     */
    public static Model standardizeBlankNodesApart(Model source, Map<Node, Node> remap) {
        Model result = ModelFactory.createDefaultModel();
        if (source == null) return result;
        result.setNsPrefixes(source.getNsPrefixMap());
        Map<Node, Node> mapping = remap != null ? remap : new HashMap<>();
        source.getGraph().find().forEachRemaining(t -> {
            Node s = t.getSubject();
            Node o = t.getObject();
            if (s.isBlank()) s = mapping.computeIfAbsent(s, ignored -> NodeFactory.createBlankNode());
            if (o.isBlank()) o = mapping.computeIfAbsent(o, ignored -> NodeFactory.createBlankNode());
            result.getGraph().add(Triple.create(s, t.getPredicate(), o));
        });
        return result;
    }

    /**
     * Returns a copy of {@code source} with literals canonicalized and blank nodes renamed to
     * automorphism-invariant canonical BlankNodeIds (1-WL Merkle color refinement followed by bounded
     * per-component Individualization-and-Refinement over non-singleton symmetry orbits).
     */
    public static Model canonicalizeModel(Model source) {
        if (source == null) return ModelFactory.createDefaultModel();
        List<Triple> triples = new ArrayList<>((int) Math.min(source.size(), 65_536));
        Set<Node> blankNodes = new HashSet<>();
        source.getGraph().find().forEachRemaining(t -> {
            Node s = t.getSubject();
            Node p = t.getPredicate();
            Node o = canonicalizeNode(t.getObject());
            if (s.isBlank()) blankNodes.add(s);
            if (o.isBlank()) blankNodes.add(o);
            triples.add(Triple.create(s, p, o));
        });

        Model result = ModelFactory.createDefaultModel();
        result.setNsPrefixes(source.getNsPrefixMap());
        if (blankNodes.isEmpty()) {
            for (Triple t : triples) result.getGraph().add(t);
            return result;
        }

        Map<Node, List<Triple>> outgoing = new HashMap<>(blankNodes.size() * 2);
        Map<Node, List<Triple>> incoming = new HashMap<>(blankNodes.size() * 2);
        for (Node b : blankNodes) {
            outgoing.put(b, new ArrayList<>());
            incoming.put(b, new ArrayList<>());
        }
        for (Triple t : triples) {
            if (t.getSubject().isBlank()) outgoing.get(t.getSubject()).add(t);
            if (t.getObject().isBlank()) incoming.get(t.getObject()).add(t);
        }

        Map<Node, String> color = new HashMap<>(blankNodes.size() * 2);
        Set<Node> compVisited = new HashSet<>(blankNodes.size() * 2);
        for (Node seed : blankNodes) {
            if (!compVisited.add(seed)) continue;
            List<Node> comp = new ArrayList<>();
            Deque<Node> queue = new ArrayDeque<>();
            queue.addLast(seed);
            while (!queue.isEmpty()) {
                Node cur = queue.removeFirst();
                comp.add(cur);
                for (Triple out : outgoing.get(cur)) {
                    if (out.getObject().isBlank() && compVisited.add(out.getObject())) {
                        queue.addLast(out.getObject());
                    }
                }
                for (Triple in : incoming.get(cur)) {
                    if (in.getSubject().isBlank() && compVisited.add(in.getSubject())) {
                        queue.addLast(in.getSubject());
                    }
                }
            }
            Map<Node, String> compInitial = new HashMap<>(comp.size() * 2);
            for (Node b : comp) compInitial.put(b, "_:b");
            color.putAll(refineColors(comp, compInitial, outgoing, incoming));
        }

        Map<String, List<Node>> byColor = new HashMap<>();
        for (Node b : blankNodes) {
            byColor.computeIfAbsent(color.get(b), k -> new ArrayList<>()).add(b);
        }

        Map<Node, Node> bnodeMapping = new HashMap<>(blankNodes.size() * 2);
        Set<Node> ambiguous = new HashSet<>();
        for (var entry : byColor.entrySet()) {
            if (entry.getValue().size() == 1) {
                bnodeMapping.put(entry.getValue().getFirst(), NodeFactory.createBlankNode("b_" + entry.getKey()));
            } else {
                ambiguous.addAll(entry.getValue());
            }
        }

        if (!ambiguous.isEmpty()) {
            // Partition ambiguous blank nodes into connected blank-node components and canonicalize each via I&R
            List<CanonicalComponent> solvedComponents = new ArrayList<>();
            Set<Node> visited = new HashSet<>();
            for (Node seed : ambiguous) {
                if (!visited.add(seed)) continue;
                List<Node> comp = new ArrayList<>();
                Deque<Node> queue = new ArrayDeque<>();
                queue.add(seed);
                while (!queue.isEmpty()) {
                    Node cur = queue.removeFirst();
                    comp.add(cur);
                    for (Triple out : outgoing.get(cur)) {
                        if (out.getObject().isBlank() && ambiguous.contains(out.getObject()) && visited.add(out.getObject())) {
                            queue.addLast(out.getObject());
                        }
                    }
                    for (Triple in : incoming.get(cur)) {
                        if (in.getSubject().isBlank() && ambiguous.contains(in.getSubject()) && visited.add(in.getSubject())) {
                            queue.addLast(in.getSubject());
                        }
                    }
                }
                solvedComponents.add(canonicalizeAmbiguousComponent(comp, color, outgoing, incoming, bnodeMapping));
            }
            solvedComponents.sort(Comparator.comparing(CanonicalComponent::signature));

            Map<String, Integer> sigTotals = new HashMap<>();
            for (CanonicalComponent cc : solvedComponents) {
                sigTotals.merge(cc.signatureHash(), 1, Integer::sum);
            }
            Map<String, Integer> sigSeen = new HashMap<>();
            for (CanonicalComponent cc : solvedComponents) {
                int copyIdx = sigSeen.merge(cc.signatureHash(), 1, Integer::sum);
                boolean hasTwinComponent = sigTotals.get(cc.signatureHash()) > 1;
                String prefix = hasTwinComponent
                    ? "b_" + cc.signatureHash() + "_c" + copyIdx + "_"
                    : "b_" + cc.signatureHash() + "_";
                List<Node> orderedNodes = cc.canonicalOrder();
                for (int idx = 0; idx < orderedNodes.size(); idx++) {
                    bnodeMapping.put(orderedNodes.get(idx), NodeFactory.createBlankNode(prefix + (idx + 1)));
                }
            }
        }

        for (Triple t : triples) {
            Node s = t.getSubject().isBlank() ? bnodeMapping.get(t.getSubject()) : t.getSubject();
            Node o = t.getObject().isBlank() ? bnodeMapping.get(t.getObject()) : t.getObject();
            result.getGraph().add(Triple.create(s, t.getPredicate(), o));
        }
        return result;
    }

    private record CanonicalComponent(List<Node> canonicalOrder, String signature, String signatureHash) {}

    private static Map<Node, String> refineColors(
        Collection<Node> targetNodes,
        Map<Node, String> seedColors,
        Map<Node, List<Triple>> outgoing,
        Map<Node, List<Triple>> incoming
    ) {
        Set<Node> targetSet = targetNodes instanceof Set<Node> s ? s : new HashSet<>(targetNodes);
        Map<Node, String> color = new HashMap<>(seedColors);
        // Require full component-diameter propagation before allowing early exit so deep blank-node
        // trees with distinct leaves never share canonical root hashes across separate graphs.
        int minRounds = Math.min(256, Math.max(1, targetSet.size()));
        int maxRounds = Math.min(256, Math.max(minRounds, targetSet.size() + 1));
        int prevDistinct = -1;
        int stableCount = 0;
        for (int round = 0; round < maxRounds; round++) {
            Map<Node, String> nextColor = new HashMap<>(color);
            for (Node b : targetSet) {
                List<String> parts = new ArrayList<>();
                parts.add("SELF:" + color.get(b));
                for (Triple out : outgoing.get(b)) {
                    String objRepr = out.getObject().isBlank()
                        ? "B:" + color.get(out.getObject())
                        : fixedNodeRepr(out.getObject());
                    parts.add("+<" + out.getPredicate().getURI() + "> " + objRepr);
                }
                for (Triple in : incoming.get(b)) {
                    String subjRepr = in.getSubject().isBlank()
                        ? "B:" + color.get(in.getSubject())
                        : fixedNodeRepr(in.getSubject());
                    parts.add("-" + subjRepr + " <" + in.getPredicate().getURI() + ">");
                }
                parts.sort(Comparator.naturalOrder());
                nextColor.put(b, sha256Hex(String.join("\n", parts)).substring(0, 32));
            }
            color = nextColor;
            Set<String> distinctColors = new HashSet<>();
            for (Node b : targetSet) distinctColors.add(color.get(b));
            int distinct = distinctColors.size();
            boolean propagated = (round + 1) >= minRounds;
            if (propagated && distinct == targetSet.size()) break;
            if (distinct == prevDistinct) {
                stableCount++;
                if (propagated && stableCount >= 2) break;
            } else {
                stableCount = 0;
            }
            prevDistinct = distinct;
        }
        return color;
    }

    private static CanonicalComponent canonicalizeAmbiguousComponent(
        List<Node> component,
        Map<Node, String> baseColors,
        Map<Node, List<Triple>> outgoing,
        Map<Node, List<Triple>> incoming,
        Map<Node, Node> fixedBnodeMapping
    ) {
        Set<Node> compSet = new HashSet<>(component);
        Set<Triple> compTriples = new HashSet<>();
        for (Node b : component) {
            compTriples.addAll(outgoing.get(b));
            compTriples.addAll(incoming.get(b));
        }
        int[] budget = {MAX_REFINEMENT_SEARCH_STATES};
        BestSearch best = new BestSearch();
        searchCanonicalOrder(compSet, baseColors, outgoing, incoming, compTriples, fixedBnodeMapping, 0, budget, best);
        String hash = sha256Hex(best.signature).substring(0, 32);
        return new CanonicalComponent(best.order, best.signature, hash);
    }

    private static final class BestSearch {
        String signature;
        List<Node> order;
    }

    private static void searchCanonicalOrder(
        Set<Node> compSet,
        Map<Node, String> currentColors,
        Map<Node, List<Triple>> outgoing,
        Map<Node, List<Triple>> incoming,
        Set<Triple> compTriples,
        Map<Node, Node> fixedBnodeMapping,
        int depth,
        int[] budget,
        BestSearch best
    ) {
        if (budget[0] <= 0) return;
        Map<String, List<Node>> groups = new HashMap<>();
        for (Node b : compSet) {
            groups.computeIfAbsent(currentColors.get(b), k -> new ArrayList<>()).add(b);
        }
        List<Node> targetCell = null;
        String targetColor = null;
        for (var entry : groups.entrySet()) {
            List<Node> cell = entry.getValue();
            if (cell.size() <= 1) continue;
            if (targetCell == null
                || cell.size() < targetCell.size()
                || (cell.size() == targetCell.size() && entry.getKey().compareTo(targetColor) < 0)) {
                targetCell = cell;
                targetColor = entry.getKey();
            }
        }
        if (targetCell == null || depth > compSet.size()) {
            budget[0]--;
            List<Node> leafOrder = new ArrayList<>(compSet);
            leafOrder.sort(Comparator.comparing(currentColors::get));
            String sig = componentSignature(leafOrder, compTriples, fixedBnodeMapping);
            if (best.signature == null || sig.compareTo(best.signature) < 0) {
                best.signature = sig;
                best.order = leafOrder;
            }
            return;
        }
        Set<String> seenRefinedStates = new HashSet<>();
        for (Node candidate : targetCell) {
            if (budget[0] <= 0) break;
            Map<Node, String> nextSeed = new HashMap<>(currentColors);
            nextSeed.put(candidate, sha256Hex("IND|" + depth + "|" + currentColors.get(candidate)).substring(0, 32));
            Map<Node, String> refined = refineColors(compSet, nextSeed, outgoing, incoming);
            String stateFingerprint = refinedStateFingerprint(compSet, refined, compTriples, fixedBnodeMapping);
            if (!seenRefinedStates.add(stateFingerprint)) continue;
            searchCanonicalOrder(compSet, refined, outgoing, incoming, compTriples, fixedBnodeMapping, depth + 1, budget, best);
        }
    }

    private static String refinedStateFingerprint(
        Set<Node> compSet,
        Map<Node, String> refinedColors,
        Set<Triple> compTriples,
        Map<Node, Node> fixedBnodeMapping
    ) {
        Map<String, Integer> colorCounts = new HashMap<>();
        for (Node b : compSet) {
            colorCounts.merge(refinedColors.get(b), 1, Integer::sum);
        }
        List<String> countParts = new ArrayList<>(colorCounts.size());
        for (var entry : colorCounts.entrySet()) {
            countParts.add(entry.getKey() + "=" + entry.getValue());
        }
        countParts.sort(Comparator.naturalOrder());

        List<String> tripleParts = new ArrayList<>(compTriples.size());
        for (Triple t : compTriples) {
            String sRepr = colorRepr(t.getSubject(), refinedColors, fixedBnodeMapping);
            String pRepr = "<" + t.getPredicate().getURI() + ">";
            String oRepr = colorRepr(t.getObject(), refinedColors, fixedBnodeMapping);
            tripleParts.add(sRepr + " " + pRepr + " " + oRepr);
        }
        tripleParts.sort(Comparator.naturalOrder());
        return sha256Hex(String.join(",", countParts) + "\n" + String.join("\n", tripleParts));
    }

    private static String colorRepr(Node n, Map<Node, String> refinedColors, Map<Node, Node> fixedBnodeMapping) {
        if (!n.isBlank()) return fixedNodeRepr(n);
        String c = refinedColors.get(n);
        if (c != null) return "C:" + c;
        Node fixed = fixedBnodeMapping.get(n);
        return fixed != null ? "_:" + fixed.getBlankNodeLabel() : "_:ext";
    }

    private static String componentSignature(
        List<Node> order,
        Set<Triple> compTriples,
        Map<Node, Node> fixedBnodeMapping
    ) {
        Map<Node, String> localPos = new HashMap<>(order.size() * 2);
        for (int i = 0; i < order.size(); i++) {
            localPos.put(order.get(i), "_:c" + i);
        }
        List<String> lines = new ArrayList<>(compTriples.size());
        for (Triple t : compTriples) {
            String sRepr = reprForSignature(t.getSubject(), localPos, fixedBnodeMapping);
            String pRepr = "<" + t.getPredicate().getURI() + ">";
            String oRepr = reprForSignature(t.getObject(), localPos, fixedBnodeMapping);
            lines.add(sRepr + " " + pRepr + " " + oRepr + " .");
        }
        lines.sort(Comparator.naturalOrder());
        return String.join("\n", lines);
    }

    private static String reprForSignature(Node n, Map<Node, String> localPos, Map<Node, Node> fixedBnodeMapping) {
        if (!n.isBlank()) return fixedNodeRepr(n);
        String local = localPos.get(n);
        if (local != null) return local;
        Node fixed = fixedBnodeMapping.get(n);
        return fixed != null ? "_:" + fixed.getBlankNodeLabel() : "_:ext";
    }

    /**
     * Garbage-collects unreferenced blank-node subgraphs rooted at anonymous objects of {@code removedStatements}
     * without disturbing top-level anonymous axioms (such as {@code owl:AllDisjointClasses} or left-hand GCIs).
     */
    public static void gcOrphanedObjectBlankNodes(Model model, Collection<Statement> removedStatements) {
        if (model == null || removedStatements == null || removedStatements.isEmpty()) return;
        Deque<Resource> gcQueue = new ArrayDeque<>();
        for (Statement st : removedStatements) {
            if (st.getObject().isAnon()) {
                gcQueue.addLast(st.getObject().asResource());
            }
        }
        Set<Resource> inspected = new HashSet<>();
        while (!gcQueue.isEmpty()) {
            Resource candidate = gcQueue.removeFirst();
            if (RDF.nil.equals(candidate) || !inspected.add(candidate)) continue;
            if (model.contains(null, null, candidate)) continue;
            model.listStatements(candidate, null, (RDFNode) null).forEachRemaining(st -> {
                if (st.getObject().isAnon()) {
                    gcQueue.addLast(st.getObject().asResource());
                }
            });
            model.removeAll(candidate, null, null);
        }
    }

    /**
     * Computes the reflexive-transitive super-property closure over {@code rdfs:subPropertyOf}
     * and {@code owl:equivalentProperty} for all named property IRIs in {@code model}.
     */
    public static Map<String, Set<String>> computeSuperPropertyClosure(Model model) {
        Map<String, Set<String>> direct = new HashMap<>();
        model.listStatements(null, RDFS.subPropertyOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                direct.computeIfAbsent(st.getSubject().getURI(), k -> new HashSet<>())
                    .add(st.getObject().asResource().getURI());
            }
        });
        model.listStatements(null, OWL2.equivalentProperty, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String p1 = st.getSubject().getURI();
                String p2 = st.getObject().asResource().getURI();
                direct.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                direct.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        Map<String, Set<String>> closure = new HashMap<>();
        for (String start : direct.keySet()) {
            Set<String> visited = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            visited.add(start);
            queue.add(start);
            while (!queue.isEmpty()) {
                String cur = queue.removeFirst();
                for (String sup : direct.getOrDefault(cur, Set.of())) {
                    if (visited.add(sup)) queue.addLast(sup);
                }
            }
            closure.put(start, visited);
        }
        return closure;
    }

    /**
     * Reflexive-transitive closure of property subsumption ({@code rdfs:subPropertyOf},
     * {@code owl:equivalentProperty}), {@code owl:inverseOf}, and {@code owl:SymmetricProperty}:
     * every assertion {@code (s, p, o)} entails {@code (s, f, o)} for all {@code f} in
     * {@link #forwardOf(String)} and (when {@code o} is a resource) {@code (o, inv, s)} for all
     * {@code inv} in {@link #inverseOf(String)}.
     */
    public record PropertyRelationClosure(
        Map<String, Set<String>> forwardSupers,
        Map<String, Set<String>> inverseSupers
    ) {
        public Set<String> forwardOf(String propUri) {
            return forwardSupers.getOrDefault(propUri, Set.of(propUri));
        }

        public Set<String> inverseOf(String propUri) {
            return inverseSupers.getOrDefault(propUri, Set.of());
        }

        public Set<String> allKnownProperties() {
            Set<String> all = new HashSet<>(forwardSupers.keySet());
            all.addAll(inverseSupers.keySet());
            return all;
        }
    }

    public static PropertyRelationClosure computePropertyRelationClosure(Model model) {
        Map<String, Set<String>> forward = new HashMap<>();
        Map<String, Set<String>> inverse = new HashMap<>();
        Set<String> knownProps = new HashSet<>();

        model.listStatements(null, RDFS.subPropertyOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String sub = st.getSubject().getURI();
                String sup = st.getObject().asResource().getURI();
                knownProps.add(sub);
                knownProps.add(sup);
                forward.computeIfAbsent(sub, k -> new HashSet<>()).add(sup);
            }
        });
        model.listStatements(null, OWL2.equivalentProperty, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String p1 = st.getSubject().getURI();
                String p2 = st.getObject().asResource().getURI();
                knownProps.add(p1);
                knownProps.add(p2);
                forward.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                forward.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        model.listStatements(null, OWL2.inverseOf, (RDFNode) null).forEachRemaining(st -> {
            if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                String p1 = st.getSubject().getURI();
                String p2 = st.getObject().asResource().getURI();
                knownProps.add(p1);
                knownProps.add(p2);
                inverse.computeIfAbsent(p1, k -> new HashSet<>()).add(p2);
                inverse.computeIfAbsent(p2, k -> new HashSet<>()).add(p1);
            }
        });
        model.listSubjectsWithProperty(RDF.type, OWL2.SymmetricProperty).forEachRemaining(r -> {
            if (r.isURIResource()) {
                String p = r.getURI();
                knownProps.add(p);
                inverse.computeIfAbsent(p, k -> new HashSet<>()).add(p);
            }
        });

        for (String p : knownProps) {
            forward.computeIfAbsent(p, k -> new HashSet<>()).add(p);
            inverse.computeIfAbsent(p, k -> new HashSet<>());
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (String p : knownProps) {
                Set<String> fwd = forward.get(p);
                Set<String> inv = inverse.get(p);
                List<String> fwdSnap = new ArrayList<>(fwd);
                List<String> invSnap = new ArrayList<>(inv);
                for (String q : fwdSnap) {
                    Set<String> qFwd = forward.get(q);
                    if (qFwd != null) {
                        for (String r : qFwd) {
                            if (fwd.add(r)) changed = true;
                        }
                    }
                    Set<String> qInv = inverse.get(q);
                    if (qInv != null) {
                        for (String r : qInv) {
                            if (inv.add(r)) changed = true;
                        }
                    }
                }
                for (String q : invSnap) {
                    Set<String> qFwd = forward.get(q);
                    if (qFwd != null) {
                        for (String r : qFwd) {
                            if (inv.add(r)) changed = true;
                        }
                    }
                    Set<String> qInv = inverse.get(q);
                    if (qInv != null) {
                        for (String r : qInv) {
                            if (fwd.add(r)) changed = true;
                        }
                    }
                }
            }
        }
        return new PropertyRelationClosure(forward, inverse);
    }

    private static String fixedNodeRepr(Node n) {
        if (n.isURI()) return "<" + n.getURI() + ">";
        return FmtUtils.stringForNode(n);
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
