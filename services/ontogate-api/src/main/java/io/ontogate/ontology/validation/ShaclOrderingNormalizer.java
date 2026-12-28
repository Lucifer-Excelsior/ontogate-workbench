// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import org.apache.jena.atlas.io.IndentedWriter;
import org.apache.jena.graph.Node;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.riot.out.NodeFmtLib;
import org.apache.jena.riot.out.NodeFormatter;
import org.apache.jena.shacl.Shapes;
import org.apache.jena.shacl.engine.ValidationContext;
import org.apache.jena.shacl.engine.constraint.ConstraintOp1;
import org.apache.jena.shacl.engine.constraint.ConstraintOpN;
import org.apache.jena.shacl.engine.constraint.ConstraintTerm;
import org.apache.jena.shacl.engine.constraint.LessThanConstraint;
import org.apache.jena.shacl.engine.constraint.LessThanOrEqualsConstraint;
import org.apache.jena.shacl.engine.constraint.QualifiedValueShape;
import org.apache.jena.shacl.engine.constraint.ValueMaxExclusiveConstraint;
import org.apache.jena.shacl.engine.constraint.ValueMaxInclusiveConstraint;
import org.apache.jena.shacl.engine.constraint.ValueMinExclusiveConstraint;
import org.apache.jena.shacl.engine.constraint.ValueMinInclusiveConstraint;
import org.apache.jena.shacl.engine.constraint.ValueRangeConstraint;
import org.apache.jena.shacl.parser.Constraint;
import org.apache.jena.shacl.parser.ConstraintVisitor;
import org.apache.jena.shacl.parser.Shape;
import org.apache.jena.shacl.validation.ReportItem;
import org.apache.jena.sparql.expr.Expr;
import org.apache.jena.sparql.expr.ExprNotComparableException;
import org.apache.jena.sparql.expr.NodeValue;
import org.apache.jena.sparql.expr.ValueSpace;
import org.apache.jena.sparql.path.Path;
import org.apache.jena.vocabulary.XSD;

/**
 * Normalizes parsed Apache Jena SHACL shapes so value-range ({@code sh:minInclusive},
 * {@code sh:maxInclusive}, {@code sh:minExclusive}, {@code sh:maxExclusive}) and property-pair
 * ({@code sh:lessThan}, {@code sh:lessThanOrEquals}) constraints follow W3C SHACL Core §4.4/§4.5
 * and SPARQL 1.1 §17.3 ordering semantics:
 * <ul>
 *   <li>IEEE-754 {@code NaN} (and ill-typed {@code xsd:float}/{@code xsd:double} literals) are unordered
 *       — every {@code <, <=, >, >=} comparison yields a violation (never {@code NaN > +INF});</li>
 *   <li>Signed zeros {@code -0.0} and {@code +0.0} compare equal across {@code xsd:float},
 *       {@code xsd:double}, {@code xsd:decimal}, and {@code xsd:integer} subtypes.</li>
 * </ul>
 */
final class ShaclOrderingNormalizer {

    private ShaclOrderingNormalizer() {}

    static Shapes parseSparqlCompliantShapes(Model shapesModel) {
        Shapes parsed = Shapes.parse(shapesModel.getGraph());
        Set<Shape> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Iterator<Shape> all = parsed.iteratorAll();
        while (all.hasNext()) {
            normalizeShape(all.next(), visited);
        }
        return parsed;
    }

    private static void normalizeShape(Shape shape, Set<Shape> visited) {
        if (shape == null || !visited.add(shape)) return;
        Collection<Constraint> constraints = shape.getConstraints();
        if (constraints instanceof List<Constraint> list) {
            for (int i = 0; i < list.size(); i++) {
                Constraint current = list.get(i);
                Constraint replaced = wrapOrderingConstraint(current);
                if (replaced != current) {
                    list.set(i, replaced);
                }
                descendConstraint(replaced, visited);
            }
        } else if (constraints != null && !constraints.isEmpty()) {
            List<Constraint> snapshot = new ArrayList<>(constraints);
            boolean changed = false;
            for (int i = 0; i < snapshot.size(); i++) {
                Constraint current = snapshot.get(i);
                Constraint replaced = wrapOrderingConstraint(current);
                if (replaced != current) {
                    snapshot.set(i, replaced);
                    changed = true;
                }
                descendConstraint(replaced, visited);
            }
            if (changed) {
                constraints.clear();
                constraints.addAll(snapshot);
            }
        }
        if (shape.getPropertyShapes() != null) {
            for (Shape propShape : shape.getPropertyShapes()) {
                normalizeShape(propShape, visited);
            }
        }
    }

    private static void descendConstraint(Constraint constraint, Set<Shape> visited) {
        if (constraint instanceof ConstraintOp1 op1) {
            normalizeShape(op1.getOther(), visited);
        } else if (constraint instanceof ConstraintOpN opN) {
            if (opN.getOthers() != null) {
                for (Shape sub : opN.getOthers()) {
                    normalizeShape(sub, visited);
                }
            }
        } else if (constraint instanceof QualifiedValueShape qvs) {
            normalizeShape(qvs.getSub(), visited);
        }
    }

