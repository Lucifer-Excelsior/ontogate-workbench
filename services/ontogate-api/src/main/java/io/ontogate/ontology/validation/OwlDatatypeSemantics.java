// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Literal;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.vocabulary.OWL2;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.XSD;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

/**
 * W3C OWL 2 Direct Semantics §2.1 & OWL 2 EL (§2.2.1) datatype map value-space membership,
 * subtype lattice, and disjointness relations.
 */
public final class OwlDatatypeSemantics {
    private static final Logger LOG = LoggerFactory.getLogger(OwlDatatypeSemantics.class);
    static final String OWL_REAL = OWL2.NS + "real";
    static final String OWL_RATIONAL = OWL2.NS + "rational";
    static final String RDF_PLAIN_LITERAL = RDF.uri + "PlainLiteral";
    static final String RDF_LANG_RANGE = RDF.uri + "langRange";
    static final String XSD_DATE_TIME_STAMP = XSD.NS + "dateTimeStamp";
    static final String XSD_DURATION = XSD.NS + "duration";
    static final String XSD_YEAR_MONTH_DURATION = XSD.NS + "yearMonthDuration";
    static final String XSD_DAY_TIME_DURATION = XSD.NS + "dayTimeDuration";
    static final String XSD_G_YEAR = XSD.NS + "gYear";
    static final String XSD_G_YEAR_MONTH = XSD.NS + "gYearMonth";
    static final String XSD_G_MONTH = XSD.NS + "gMonth";
    static final String XSD_G_MONTH_DAY = XSD.NS + "gMonthDay";
    static final String XSD_G_DAY = XSD.NS + "gDay";

    private static final Pattern EXPLICIT_TZ_RE = Pattern.compile(".*(?:[Zz]|[+-]\\d{2}:\\d{2})$");
    private static final Pattern OWL_RATIONAL_RE = Pattern.compile("^[+-]?\\d+\\s*/\\s*[1-9]\\d*$");
    private static final Pattern MIDNIGHT_24_RE = Pattern.compile(
        "^([+-]?\\d{4,}-\\d{2}-\\d{2})T24:00:00(?:\\.0+)?([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final Pattern XSD_DATE_RE = Pattern.compile(
        "^(-?\\d{4,}-\\d{2}-\\d{2})([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final Pattern XSD_TIME_24_RE = Pattern.compile(
        "^24:00:00(?:\\.0+)?([Zz]|[+-]\\d{2}:\\d{2})?$"
    );
    private static final LocalDate TIME_REF_DATE = LocalDate.of(2000, 1, 1);
    private static final ZoneOffset MAX_XSD_OFFSET = ZoneOffset.ofHours(14);
    private static final ZoneOffset MIN_XSD_OFFSET = ZoneOffset.ofHours(-14);
    private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger MIN_INT = BigInteger.valueOf(Integer.MIN_VALUE);
    private static final BigInteger MAX_INT = BigInteger.valueOf(Integer.MAX_VALUE);
    private static final BigInteger MIN_SHORT = BigInteger.valueOf(Short.MIN_VALUE);
    private static final BigInteger MAX_SHORT = BigInteger.valueOf(Short.MAX_VALUE);
    private static final BigInteger MIN_BYTE = BigInteger.valueOf(Byte.MIN_VALUE);
    private static final BigInteger MAX_BYTE = BigInteger.valueOf(Byte.MAX_VALUE);
    private static final BigInteger MAX_ULONG = new BigInteger("18446744073709551615");
    private static final BigInteger MAX_UINT = BigInteger.valueOf(4294967295L);
    private static final BigInteger MAX_USHORT = BigInteger.valueOf(65535L);
    private static final BigInteger MAX_UBYTE = BigInteger.valueOf(255L);

    static final Set<String> XSD_INTEGER_SUBTYPES = Set.of(
        XSD.integer.getURI(), XSD.xlong.getURI(), XSD.xint.getURI(),
        XSD.xshort.getURI(), XSD.xbyte.getURI(), XSD.nonNegativeInteger.getURI(),
        XSD.positiveInteger.getURI(), XSD.nonPositiveInteger.getURI(), XSD.negativeInteger.getURI(),
        XSD.unsignedLong.getURI(), XSD.unsignedInt.getURI(), XSD.unsignedShort.getURI(), XSD.unsignedByte.getURI()
    );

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

    private static final Map<String, Set<String>> DIRECT_SUPERTYPES = Map.ofEntries(
        Map.entry(OWL_RATIONAL, Set.of(OWL_REAL)),
        Map.entry(XSD.decimal.getURI(), Set.of(OWL_RATIONAL, OWL_REAL)),
        Map.entry(XSD.integer.getURI(), Set.of(XSD.decimal.getURI())),
        Map.entry(XSD.xlong.getURI(), Set.of(XSD.integer.getURI())),
        Map.entry(XSD.xint.getURI(), Set.of(XSD.xlong.getURI())),
        Map.entry(XSD.xshort.getURI(), Set.of(XSD.xint.getURI())),
        Map.entry(XSD.xbyte.getURI(), Set.of(XSD.xshort.getURI())),
        Map.entry(XSD.nonNegativeInteger.getURI(), Set.of(XSD.integer.getURI())),
        Map.entry(XSD.positiveInteger.getURI(), Set.of(XSD.nonNegativeInteger.getURI())),
        Map.entry(XSD.unsignedLong.getURI(), Set.of(XSD.nonNegativeInteger.getURI())),
        Map.entry(XSD.unsignedInt.getURI(), Set.of(XSD.unsignedLong.getURI())),
        Map.entry(XSD.unsignedShort.getURI(), Set.of(XSD.unsignedInt.getURI())),
        Map.entry(XSD.unsignedByte.getURI(), Set.of(XSD.unsignedShort.getURI())),
        Map.entry(XSD.nonPositiveInteger.getURI(), Set.of(XSD.integer.getURI())),
        Map.entry(XSD.negativeInteger.getURI(), Set.of(XSD.nonPositiveInteger.getURI())),
        Map.entry(XSD.xstring.getURI(), Set.of(RDF_PLAIN_LITERAL)),
        Map.entry(RDF.dtLangString.getURI(), Set.of(RDF_PLAIN_LITERAL)),
        Map.entry(XSD.normalizedString.getURI(), Set.of(XSD.xstring.getURI())),
        Map.entry(XSD.token.getURI(), Set.of(XSD.normalizedString.getURI())),
        Map.entry(XSD.language.getURI(), Set.of(XSD.token.getURI())),
        Map.entry(XSD.NMTOKEN.getURI(), Set.of(XSD.token.getURI())),
        Map.entry(XSD.Name.getURI(), Set.of(XSD.token.getURI())),
        Map.entry(XSD.NCName.getURI(), Set.of(XSD.Name.getURI())),
        Map.entry(XSD_DATE_TIME_STAMP, Set.of(XSD.dateTime.getURI())),
        Map.entry(XSD_YEAR_MONTH_DURATION, Set.of(XSD_DURATION)),
        Map.entry(XSD_DAY_TIME_DURATION, Set.of(XSD_DURATION))
    );

