// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.net.URI;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.StmtIterator;

import io.ontogate.ontology.changes.ChangeSetRejectedException;

/**
 * Shared RFC 3986 / RFC 3987 absolute IRI, W3C Turtle 1.1 BCP-47 language-tag,
 * and ReDoS-safe regular-expression syntax validator.
 */
public final class IriSyntax {
    private static final String FORBIDDEN = "<>\"{}|\\^`";
    /** W3C Turtle 1.1 Grammar [144s] LANGTAG: [a-zA-Z]+ ('-' [a-zA-Z0-9]+)* (bounded to <= 64 chars). */
    private static final Pattern BCP47_TURTLE_LANGTAG =
        Pattern.compile("^[A-Za-z]{1,8}(?:-[A-Za-z0-9]{1,8}){0,7}$");
    private static final int MAX_REGEX_LENGTH = 256;
    private static final Property SH_PATTERN =
        ResourceFactory.createProperty("http://www.w3.org/ns/shacl#", "pattern");

    private IriSyntax() {}

    public static String requireValidAbsoluteIri(String iri, String fieldName) {
        if (iri == null || iri.isBlank()) {
            throw new ChangeSetRejectedException(fieldName + " must be a non-empty absolute IRI");
        }
        String trimmed = iri.trim();
        if (!trimmed.equals(iri)) {
            throw new ChangeSetRejectedException(fieldName + " must not contain leading or trailing whitespace");
        }
        for (int i = 0; i < iri.length(); i++) {
            char ch = iri.charAt(i);
            if (Character.isWhitespace(ch) || ch <= 0x20 || ch == 0x7F || FORBIDDEN.indexOf(ch) >= 0) {
                throw new ChangeSetRejectedException(fieldName + " contains invalid IRI characters: " + fieldName);
            }
        }
        try {
            URI parsed = URI.create(iri);
            if (!parsed.isAbsolute() || parsed.getScheme() == null || parsed.getScheme().isBlank()) {
                throw new ChangeSetRejectedException(fieldName + " must be an absolute IRI with a scheme");
            }
        } catch (IllegalArgumentException error) {
            throw new ChangeSetRejectedException(fieldName + " is not a valid absolute IRI");
        }
        return iri;
    }

    /**
     * Validates a W3C Turtle 1.1 / BCP-47 language tag (e.g., {@code en}, {@code zh-CN}, {@code es-419}).
     * Rejects underscores ({@code en_US}), whitespace, quotes, and control characters that would emit invalid Turtle.
     */
    public static String requireValidLanguageTag(String tag, String fieldName) {
        if (tag == null || tag.isBlank()) {
            throw new ChangeSetRejectedException(fieldName + " must be a non-empty BCP-47 language tag");
        }
        String trimmed = tag.trim();
        if (!trimmed.equals(tag) || trimmed.length() > 64 || !BCP47_TURTLE_LANGTAG.matcher(trimmed).matches()) {
            throw new ChangeSetRejectedException(
                fieldName + " must be a valid BCP-47 language tag (letters/digits separated by hyphens, e.g. 'en' or 'zh-CN'): " + tag
            );
        }
        return trimmed;
    }

    /**
     * Validates a user-supplied regular expression for syntax and catastrophic backtracking (ReDoS) safety:
     * caps pattern length at 256 chars, rejects backreferences ({@code \1}..{@code \9}) and lookbehind/nested
     * unbounded or large repetition quantifiers (e.g. {@code (a+)+}, {@code ([a-z]*)*}, {@code (a|aa)+}).
     */
    public static String requireSafeRegexPattern(String regex, String fieldName) {
        if (regex == null || regex.isEmpty()) {
            throw new ChangeSetRejectedException(fieldName + " must not be empty");
        }
        if (regex.length() > MAX_REGEX_LENGTH) {
            throw new ChangeSetRejectedException(fieldName + " exceeds maximum length of " + MAX_REGEX_LENGTH + " characters");
        }
        try {
            Pattern.compile(regex);
        } catch (PatternSyntaxException exception) {
            throw new ChangeSetRejectedException(fieldName + " is not a valid regular expression");
        }
        if (hasUnsafeBacktrackingConstruct(regex)) {
            throw new ChangeSetRejectedException(
                fieldName + " contains nested quantifiers, backreferences, or backtracking constructs rejected for ReDoS safety"
            );
        }
        return regex;
    }

    public static void validateModelShaclPatterns(Model shapes) {
        if (shapes == null || shapes.isEmpty()) return;
        StmtIterator it = shapes.listStatements(null, SH_PATTERN, (RDFNode) null);
        while (it.hasNext()) {
            RDFNode obj = it.next().getObject();
            if (!obj.isLiteral()) {
                throw new ChangeSetRejectedException("sh:pattern value must be a string literal");
            }
            requireSafeRegexPattern(obj.asLiteral().getLexicalForm(), "sh:pattern");
        }
    }