    private static Constraint wrapOrderingConstraint(Constraint constraint) {
        if (constraint instanceof SparqlValueRangeConstraint
            || constraint instanceof SparqlLessThanConstraint
            || constraint instanceof SparqlLessThanOrEqualsConstraint) {
            return constraint;
        }
        if (constraint instanceof ValueMinInclusiveConstraint v) {
            return new SparqlValueRangeConstraint(v, BoundKind.MIN_INCLUSIVE);
        }
        if (constraint instanceof ValueMaxInclusiveConstraint v) {
            return new SparqlValueRangeConstraint(v, BoundKind.MAX_INCLUSIVE);
        }
        if (constraint instanceof ValueMinExclusiveConstraint v) {
            return new SparqlValueRangeConstraint(v, BoundKind.MIN_EXCLUSIVE);
        }
        if (constraint instanceof ValueMaxExclusiveConstraint v) {
            return new SparqlValueRangeConstraint(v, BoundKind.MAX_EXCLUSIVE);
        }
        if (constraint instanceof LessThanConstraint lt) {
            return new SparqlLessThanConstraint(lt.getValue());
        }
        if (constraint instanceof LessThanOrEqualsConstraint lte) {
            return new SparqlLessThanOrEqualsConstraint(lte.getValue());
        }
        return constraint;
    }