    private OwlDatatypeSemantics() {}

    static boolean isDatatypeResource(Resource resource) {
        return resource != null && resource.isURIResource() && isDatatypeUri(resource.getURI());
    }

    static boolean isDatatypeUri(String uri) {
        if (uri == null) return false;
        return uri.startsWith(XSD.NS)
            || RDF.dtLangString.getURI().equals(uri)
            || RDF.dtXMLLiteral.getURI().equals(uri)
            || RDF_PLAIN_LITERAL.equals(uri)
            || RDFS.Literal.getURI().equals(uri)
            || OWL_REAL.equals(uri)
            || OWL_RATIONAL.equals(uri);
    }

    private static boolean isBinaryDatatype(String uri) {
        return XSD.hexBinary.getURI().equals(uri) || XSD.base64Binary.getURI().equals(uri);
    }

    static boolean isDatatypeSubsumed(String subUri, String supUri) {
        if (subUri == null || supUri == null) return false;
        if (RDFS.Literal.getURI().equals(supUri) || subUri.equals(supUri)) return true;
        for (String parent : DIRECT_SUPERTYPES.getOrDefault(subUri, Set.of())) {
            if (isDatatypeSubsumed(parent, supUri)) return true;
        }
        return false;
    }

    private record PlainLiteralParts(String text, String lang) {}

    private static PlainLiteralParts parseValidPlainLiteral(String lex) {
        if (!isValidPlainLiteralLexical(lex)) return null;
        int atIdx = lex.lastIndexOf('@');
        return new PlainLiteralParts(lex.substring(0, atIdx), lex.substring(atIdx + 1));
    }

    static boolean isLiteralInDatatypeRange(Literal lit, String actualDt, String expectedRangeUri) {
        String lex = lit.getLexicalForm();
        if (RDF_PLAIN_LITERAL.equals(actualDt)) {
            PlainLiteralParts parts = parseValidPlainLiteral(lex);
            if (parts == null) return false;
            if (RDFS.Literal.getURI().equals(expectedRangeUri) || RDF_PLAIN_LITERAL.equals(expectedRangeUri)) {
                return true;
            }
            if (parts.lang().isEmpty()) {
                if (XSD.xstring.getURI().equals(expectedRangeUri)) return true;
                if (XSD_STRING_SUBTYPES.contains(expectedRangeUri)) {
                    RDFDatatype targetDt = TypeMapper.getInstance().getSafeTypeByName(expectedRangeUri);
                    return targetDt != null && targetDt.isValid(parts.text());
                }
                return false;
            }
            return RDF.dtLangString.getURI().equals(expectedRangeUri);
        }
        if (isBinaryDatatype(actualDt)) {
            if (RDFS.Literal.getURI().equals(expectedRangeUri) || actualDt.equals(expectedRangeUri)) {
                return decodeBinaryLiteral(lex, actualDt) != null;
            }
            return false;
        }
        if (RDFS.Literal.getURI().equals(expectedRangeUri) || expectedRangeUri.equals(actualDt)) return true;
        if (isDatatypeSubsumed(actualDt, expectedRangeUri)) return true;

        // Numeric value-space membership (e.g., "25"^^xsd:integer in xsd:nonNegativeInteger or xsd:byte)
        if (XSD_DECIMAL_SUBTYPES.contains(actualDt) && XSD_INTEGER_SUBTYPES.contains(expectedRangeUri)) {
            try {
                BigDecimal bd = new BigDecimal(lex.trim()).stripTrailingZeros();
                if (bd.scale() > 0) return false;
                BigInteger bi = bd.toBigIntegerExact();
                return integerFitsRange(bi, expectedRangeUri);
            } catch (RuntimeException invalidNumber) {
                return false;
            }
        }
        if (OWL_RATIONAL.equals(actualDt) && (XSD.decimal.getURI().equals(expectedRangeUri) || XSD_INTEGER_SUBTYPES.contains(expectedRangeUri))) {
            return rationalFitsRange(lex, expectedRangeUri);
        }
        // String value-space membership across XSD string facet subtypes (e.g., "validName"^^xsd:string in xsd:NCName)
        if (XSD_STRING_SUBTYPES.contains(actualDt) && XSD_STRING_SUBTYPES.contains(expectedRangeUri)) {
            RDFDatatype targetDt = TypeMapper.getInstance().getSafeTypeByName(expectedRangeUri);
            return targetDt != null && targetDt.isValid(lex);
        }
        // DateTime value-space membership: xsd:dateTime with explicit timezone belongs to xsd:dateTimeStamp
        if (XSD.dateTime.getURI().equals(actualDt) && XSD_DATE_TIME_STAMP.equals(expectedRangeUri)) {
            return EXPLICIT_TZ_RE.matcher(lex.trim()).matches();
        }
        return false;
    }

    private static boolean integerFitsRange(BigInteger bi, String rangeUri) {
        if (XSD.integer.getURI().equals(rangeUri)) return true;
        if (XSD.nonNegativeInteger.getURI().equals(rangeUri)) return bi.signum() >= 0;
        if (XSD.positiveInteger.getURI().equals(rangeUri)) return bi.signum() > 0;
        if (XSD.nonPositiveInteger.getURI().equals(rangeUri)) return bi.signum() <= 0;
        if (XSD.negativeInteger.getURI().equals(rangeUri)) return bi.signum() < 0;
        if (XSD.xlong.getURI().equals(rangeUri)) return bi.compareTo(MIN_LONG) >= 0 && bi.compareTo(MAX_LONG) <= 0;
        if (XSD.xint.getURI().equals(rangeUri)) return bi.compareTo(MIN_INT) >= 0 && bi.compareTo(MAX_INT) <= 0;
        if (XSD.xshort.getURI().equals(rangeUri)) return bi.compareTo(MIN_SHORT) >= 0 && bi.compareTo(MAX_SHORT) <= 0;
        if (XSD.xbyte.getURI().equals(rangeUri)) return bi.compareTo(MIN_BYTE) >= 0 && bi.compareTo(MAX_BYTE) <= 0;
        if (XSD.unsignedLong.getURI().equals(rangeUri)) return bi.signum() >= 0 && bi.compareTo(MAX_ULONG) <= 0;
        if (XSD.unsignedInt.getURI().equals(rangeUri)) return bi.signum() >= 0 && bi.compareTo(MAX_UINT) <= 0;
        if (XSD.unsignedShort.getURI().equals(rangeUri)) return bi.signum() >= 0 && bi.compareTo(MAX_USHORT) <= 0;
        if (XSD.unsignedByte.getURI().equals(rangeUri)) return bi.signum() >= 0 && bi.compareTo(MAX_UBYTE) <= 0;
        return false;
    }

    public static boolean isValidOwlRationalLexical(String lex) {
        return lex != null && OWL_RATIONAL_RE.matcher(lex.trim()).matches();
    }