    private static boolean hasUnsafeBacktrackingConstruct(String regex) {
        int len = regex.length();
        // Track group stack: each entry records whether the group body contained a quantifier or alternation
        boolean[] groupHasQuantifier = new boolean[len + 1];
        boolean[] groupHasAlternation = new boolean[len + 1];
        int depth = 0;
        boolean inCharClass = false;
        boolean prevWasOpenParen = false;
        boolean prevWasQuantifier = false;
        int unboundedQuantifierCount = 0;
        for (int i = 0; i < len; i++) {
            char c = regex.charAt(i);
            if (c == '\\') {
                if (i + 1 < len) {
                    char next = regex.charAt(i + 1);
                    // Reject backreferences \1..\9 and \k<name> (NP-complete matching)
                    if (!inCharClass && ((next >= '1' && next <= '9') || next == 'k')) {
                        return true;
                    }
                    i++;
                }
                prevWasOpenParen = false;
                prevWasQuantifier = false;
                continue;
            }
            if (c == '[' && !inCharClass) {
                inCharClass = true;
                prevWasOpenParen = false;
                prevWasQuantifier = false;
                continue;
            }
            if (c == ']' && inCharClass) {
                inCharClass = false;
                prevWasOpenParen = false;
                prevWasQuantifier = false;
                continue;
            }
            if (inCharClass) continue;

            if (c == '(') {
                depth++;
                groupHasQuantifier[depth] = false;
                groupHasAlternation[depth] = false;
                prevWasOpenParen = true;
                prevWasQuantifier = false;
            } else if (c == ')' && depth > 0) {
                boolean innerQuant = groupHasQuantifier[depth];
                boolean innerAlt = groupHasAlternation[depth];
                depth--;
                // Propagate inner quantifier flag to enclosing group
                if (innerQuant) groupHasQuantifier[depth] = true;
                // Check if this closing group is immediately followed by a repetition quantifier
                if (i + 1 < len && isRepetitionStart(regex, i + 1)) {
                    if (innerQuant || innerAlt) {
                        return true;
                    }
                    groupHasQuantifier[depth] = true;
                }
                prevWasOpenParen = false;
                prevWasQuantifier = false;
            } else if (c == '|') {
                groupHasAlternation[depth] = true;
                prevWasOpenParen = false;
                prevWasQuantifier = false;
            } else if (c == '?') {
                // '?' immediately following '(' starts a group prefix ((?:, (?=, (?!, (?i), etc.), not a quantifier
                if (!prevWasOpenParen) {
                    groupHasQuantifier[depth] = true;
                    prevWasQuantifier = true;
                } else {
                    prevWasQuantifier = false;
                }
                prevWasOpenParen = false;
            } else if (c == '+' || c == '*') {
                groupHasQuantifier[depth] = true;
                boolean isPossessiveModifier = c == '+' && prevWasQuantifier;
                if (!isPossessiveModifier) {
                    unboundedQuantifierCount++;
                    if (unboundedQuantifierCount >= 4) {
                        return true;
                    }
                }
                prevWasOpenParen = false;
                prevWasQuantifier = true;
            } else if (c == '{') {
                int close = regex.indexOf('}', i + 1);
                if (close > i + 1) {
                    String spec = regex.substring(i + 1, close);
                    if (isQuantifierBrace(spec)) {
                        if (exceedsBoundedBrace(spec)) return true;
                        groupHasQuantifier[depth] = true;
                        if (spec.endsWith(",")) {
                            unboundedQuantifierCount++;
                            if (unboundedQuantifierCount >= 4) {
                                return true;
                            }
                        }
                        i = close;
                        prevWasOpenParen = false;
                        prevWasQuantifier = true;
                        continue;
                    }
                }
                prevWasOpenParen = false;
                prevWasQuantifier = false;
            } else {
                prevWasOpenParen = false;
                prevWasQuantifier = false;
            }
        }
        return false;
    }

    private static boolean isRepetitionStart(String regex, int idx) {
        char c = regex.charAt(idx);
        if (c == '+' || c == '*') return true;
        if (c == '{') {
            int close = regex.indexOf('}', idx + 1);
            if (close > idx + 1) {
                String spec = regex.substring(idx + 1, close);
                if (isQuantifierBrace(spec)) {
                    return !spec.equals("0") && !spec.equals("1") && !spec.equals("0,1");
                }
            }
        }
        return false;
    }

    private static boolean isQuantifierBrace(String spec) {
        return spec.matches("^\\d+(?:,\\d*)?$");
    }

    private static boolean exceedsBoundedBrace(String spec) {
        for (String part : spec.split(",")) {
            if (!part.isEmpty()) {
                try {
                    if (Integer.parseInt(part) > 256) return true;
                } catch (NumberFormatException overflow) {
                    return true;
                }
            }
        }
        return false;
    }
}