    static boolean isIeeeNanOrInvalidFloatDouble(Node node) {
        if (node == null || !node.isLiteral()) return false;
        String dt = node.getLiteralDatatypeURI();
        if (!XSD.xfloat.getURI().equals(dt) && !XSD.xdouble.getURI().equals(dt)) {
            return false;
        }
        String lex = node.getLiteralLexicalForm();
        if (lex == null) return true;
        String trimmed = lex.trim();
        if ("NaN".equals(trimmed)) return true;
        if ("INF".equals(trimmed) || "+INF".equals(trimmed) || "-INF".equals(trimmed)
            || "Infinity".equals(trimmed) || "-Infinity".equals(trimmed)) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == 'x' || c == 'X' || c == 'f' || c == 'F' || c == 'd' || c == 'D' || c == 'p' || c == 'P') {
                return true;
            }
        }
        try {
            if (XSD.xfloat.getURI().equals(dt)) {
                return Float.isNaN(Float.parseFloat(trimmed));
            }
            return Double.isNaN(Double.parseDouble(trimmed));
        } catch (NumberFormatException ex) {
            return true;
        }
    }

    private static boolean isTemporalDatatype(String dt) {
        return XSD.dateTime.getURI().equals(dt)
            || (XSD.NS + "dateTimeStamp").equals(dt)
            || XSD.date.getURI().equals(dt)
            || XSD.time.getURI().equals(dt);
    }

    private static boolean isLanguageTagged(Node node) {
        String lang = node.getLiteralLanguage();
        return lang != null && !lang.isBlank();
    }

    private static int compareSparqlLiterals(Node n1, Node n2) {
        if (n1 == null || n2 == null || !n1.isLiteral() || !n2.isLiteral()) {
            return Expr.CMP_INDETERMINATE;
        }
        if (isIeeeNanOrInvalidFloatDouble(n1) || isIeeeNanOrInvalidFloatDouble(n2)) {
            return Expr.CMP_INDETERMINATE;
        }
        if (isLanguageTagged(n1) || isLanguageTagged(n2)) {
            return Expr.CMP_INDETERMINATE;
        }
        Integer ordered = OwlDatatypeSemantics.compareOrderedNodes(n1, n2);
        if (ordered != null) {
            return ordered < 0 ? Expr.CMP_LESS : (ordered > 0 ? Expr.CMP_GREATER : Expr.CMP_EQUAL);
        }
        String dt1 = n1.getLiteralDatatypeURI();
        String dt2 = n2.getLiteralDatatypeURI();
        if (isTemporalDatatype(dt1) || isTemporalDatatype(dt2)) {
            // Indeterminate naive-vs-timezone temporal order or mismatched temporal datatypes:
            // never fall back to Jena's local-timezone comparator.
            return Expr.CMP_INDETERMINATE;
        }
        if (XSD.anyURI.getURI().equals(dt1) || XSD.anyURI.getURI().equals(dt2)) {
            return Expr.CMP_INDETERMINATE;
        }
        try {
            NodeValue nv1 = NodeValue.makeNode(n1);
            NodeValue nv2 = NodeValue.makeNode(n2);
            ValueSpace vs = NodeValue.classifyValueOp(nv1, nv2);
            if (vs == ValueSpace.VSPACE_DIFFERENT || vs == ValueSpace.VSPACE_UNKNOWN) {
                return Expr.CMP_INDETERMINATE;
            }
            return NodeValue.compare(nv1, nv2);
        } catch (ExprNotComparableException ex) {
            return Expr.CMP_INDETERMINATE;
        }
    }

    private enum BoundKind {
        MIN_INCLUSIVE(">="),
        MAX_INCLUSIVE("<="),
        MIN_EXCLUSIVE(">"),
        MAX_EXCLUSIVE("<");

        final String op;
        BoundKind(String op) { this.op = op; }

        boolean matchesOrdered(int cmp) {
            return switch (this) {
                case MIN_INCLUSIVE -> cmp >= 0;
                case MAX_INCLUSIVE -> cmp <= 0;
                case MIN_EXCLUSIVE -> cmp > 0;
                case MAX_EXCLUSIVE -> cmp < 0;
            };
        }

        boolean matchesExprCmp(int exprCmp) {
            return switch (this) {
                case MIN_INCLUSIVE -> exprCmp == Expr.CMP_GREATER || exprCmp == Expr.CMP_EQUAL;
                case MAX_INCLUSIVE -> exprCmp == Expr.CMP_LESS || exprCmp == Expr.CMP_EQUAL;
                case MIN_EXCLUSIVE -> exprCmp == Expr.CMP_GREATER;
                case MAX_EXCLUSIVE -> exprCmp == Expr.CMP_LESS;
            };
        }
    }

    private static final class SparqlValueRangeConstraint extends ConstraintTerm {
        private final ValueRangeConstraint delegate;
        private final NodeValue boundNodeValue;
        private final Node boundNode;
        private final BoundKind kind;

        SparqlValueRangeConstraint(ValueRangeConstraint delegate, BoundKind kind) {
            this.delegate = delegate;
            this.boundNodeValue = delegate.getNodeValue();
            this.boundNode = boundNodeValue == null ? null : boundNodeValue.asNode();
            this.kind = kind;
        }

        @Override
        protected ReportItem validate(ValidationContext vCxt, Node n) {
            int cmp = compareSparqlLiterals(n, boundNode);
            return kind.matchesExprCmp(cmp) ? null : new ReportItem(errorMessage(n), n);
        }

        private String errorMessage(Node n) {
            return delegate.toString() + " : value " + NodeFmtLib.displayStr(n)
                + " is not " + kind.op + " " + NodeFmtLib.displayStr(boundNode);
        }

        @Override
        public Node getComponent() {
            return delegate.getComponent();
        }

        @Override
        public void visit(ConstraintVisitor visitor) {
            delegate.visit(visitor);
        }

        @Override
        public void printCompact(IndentedWriter out, NodeFormatter nodeFmt) {
            delegate.printCompact(out, nodeFmt);
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    private static final class SparqlLessThanConstraint extends LessThanConstraint {
        SparqlLessThanConstraint(Node value) {
            super(value);
        }

        @Override
        public void validate(ValidationContext vCxt, Shape shape, Node focusNode, Path path,
                             Set<Node> pathNodes, Set<Node> compareNodes) {
            for (Node vn : pathNodes) {
                for (Node cn : compareNodes) {
                    int r = sparqlCompare(vn, cn);
                    boolean passed = (r == Expr.CMP_LESS);
                    if (!passed) {
                        String msg = toString() + " : value " + NodeFmtLib.displayStr(vn)
                            + " is not less than " + NodeFmtLib.displayStr(cn);
                        vCxt.reportEntry(msg, shape, focusNode, path, vn, this);
                    }
                    vCxt.notifyValidationListener(() -> makeEventSingleCompareNode(vCxt, shape, focusNode, path, vn, cn, passed));
                }
            }
        }

        @Override
        protected int compare(Node n1, Node n2) {
            return sparqlCompare(n1, n2);
        }

        private int sparqlCompare(Node n1, Node n2) {
            return compareSparqlLiterals(n1, n2);
        }
    }

    private static final class SparqlLessThanOrEqualsConstraint extends LessThanOrEqualsConstraint {
        SparqlLessThanOrEqualsConstraint(Node value) {
            super(value);
        }

        @Override
        public void validate(ValidationContext vCxt, Shape shape, Node focusNode, Path path,
                             Set<Node> pathNodes, Set<Node> compareNodes) {
            for (Node vn : pathNodes) {
                for (Node cn : compareNodes) {
                    int r = sparqlCompare(vn, cn);
                    boolean passed = (r == Expr.CMP_LESS || r == Expr.CMP_EQUAL);
                    if (!passed) {
                        String msg = toString() + " : value " + NodeFmtLib.displayStr(vn)
                            + " is not less than or equal to " + NodeFmtLib.displayStr(cn);
                        vCxt.reportEntry(msg, shape, focusNode, path, vn, this);
                    }
                    vCxt.notifyValidationListener(() -> makeEventSingleCompareNode(vCxt, shape, focusNode, path, vn, cn, passed));
                }
            }
        }

        @Override
        protected int compare(Node n1, Node n2) {
            return sparqlCompare(n1, n2);
        }

        private int sparqlCompare(Node n1, Node n2) {
            return compareSparqlLiterals(n1, n2);
        }
    }
}