    public static boolean isValidPlainLiteralLexical(String lex) {
        if (lex == null) return false;
        int atIdx = lex.lastIndexOf('@');
        if (atIdx < 0) return false;
        String langTag = lex.substring(atIdx + 1);
        if (langTag.isEmpty()) return true;
        if (!langTag.equals(langTag.toLowerCase(Locale.ROOT))) return false;
        try {
            io.ontogate.ontology.project.IriSyntax.requireValidLanguageTag(langTag, "rdf:PlainLiteral language tag");
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static boolean isLiteralLexicallyValid(Literal lit) {
        if (lit == null) return false;
        if (!lit.getLanguage().isBlank()) return true;
        RDFDatatype dt = lit.getDatatype();
        if (dt == null || dt.getURI() == null) return true;
        String dtUri = dt.getURI();
        String lex = lit.getLexicalForm();
        if (OWL_REAL.equals(dtUri)) return false;
        if (OWL_RATIONAL.equals(dtUri)) return isValidOwlRationalLexical(lex);
        if (RDF_PLAIN_LITERAL.equals(dtUri)) return isValidPlainLiteralLexical(lex);
        if (RDF.dtXMLLiteral.getURI().equals(dtUri)) return isValidXmlLiteralLexical(lex);
        if (XSD_DATE_TIME_STAMP.equals(dtUri)) return isValidDateTimeStampLexical(lex);
        if (XSD.time.getURI().equals(dtUri)) return isValidXsdTimeLexical(lex);
        if (dtUri.startsWith(XSD.NS)) return dt.isValid(lex);
        return true;
    }

    static boolean isValidXmlLiteralLexical(String lex) {
        if (lex == null) return false;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            try {
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            } catch (IllegalArgumentException ex) {
                LOG.debug("XML parser does not support external access attributes (disallow-doctype-decl active): {}", ex.getMessage());
            }
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new ErrorHandler() {
                @Override public void warning(SAXParseException e) {}
                @Override public void error(SAXParseException e) throws SAXParseException { throw e; }
                @Override public void fatalError(SAXParseException e) throws SAXParseException { throw e; }
            });
            builder.parse(new InputSource(new StringReader("<rdf-xml-wrapper>" + lex + "</rdf-xml-wrapper>")));
            return RDF.dtXMLLiteral.isValid(lex);
        } catch (Exception invalidXml) {
            return false;
        }
    }

    static byte[] decodeBinaryLiteral(String lex, String dtUri) {
        if (lex == null || dtUri == null) return null;
        RDFDatatype dt = TypeMapper.getInstance().getSafeTypeByName(dtUri);
        if (dt == null || !dt.isValid(lex)) return null;
        String trimmed = lex.trim();
        try {
            if (XSD.hexBinary.getURI().equals(dtUri)) {
                return HexFormat.of().parseHex(trimmed);
            }
            if (XSD.base64Binary.getURI().equals(dtUri)) {
                String compact = trimmed.replaceAll("\\s+", "");
                return Base64.getDecoder().decode(compact);
            }
        } catch (IllegalArgumentException ex) {
            LOG.debug("Malformed binary literal for {}: {}", dtUri, ex.getMessage());
            return null;
        }
        return null;
    }

    public static boolean areLiteralsValueEqual(Node a, Node b) {
        if (a == null || b == null || !a.isLiteral() || !b.isLiteral()) return false;
        String langA = a.getLiteralLanguage();
        String langB = b.getLiteralLanguage();
        String lexA = a.getLiteralLexicalForm();
        String lexB = b.getLiteralLexicalForm();
        String dtA = (langA != null && !langA.isBlank())
            ? RDF.dtLangString.getURI()
            : (a.getLiteralDatatypeURI() != null ? a.getLiteralDatatypeURI() : XSD.xstring.getURI());
        String dtB = (langB != null && !langB.isBlank())
            ? RDF.dtLangString.getURI()
            : (b.getLiteralDatatypeURI() != null ? b.getLiteralDatatypeURI() : XSD.xstring.getURI());

        if (RDF_PLAIN_LITERAL.equals(dtA)) {
            PlainLiteralParts partsA = parseValidPlainLiteral(lexA);
            if (partsA == null) return false;
            lexA = partsA.text();
            if (partsA.lang().isEmpty()) {
                langA = "";
                dtA = XSD.xstring.getURI();
            } else {
                langA = partsA.lang();
                dtA = RDF.dtLangString.getURI();
            }
        }
        if (RDF_PLAIN_LITERAL.equals(dtB)) {
            PlainLiteralParts partsB = parseValidPlainLiteral(lexB);
            if (partsB == null) return false;
            lexB = partsB.text();
            if (partsB.lang().isEmpty()) {
                langB = "";
                dtB = XSD.xstring.getURI();
            } else {
                langB = partsB.lang();
                dtB = RDF.dtLangString.getURI();
            }
        }

        boolean hasLangA = langA != null && !langA.isBlank();
        boolean hasLangB = langB != null && !langB.isBlank();
        if (hasLangA || hasLangB) {
            return hasLangA && hasLangB
                && langA.equalsIgnoreCase(langB)
                && lexA.equals(lexB);
        }
        boolean realA = OWL_RATIONAL.equals(dtA) || XSD_DECIMAL_SUBTYPES.contains(dtA);
        boolean realB = OWL_RATIONAL.equals(dtB) || XSD_DECIMAL_SUBTYPES.contains(dtB);
        if (realA && realB) {
            ExactNumber na = parseExactNumber(lexA, dtA);
            ExactNumber nb = parseExactNumber(lexB, dtB);
            return na != null && nb != null && !na.nan && !nb.nan && na.compareTo(nb) == 0;
        }
        if (XSD_STRING_SUBTYPES.contains(dtA) && XSD_STRING_SUBTYPES.contains(dtB)) {
            return lexA.equals(lexB);
        }
        if (isBinaryDatatype(dtA) || isBinaryDatatype(dtB)) {
            if (!dtA.equals(dtB)) return false;
            byte[] bytesA = decodeBinaryLiteral(lexA, dtA);
            byte[] bytesB = decodeBinaryLiteral(lexB, dtB);
            return bytesA != null && bytesB != null && Arrays.equals(bytesA, bytesB);
        }
        boolean floatA = XSD.xfloat.getURI().equals(dtA);
        boolean floatB = XSD.xfloat.getURI().equals(dtB);
        boolean doubleA = XSD.xdouble.getURI().equals(dtA);
        boolean doubleB = XSD.xdouble.getURI().equals(dtB);
        if (floatA || floatB || doubleA || doubleB) {
            if (!dtA.equals(dtB)) return false;
            if (floatA) {
                Float fa = parseIeeeFloat(lexA);
                Float fb = parseIeeeFloat(lexB);
                // W3C OWL 2 Syntax §4.2: +0.0 and -0.0 are distinct in value-space identity; NaN == NaN
                return fa != null && fb != null && Float.floatToIntBits(fa) == Float.floatToIntBits(fb);
            }
            Double da = parseIeeeDouble(lexA);
            Double db = parseIeeeDouble(lexB);
            return da != null && db != null && Double.doubleToLongBits(da) == Double.doubleToLongBits(db);
        }
        boolean dtTimeA = XSD.dateTime.getURI().equals(dtA) || XSD_DATE_TIME_STAMP.equals(dtA);
        boolean dtTimeB = XSD.dateTime.getURI().equals(dtB) || XSD_DATE_TIME_STAMP.equals(dtB);
        if (dtTimeA && dtTimeB) {
            boolean tzA = EXPLICIT_TZ_RE.matcher(lexA.trim()).matches();
            boolean tzB = EXPLICIT_TZ_RE.matcher(lexB.trim()).matches();
            if (tzA != tzB) return false;
            Integer cmp = compareDateTimeLiterals(lexA, lexB);
            if (cmp != null) return cmp == 0;
        }
        if (XSD.date.getURI().equals(dtA) && XSD.date.getURI().equals(dtB)) {
            Matcher ma = XSD_DATE_RE.matcher(lexA.trim());
            Matcher mb = XSD_DATE_RE.matcher(lexB.trim());
            if (ma.matches() && mb.matches()) {
                boolean tzA = ma.group(2) != null;
                boolean tzB = mb.group(2) != null;
                if (tzA != tzB) return false;
                Integer cmp = compareDateLiterals(lexA, lexB);
                if (cmp != null) return cmp == 0;
            }
        }
        if (XSD.time.getURI().equals(dtA) && XSD.time.getURI().equals(dtB)) {
            boolean tzA = EXPLICIT_TZ_RE.matcher(lexA.trim()).matches();
            boolean tzB = EXPLICIT_TZ_RE.matcher(lexB.trim()).matches();
            if (tzA != tzB) return false;
            Integer cmp = compareTimeLiterals(lexA, lexB);
            if (cmp != null) return cmp == 0;
        }
        try {
            return a.sameValueAs(b);
        } catch (RuntimeException malformed) {
            return a.equals(b);
        }
    }

    public static boolean isValidDateTimeStampLexical(String lex) {
        if (lex == null) return false;
        String trimmed = lex.trim();
        if (!EXPLICIT_TZ_RE.matcher(trimmed).matches()) return false;
        RDFDatatype dt = TypeMapper.getInstance().getSafeTypeByName(XSD.dateTime.getURI());
        return dt == null || dt.isValid(trimmed);
    }

    public static boolean isValidXsdTimeLexical(String lex) {
        if (lex == null) return false;
        String trimmed = lex.trim();
        Matcher m24 = XSD_TIME_24_RE.matcher(trimmed);
        if (m24.matches()) {
            String tz = m24.group(1);
            if (tz == null || "Z".equals(tz)) return true;
            if ("z".equals(tz)) return false;
            try {
                return Math.abs(ZoneOffset.of(tz).getTotalSeconds()) <= 14 * 3600;
            } catch (RuntimeException ex) {
                LOG.debug("Invalid xsd:time timezone offset '{}': {}", tz, ex.getMessage());
                return false;
            }
        }
        RDFDatatype dt = TypeMapper.getInstance().getSafeTypeByName(XSD.time.getURI());
        return dt == null || dt.isValid(trimmed);
    }

    static boolean satisfiesFacetRestriction(Literal lit, String facetUri, Literal facetVal) {
        if (lit == null || facetUri == null || facetVal == null) return true;
        String lex = lit.getLexicalForm();
        String facetLex = facetVal.getLexicalForm();
        if ((XSD.NS + "minLength").equals(facetUri)
            || (XSD.NS + "maxLength").equals(facetUri)
            || (XSD.NS + "length").equals(facetUri)) {
            try {
                int bound = Integer.parseInt(facetLex.trim());
                int actualLen = literalValueLength(lit);
                if ((XSD.NS + "minLength").equals(facetUri)) return actualLen >= bound;
                if ((XSD.NS + "maxLength").equals(facetUri)) return actualLen <= bound;
                return actualLen == bound;
            } catch (RuntimeException invalidBound) {
                return false;
            }
        }
        if ((XSD.NS + "pattern").equals(facetUri)) {
            String targetText = lex;
            if (RDF_PLAIN_LITERAL.equals(effectiveDatatypeUri(lit))) {
                PlainLiteralParts parts = parseValidPlainLiteral(lex);
                if (parts == null) return false;
                targetText = parts.text();
            }
            try {
                return Pattern.compile(facetLex).matcher(targetText).matches();
            } catch (PatternSyntaxException invalidPattern) {
                return false;
            }
        }
        if (RDF_LANG_RANGE.equals(facetUri)) {
            String range = facetLex.trim();
            if (range.isEmpty()) return false;
            String lang = extractLanguageTag(lit);
            if (lang == null || lang.isEmpty()) return false;
            if ("*".equals(range)) return true;
            String normLang = lang.toLowerCase(Locale.ROOT);
            String normRange = range.toLowerCase(Locale.ROOT);
            return normLang.equals(normRange) || normLang.startsWith(normRange + "-");
        }
        if ((XSD.NS + "minInclusive").equals(facetUri)
            || (XSD.NS + "maxInclusive").equals(facetUri)
            || (XSD.NS + "minExclusive").equals(facetUri)
            || (XSD.NS + "maxExclusive").equals(facetUri)) {
            Integer cmp = compareOrderedLiterals(lit, facetVal);
            if (cmp == null) return false;
            if ((XSD.NS + "minInclusive").equals(facetUri)) return cmp >= 0;
            if ((XSD.NS + "maxInclusive").equals(facetUri)) return cmp <= 0;
            if ((XSD.NS + "minExclusive").equals(facetUri)) return cmp > 0;
            return cmp < 0;
        }
        return true;
    }

    private static String extractLanguageTag(Literal lit) {
        if (!lit.getLanguage().isBlank()) return lit.getLanguage().trim();
        if (RDF_PLAIN_LITERAL.equals(effectiveDatatypeUri(lit))) {
            PlainLiteralParts parts = parseValidPlainLiteral(lit.getLexicalForm());
            return parts == null ? null : parts.lang();
        }
        return "";
    }

    static boolean isUnsatisfiableOrderingFacet(String facetUri, Literal facetVal) {
        return isUnsatisfiableOrderingFacet(facetUri, facetVal, List.of());
    }

    static boolean isUnsatisfiableOrderingFacet(String facetUri, Literal facetVal, List<String> baseDatatypeUris) {
        if (facetVal == null) return false;
        String dt = effectiveDatatypeUri(facetVal);
        if (isNumericDatatype(dt)) {
            ExactNumber num = parseExactNumber(facetVal.getLexicalForm(), dt);
            if (num == null || num.nan) return true;
            boolean finiteOnlyBase = baseDatatypeUris != null
                && baseDatatypeUris.stream().anyMatch(OwlDatatypeSemantics::isFiniteOnlyNumericDatatype);
            if ((XSD.NS + "minExclusive").equals(facetUri) && num.infSign > 0) return true;
            if ((XSD.NS + "maxExclusive").equals(facetUri) && num.infSign < 0) return true;
            if (finiteOnlyBase && (XSD.NS + "minInclusive").equals(facetUri) && num.infSign > 0) return true;
            if (finiteOnlyBase && (XSD.NS + "maxInclusive").equals(facetUri) && num.infSign < 0) return true;
        }
        return false;
    }

    static boolean isFiniteOnlyNumericDatatype(String dt) {
        return OWL_REAL.equals(dt) || OWL_RATIONAL.equals(dt) || XSD_DECIMAL_SUBTYPES.contains(dt);
    }

    static boolean hasContradictoryLangRanges(List<String> baseDatatypeUris, List<String> facetUris, List<Literal> facetValues) {
        if (facetUris == null || facetValues == null) return false;
        int count = Math.min(facetUris.size(), facetValues.size());
        List<String> ranges = new ArrayList<>();
        boolean hasLangRange = false;
        for (int i = 0; i < count; i++) {
            if (!RDF_LANG_RANGE.equals(facetUris.get(i))) continue;
            hasLangRange = true;
            Literal val = facetValues.get(i);
            if (val == null) return true;
            String r = val.getLexicalForm().trim();
            if (r.isEmpty()) return true;
            if (!"*".equals(r)) {
                ranges.add(r.toLowerCase(Locale.ROOT));
            }
        }
        if (!hasLangRange) return false;
        if (baseDatatypeUris != null) {
            for (String base : baseDatatypeUris) {
                if (areDisjointDatatypes(base, RDF.dtLangString.getURI())) {
                    return true;
                }
            }
        }
        for (int i = 0; i < ranges.size(); i++) {
            String r1 = ranges.get(i);
            for (int j = i + 1; j < ranges.size(); j++) {
                String r2 = ranges.get(j);
                if (!r1.equals(r2) && !r1.startsWith(r2 + "-") && !r2.startsWith(r1 + "-")) {
                    return true;
                }
            }
        }
        return false;
    }

    static Integer compareOrderedLiterals(Literal left, Literal right) {
        if (left == null || right == null) return null;
        return compareOrderedNodes(left.asNode(), right.asNode());
    }

    static Integer compareOrderedNodes(Node left, Node right) {
        if (left == null || right == null || !left.isLiteral() || !right.isLiteral()) return null;
        String leftDt = effectiveDatatypeUri(left);
        String rightDt = effectiveDatatypeUri(right);
        String leftLex = left.getLiteralLexicalForm();
        String rightLex = right.getLiteralLexicalForm();
        if (isNumericDatatype(leftDt) && isNumericDatatype(rightDt)) {
            ExactNumber a = parseExactNumber(leftLex, leftDt);
            ExactNumber b = parseExactNumber(rightLex, rightDt);
            if (a == null || b == null || a.nan || b.nan) return null;
            return a.compareTo(b);
        }
        if ((XSD.dateTime.getURI().equals(leftDt) || XSD_DATE_TIME_STAMP.equals(leftDt))
            && (XSD.dateTime.getURI().equals(rightDt) || XSD_DATE_TIME_STAMP.equals(rightDt))) {
            return compareDateTimeLiterals(leftLex, rightLex);
        }
        if (XSD.date.getURI().equals(leftDt) && XSD.date.getURI().equals(rightDt)) {
            return compareDateLiterals(leftLex, rightLex);
        }
        if (XSD.time.getURI().equals(leftDt) && XSD.time.getURI().equals(rightDt)) {
            return compareTimeLiterals(leftLex, rightLex);
        }
        return null;
    }

    private static int literalValueLength(Literal lit) {
        String dt = effectiveDatatypeUri(lit);
        String lex = lit.getLexicalForm();
        if (RDF_PLAIN_LITERAL.equals(dt)) {
            PlainLiteralParts parts = parseValidPlainLiteral(lex);
            if (parts == null) return -1;
            String text = parts.text();
            return text.codePointCount(0, text.length());
        }
        if (isBinaryDatatype(dt)) {
            byte[] decoded = decodeBinaryLiteral(lex, dt);
            return decoded == null ? -1 : decoded.length;
        }
        return lex.codePointCount(0, lex.length());
    }

    static boolean hasContradictoryIntegerBounds(List<String> baseDatatypeUris, List<String> facetUris, List<Literal> facetValues) {
        BigInteger[] bounds = computeIntegerBounds(baseDatatypeUris, facetUris, facetValues);
        return bounds != null && bounds[0] != null && bounds[1] != null && bounds[0].compareTo(bounds[1]) > 0;
    }

    /**
     * Computes effective inclusive integer bounds {@code [min, max]} from XSD integer datatype bases and
     * ordering facets; returns {@code null} when no integer base is present, or {@code [1, 0]} when an
     * ordering facet is immediately contradictory (e.g. {@code NaN}, {@code > +INF}, {@code < -INF}).
     */
    static BigInteger[] computeIntegerBounds(List<String> baseDatatypeUris, List<String> facetUris, List<Literal> facetValues) {
        boolean hasIntegerBase = false;
        BigInteger effectiveMin = null;
        BigInteger effectiveMax = null;
        if (baseDatatypeUris != null) {
            for (String dtUri : baseDatatypeUris) {
                if (!XSD_INTEGER_SUBTYPES.contains(dtUri)) continue;
                hasIntegerBase = true;
                BigInteger baseMin = integerDatatypeMin(dtUri);
                BigInteger baseMax = integerDatatypeMax(dtUri);
                if (baseMin != null) {
                    effectiveMin = effectiveMin == null ? baseMin : effectiveMin.max(baseMin);
                }
                if (baseMax != null) {
                    effectiveMax = effectiveMax == null ? baseMax : effectiveMax.min(baseMax);
                }
            }
        }
        if (!hasIntegerBase) return null;
        if (facetUris != null && facetValues != null) {
            int count = Math.min(facetUris.size(), facetValues.size());
            for (int i = 0; i < count; i++) {
                String uri = facetUris.get(i);
                boolean isMinInc = (XSD.NS + "minInclusive").equals(uri);
                boolean isMinExc = (XSD.NS + "minExclusive").equals(uri);
                boolean isMaxInc = (XSD.NS + "maxInclusive").equals(uri);
                boolean isMaxExc = (XSD.NS + "maxExclusive").equals(uri);
                if (!isMinInc && !isMinExc && !isMaxInc && !isMaxExc) continue;
                Literal val = facetValues.get(i);
                ExactNumber num = val == null ? null : parseExactNumber(val.getLexicalForm(), effectiveDatatypeUri(val));
                if (num == null || num.nan) return new BigInteger[]{BigInteger.ONE, BigInteger.ZERO};
                if (isMinInc || isMinExc) {
                    if (num.infSign > 0) return new BigInteger[]{BigInteger.ONE, BigInteger.ZERO};
                    if (num.infSign == 0) {
                        BigInteger[] qr = num.num.divideAndRemainder(num.den);
                        BigInteger bound = qr[1].signum() == 0
                            ? (isMinExc ? qr[0].add(BigInteger.ONE) : qr[0])
                            : (num.num.signum() > 0 ? qr[0].add(BigInteger.ONE) : qr[0]);
                        effectiveMin = effectiveMin == null ? bound : effectiveMin.max(bound);
                    }
                } else {
                    if (num.infSign < 0) return new BigInteger[]{BigInteger.ONE, BigInteger.ZERO};
                    if (num.infSign == 0) {
                        BigInteger[] qr = num.num.divideAndRemainder(num.den);
                        BigInteger bound = qr[1].signum() == 0
                            ? (isMaxExc ? qr[0].subtract(BigInteger.ONE) : qr[0])
                            : (num.num.signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0]);
                        effectiveMax = effectiveMax == null ? bound : effectiveMax.min(bound);
                    }
                }
            }
        }
        return new BigInteger[]{effectiveMin, effectiveMax};
    }

    private static BigInteger integerDatatypeMin(String dtUri) {
        if (XSD.positiveInteger.getURI().equals(dtUri)) return BigInteger.ONE;
        if (XSD.nonNegativeInteger.getURI().equals(dtUri)
            || XSD.unsignedLong.getURI().equals(dtUri)
            || XSD.unsignedInt.getURI().equals(dtUri)
            || XSD.unsignedShort.getURI().equals(dtUri)
            || XSD.unsignedByte.getURI().equals(dtUri)) return BigInteger.ZERO;
        if (XSD.xlong.getURI().equals(dtUri)) return MIN_LONG;
        if (XSD.xint.getURI().equals(dtUri)) return MIN_INT;
        if (XSD.xshort.getURI().equals(dtUri)) return MIN_SHORT;
        if (XSD.xbyte.getURI().equals(dtUri)) return MIN_BYTE;
        return null;
    }

    private static BigInteger integerDatatypeMax(String dtUri) {
        if (XSD.negativeInteger.getURI().equals(dtUri)) return BigInteger.valueOf(-1);
        if (XSD.nonPositiveInteger.getURI().equals(dtUri)) return BigInteger.ZERO;
        if (XSD.xlong.getURI().equals(dtUri)) return MAX_LONG;
        if (XSD.xint.getURI().equals(dtUri)) return MAX_INT;
        if (XSD.xshort.getURI().equals(dtUri)) return MAX_SHORT;
        if (XSD.xbyte.getURI().equals(dtUri)) return MAX_BYTE;
        if (XSD.unsignedLong.getURI().equals(dtUri)) return MAX_ULONG;
        if (XSD.unsignedInt.getURI().equals(dtUri)) return MAX_UINT;
        if (XSD.unsignedShort.getURI().equals(dtUri)) return MAX_USHORT;
        if (XSD.unsignedByte.getURI().equals(dtUri)) return MAX_UBYTE;
        return null;
    }

    private static String effectiveDatatypeUri(Literal lit) {
        if (!lit.getLanguage().isBlank()) return RDF.dtLangString.getURI();
        return lit.getDatatypeURI() != null ? lit.getDatatypeURI() : XSD.xstring.getURI();
    }

    private static String effectiveDatatypeUri(Node node) {
        String lang = node.getLiteralLanguage();
        if (lang != null && !lang.isBlank()) return RDF.dtLangString.getURI();
        return node.getLiteralDatatypeURI() != null ? node.getLiteralDatatypeURI() : XSD.xstring.getURI();
    }

    private static boolean isNumericDatatype(String dt) {
        return OWL_REAL.equals(dt) || OWL_RATIONAL.equals(dt) || XSD_DECIMAL_SUBTYPES.contains(dt)
            || XSD.xfloat.getURI().equals(dt) || XSD.xdouble.getURI().equals(dt);
    }

    private static final class ExactNumber implements Comparable<ExactNumber> {
        final boolean nan;
        final int infSign; // -1 for -INF, +1 for +INF, 0 for finite
        final BigInteger num;
        final BigInteger den;

        private ExactNumber(boolean nan, int infSign, BigInteger num, BigInteger den) {
            this.nan = nan;
            this.infSign = infSign;
            this.num = num;
            this.den = den;
        }

        static ExactNumber nanVal() { return new ExactNumber(true, 0, BigInteger.ZERO, BigInteger.ONE); }
        static ExactNumber infVal(int sign) { return new ExactNumber(false, sign, BigInteger.ZERO, BigInteger.ONE); }
        static ExactNumber finite(BigInteger num, BigInteger den) {
            if (den.signum() < 0) {
                num = num.negate();
                den = den.negate();
            }
            return new ExactNumber(false, 0, num, den);
        }

        @Override
        public int compareTo(ExactNumber o) {
            if (this.infSign != o.infSign) return Integer.compare(this.infSign, o.infSign);
            if (this.infSign != 0) return 0;
            return this.num.multiply(o.den).compareTo(o.num.multiply(this.den));
        }
    }

    private static ExactNumber parseExactNumber(String rawLex, String dt) {
        if (rawLex == null) return null;
        String trimmed = rawLex.trim();
        try {
            if (OWL_RATIONAL.equals(dt)) {
                if (!isValidOwlRationalLexical(trimmed)) return null;
                String[] parts = trimmed.split("/");
                return ExactNumber.finite(new BigInteger(parts[0].trim()), new BigInteger(parts[1].trim()));
            }
            if (XSD.xfloat.getURI().equals(dt) || XSD.xdouble.getURI().equals(dt)) {
                if ("NaN".equals(trimmed)) return ExactNumber.nanVal();
                if ("INF".equals(trimmed) || "+INF".equals(trimmed) || "Infinity".equals(trimmed)) return ExactNumber.infVal(1);
                if ("-INF".equals(trimmed) || "-Infinity".equals(trimmed)) return ExactNumber.infVal(-1);
                if (XSD.xfloat.getURI().equals(dt)) {
                    float f = Float.parseFloat(trimmed);
                    if (Float.isNaN(f)) return ExactNumber.nanVal();
                    if (Float.isInfinite(f)) return ExactNumber.infVal(f > 0 ? 1 : -1);
                    return bigDecimalToExact(BigDecimal.valueOf(f));
                }
                double d = Double.parseDouble(trimmed);
                if (Double.isNaN(d)) return ExactNumber.nanVal();
                if (Double.isInfinite(d)) return ExactNumber.infVal(d > 0 ? 1 : -1);
                return bigDecimalToExact(BigDecimal.valueOf(d));
            }
            return bigDecimalToExact(new BigDecimal(trimmed));
        } catch (RuntimeException ex) {
            LOG.debug("Unparseable numeric literal '{}' for {}: {}", trimmed, dt, ex.getMessage());
            return null;
        }
    }

    private static Float parseIeeeFloat(String rawLex) {
        if (rawLex == null) return null;
        String trimmed = rawLex.trim();
        if ("NaN".equals(trimmed)) return Float.NaN;
        if ("INF".equals(trimmed) || "+INF".equals(trimmed) || "Infinity".equals(trimmed)) return Float.POSITIVE_INFINITY;
        if ("-INF".equals(trimmed) || "-Infinity".equals(trimmed)) return Float.NEGATIVE_INFINITY;
        if (hasJavaOnlyFloatToken(trimmed)) return null;
        try {
            return Float.parseFloat(trimmed);
        } catch (NumberFormatException ex) {
            LOG.debug("Unparseable xsd:float literal '{}': {}", trimmed, ex.getMessage());
            return null;
        }
    }

    private static Double parseIeeeDouble(String rawLex) {
        if (rawLex == null) return null;
        String trimmed = rawLex.trim();
        if ("NaN".equals(trimmed)) return Double.NaN;
        if ("INF".equals(trimmed) || "+INF".equals(trimmed) || "Infinity".equals(trimmed)) return Double.POSITIVE_INFINITY;
        if ("-INF".equals(trimmed) || "-Infinity".equals(trimmed)) return Double.NEGATIVE_INFINITY;
        if (hasJavaOnlyFloatToken(trimmed)) return null;
        try {
            return Double.parseDouble(trimmed);
        } catch (NumberFormatException ex) {
            LOG.debug("Unparseable xsd:double literal '{}': {}", trimmed, ex.getMessage());
            return null;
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

    private static ExactNumber bigDecimalToExact(BigDecimal bd) {
        if (bd.scale() >= 0) {
            return ExactNumber.finite(bd.unscaledValue(), BigInteger.TEN.pow(bd.scale()));
        }
        return ExactNumber.finite(bd.unscaledValue().multiply(BigInteger.TEN.pow(-bd.scale())), BigInteger.ONE);
    }

    private static Integer compareDateLiterals(String leftRaw, String rightRaw) {
        Matcher ml = XSD_DATE_RE.matcher(leftRaw.trim());
        Matcher mr = XSD_DATE_RE.matcher(rightRaw.trim());
        if (!ml.matches() || !mr.matches()) return null;
        try {
            String lDate = ml.group(1);
            String lTz = ml.group(2);
            String rDate = mr.group(1);
            String rTz = mr.group(2);
            if (lTz != null && rTz != null) {
                Instant li = OffsetDateTime.parse(lDate + "T00:00:00" + ("z".equals(lTz) ? "Z" : lTz)).toInstant();
                Instant ri = OffsetDateTime.parse(rDate + "T00:00:00" + ("z".equals(rTz) ? "Z" : rTz)).toInstant();
                return li.compareTo(ri);
            }
            if (lTz == null && rTz == null) {
                return LocalDate.parse(lDate).compareTo(LocalDate.parse(rDate));
            }
            if (lTz != null) {
                Instant li = OffsetDateTime.parse(lDate + "T00:00:00" + ("z".equals(lTz) ? "Z" : lTz)).toInstant();
                Instant rEarliest = OffsetDateTime.parse(rDate + "T00:00:00+14:00").toInstant();
                Instant rLatest = OffsetDateTime.parse(rDate + "T00:00:00-14:00").toInstant();
                if (li.isBefore(rEarliest)) return -1;
                if (li.isAfter(rLatest)) return 1;
                return null;
            }
            Instant ri = OffsetDateTime.parse(rDate + "T00:00:00" + ("z".equals(rTz) ? "Z" : rTz)).toInstant();
            Instant lEarliest = OffsetDateTime.parse(lDate + "T00:00:00+14:00").toInstant();
            Instant lLatest = OffsetDateTime.parse(lDate + "T00:00:00-14:00").toInstant();
            if (lLatest.isBefore(ri)) return -1;
            if (lEarliest.isAfter(ri)) return 1;
            return null;
        } catch (RuntimeException ex) {
            LOG.debug("Unable to compare xsd:date literals '{}' vs '{}': {}", leftRaw, rightRaw, ex.getMessage());
            return null;
        }
    }

    private static Integer compareDateTimeLiterals(String leftRaw, String rightRaw) {
        if (leftRaw == null || rightRaw == null) return null;
        String l = normalizeMidnight24(leftRaw.trim());
        String r = normalizeMidnight24(rightRaw.trim());
        try {
            boolean lTz = EXPLICIT_TZ_RE.matcher(l).matches();
            boolean rTz = EXPLICIT_TZ_RE.matcher(r).matches();
            if (lTz && rTz) {
                Instant li = OffsetDateTime.parse(l).toInstant();
                Instant ri = OffsetDateTime.parse(r).toInstant();
                return li.compareTo(ri);
            }
            if (!lTz && !rTz) {
                return LocalDateTime.parse(l).compareTo(LocalDateTime.parse(r));
            }
            if (lTz) {
                Instant li = OffsetDateTime.parse(l).toInstant();
                LocalDateTime rLocal = LocalDateTime.parse(r);
                Instant rEarliest = rLocal.atOffset(MAX_XSD_OFFSET).toInstant();
                Instant rLatest = rLocal.atOffset(MIN_XSD_OFFSET).toInstant();
                if (li.isBefore(rEarliest)) return -1;
                if (li.isAfter(rLatest)) return 1;
                return null;
            }
            Instant ri = OffsetDateTime.parse(r).toInstant();
            LocalDateTime lLocal = LocalDateTime.parse(l);
            Instant lEarliest = lLocal.atOffset(MAX_XSD_OFFSET).toInstant();
            Instant lLatest = lLocal.atOffset(MIN_XSD_OFFSET).toInstant();
            if (lLatest.isBefore(ri)) return -1;
            if (lEarliest.isAfter(ri)) return 1;
            return null;
        } catch (RuntimeException ex) {
            LOG.debug("Unable to compare xsd:dateTime literals '{}' vs '{}': {}", leftRaw, rightRaw, ex.getMessage());
            return null;
        }
    }

    private static Integer compareTimeLiterals(String leftRaw, String rightRaw) {
        if (leftRaw == null || rightRaw == null) return null;
        String l = normalizeTime24(leftRaw.trim());
        String r = normalizeTime24(rightRaw.trim());
        try {
            boolean lTz = EXPLICIT_TZ_RE.matcher(l).matches();
            boolean rTz = EXPLICIT_TZ_RE.matcher(r).matches();
            if (lTz && rTz) {
                Instant li = OffsetTime.parse(l).atDate(TIME_REF_DATE).toInstant();
                Instant ri = OffsetTime.parse(r).atDate(TIME_REF_DATE).toInstant();
                return li.compareTo(ri);
            }
            if (!lTz && !rTz) {
                return LocalTime.parse(l).compareTo(LocalTime.parse(r));
            }
            if (lTz) {
                Instant li = OffsetTime.parse(l).atDate(TIME_REF_DATE).toInstant();
                LocalTime rLocal = LocalTime.parse(r);
                Instant rEarliest = rLocal.atDate(TIME_REF_DATE).atOffset(MAX_XSD_OFFSET).toInstant();
                Instant rLatest = rLocal.atDate(TIME_REF_DATE).atOffset(MIN_XSD_OFFSET).toInstant();
                if (li.isBefore(rEarliest)) return -1;
                if (li.isAfter(rLatest)) return 1;
                return null;
            }
            Instant ri = OffsetTime.parse(r).atDate(TIME_REF_DATE).toInstant();
            LocalTime lLocal = LocalTime.parse(l);
            Instant lEarliest = lLocal.atDate(TIME_REF_DATE).atOffset(MAX_XSD_OFFSET).toInstant();
            Instant lLatest = lLocal.atDate(TIME_REF_DATE).atOffset(MIN_XSD_OFFSET).toInstant();
            if (lLatest.isBefore(ri)) return -1;
            if (lEarliest.isAfter(ri)) return 1;
            return null;
        } catch (RuntimeException ex) {
            LOG.debug("Unable to compare xsd:time literals '{}' vs '{}': {}", leftRaw, rightRaw, ex.getMessage());
            return null;
        }
    }

    private static String normalizeTrailingZ(String trimmed) {
        return trimmed.endsWith("z") ? trimmed.substring(0, trimmed.length() - 1) + "Z" : trimmed;
    }

    private static String normalizeTime24(String trimmed) {
        Matcher m = XSD_TIME_24_RE.matcher(trimmed);
        if (!m.matches()) return normalizeTrailingZ(trimmed);
        String tz = m.group(1) == null ? "" : ("z".equals(m.group(1)) ? "Z" : m.group(1));
        return "00:00:00" + tz;
    }

    private static String normalizeMidnight24(String trimmed) {
        Matcher m = MIDNIGHT_24_RE.matcher(trimmed);
        if (!m.matches()) return normalizeTrailingZ(trimmed);
        LocalDate nextDay = LocalDate.parse(m.group(1)).plusDays(1);
        String tz = m.group(2) == null ? "" : ("z".equals(m.group(2)) ? "Z" : m.group(2));
        return nextDay + "T00:00:00" + tz;
    }

    private static boolean rationalFitsRange(String lex, String rangeUri) {
        if (!isValidOwlRationalLexical(lex)) return false;
        String[] parts = lex.trim().split("/");
        if (parts.length != 2) return false;
        try {
            BigDecimal num = new BigDecimal(parts[0].trim());
            BigDecimal den = new BigDecimal(parts[1].trim());
            if (den.signum() <= 0) return false;
            BigDecimal quotient = num.divide(den);
            if (XSD.decimal.getURI().equals(rangeUri)) return true;
            BigDecimal stripped = quotient.stripTrailingZeros();
            return stripped.scale() <= 0 && integerFitsRange(stripped.toBigIntegerExact(), rangeUri);
        } catch (RuntimeException nonTerminating) {
            return false;
        }
    }

    static boolean areDisjointDatatypes(String d1, String d2) {
        if (d1 == null || d2 == null || RDFS.Literal.getURI().equals(d1) || RDFS.Literal.getURI().equals(d2)) {
            return false;
        }
        if (d1.equals(d2) || isDatatypeSubsumed(d1, d2) || isDatatypeSubsumed(d2, d1)) return false;
        String f1 = valueSpacePartition(d1);
        String f2 = valueSpacePartition(d2);
        if (f1 != null && f2 != null && !f1.equals(f2)) return true;
        // Disjoint sub-ranges within PlainLiteral or Real
        if ((RDF.dtLangString.getURI().equals(d1) && XSD_STRING_SUBTYPES.contains(d2))
            || (RDF.dtLangString.getURI().equals(d2) && XSD_STRING_SUBTYPES.contains(d1))) {
            return true;
        }
        boolean d1Pos = XSD.positiveInteger.getURI().equals(d1);
        boolean d2Pos = XSD.positiveInteger.getURI().equals(d2);
        boolean d1Neg = XSD.negativeInteger.getURI().equals(d1);
        boolean d2Neg = XSD.negativeInteger.getURI().equals(d2);
        boolean d1NonPos = XSD.nonPositiveInteger.getURI().equals(d1) || d1Neg;
        boolean d2NonPos = XSD.nonPositiveInteger.getURI().equals(d2) || d2Neg;
        boolean d1NonNeg = XSD.nonNegativeInteger.getURI().equals(d1) || d1Pos
            || XSD.unsignedLong.getURI().equals(d1) || XSD.unsignedInt.getURI().equals(d1)
            || XSD.unsignedShort.getURI().equals(d1) || XSD.unsignedByte.getURI().equals(d1);
        boolean d2NonNeg = XSD.nonNegativeInteger.getURI().equals(d2) || d2Pos
            || XSD.unsignedLong.getURI().equals(d2) || XSD.unsignedInt.getURI().equals(d2)
            || XSD.unsignedShort.getURI().equals(d2) || XSD.unsignedByte.getURI().equals(d2);
        return (d1Pos && d2NonPos) || (d2Pos && d1NonPos) || (d1Neg && d2NonNeg) || (d2Neg && d1NonNeg);
    }

    private static String valueSpacePartition(String uri) {
        if (OWL_REAL.equals(uri) || OWL_RATIONAL.equals(uri) || XSD_DECIMAL_SUBTYPES.contains(uri)) return "REAL";
        if (XSD.xfloat.getURI().equals(uri)) return "FLOAT";
        if (XSD.xdouble.getURI().equals(uri)) return "DOUBLE";
        if (RDF_PLAIN_LITERAL.equals(uri) || RDF.dtLangString.getURI().equals(uri) || XSD_STRING_SUBTYPES.contains(uri)) return "PLAIN";
        if (XSD.xboolean.getURI().equals(uri)) return "BOOLEAN";
        if (XSD.dateTime.getURI().equals(uri) || XSD_DATE_TIME_STAMP.equals(uri)) return "DATETIME";
        if (XSD.date.getURI().equals(uri)) return "DATE";
        if (XSD.time.getURI().equals(uri)) return "TIME";
        if (XSD_G_YEAR.equals(uri)) return "GYEAR";
        if (XSD_G_YEAR_MONTH.equals(uri)) return "GYEARMONTH";
        if (XSD_G_MONTH.equals(uri)) return "GMONTH";
        if (XSD_G_MONTH_DAY.equals(uri)) return "GMONTHDAY";
        if (XSD_G_DAY.equals(uri)) return "GDAY";
        if (XSD_DURATION.equals(uri) || XSD_YEAR_MONTH_DURATION.equals(uri) || XSD_DAY_TIME_DURATION.equals(uri)) return "DURATION";
        if (XSD.hexBinary.getURI().equals(uri)) return "HEX_BINARY";
        if (XSD.base64Binary.getURI().equals(uri)) return "BASE64_BINARY";
        if (RDF.dtXMLLiteral.getURI().equals(uri)) return "XML";
        if (XSD.anyURI.getURI().equals(uri)) return "URI";
        return null;
    }
}
