// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.ConnectorModels.MaskingRule;
import static io.ontogate.ontology.solution.ConnectorModels.QueryColumn;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.ontogate.ontology.security.AccessDeniedException;

/**
 * Stateful read-only SQL lexer, physical JDBC metadata unwrapping, and projection
 * column-masking firewall (extracted from {@link DatabaseConnectorService}).
 */
public final class SqlMaskingFirewall {
    private static final Pattern SAFE_SELECT = Pattern.compile("(?is)^\\s*select\\s+.+");
    private static final Pattern FORBIDDEN_SQL = Pattern.compile(
        "(?i)\\b(insert|update|delete|merge|upsert|drop|alter|create|truncate|grant|revoke|call|execute|copy|vacuum|analyze|attach|detach|refresh|reindex|cluster|comment|lock|into)\\b|\\bfor\\s+(no\\s+key\\s+update|key\\s+share|update|share)\\b"
    );
    private static final Pattern FORBIDDEN_SYSTEM_CATALOG = Pattern.compile(
        "(?i)\\b(pg_[a-z0-9_]+|information_schema|performance_schema|mysql|sys|current_user|session_user|system_user|current_catalog|current_role|current_schema|_?(?:regclass|regrole|regnamespace|regproc|regprocedure|regoper|regoperator|regtype|regconfig|regdictionary|regcollation))\\b"
    );
    private static final Pattern FORBIDDEN_FUNCTION = Pattern.compile(
        "(?i)\\b(lo_[a-z0-9_]+|dblink[a-z0-9_]*|[a-z0-9_]*_to_xml[a-z0-9_]*|set_config|current_setting|nextval|setval|txid_[a-z0-9_]+|pg_sleep|pg_read_[a-z0-9_]+|pg_ls_[a-z0-9_]+|pg_stat_[a-z0-9_]+|load_file|sleep|benchmark|get_lock|is_free_lock|is_used_lock|release_lock|release_all_locks|inet_server_addr|inet_server_port|inet_client_addr|inet_client_port|version|current_database|current_schema|current_schemas|current_query|to_regclass|to_regrole|to_regnamespace|to_regproc|to_regprocedure|to_regoper|to_regoperator|to_regtype|to_regtypemod|to_regcollation|to_regdictionary|format_type|obj_description|col_description|shobj_description|has_[a-z0-9_]+_privilege|ts_stat|ts_debug|ts_lexize|ts_parse|ts_token_type|row_security_active|xmltable|aclexplode|makeaclitem|brin_summarize_new_values|brin_summarize_range|brin_desummarize_range|gin_clean_pending_list)\\s*\\("
    );
    static final Pattern PARAMETER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final int MAXIMUM_CELL_CHARS = 2_000;

    private static final Class<?> PG_RESULT_SET_METADATA_IFACE;
    private static final java.lang.reflect.Method PG_GET_BASE_COLUMN_NAME;
    static {
        Class<?> iface = null;
        java.lang.reflect.Method method = null;
        try {
            iface = Class.forName("org.postgresql.PGResultSetMetaData");
            method = iface.getMethod("getBaseColumnName", int.class);
        } catch (ReflectiveOperationException ignored) {
        }
        PG_RESULT_SET_METADATA_IFACE = iface;
        PG_GET_BASE_COLUMN_NAME = method;
    }

    private static final Set<String> SQL_PROJECTION_STOP_KEYWORDS = Set.of(
        "from", "where", "group", "having", "window", "union", "intersect", "except",
        "order", "limit", "offset", "fetch", "for", "into"
    );
    private static final Set<String> SQL_NON_COLUMN_KEYWORDS = Set.of(
        "select", "distinct", "all", "as", "from", "where", "group", "by", "having",
        "window", "union", "intersect", "except", "order", "asc", "desc", "nulls",
        "first", "last", "limit", "offset", "fetch", "case", "when", "then", "else",
        "end", "and", "or", "not", "is", "null", "true", "false", "in", "between",
        "like", "ilike", "similar", "to", "exists", "cast", "over", "partition",
        "filter", "within", "on", "join", "inner", "left", "right", "full", "outer", "cross"
    );
    private static final Set<String> FORBIDDEN_DERIVED_COMPOSITE_TYPES = Set.of(
        "record", "_record", "json", "_json", "jsonb", "_jsonb", "xml", "_xml", "hstore", "_hstore"
    );
    private static final Set<String> FORBIDDEN_MASKED_ROW_FUNCTIONS = Set.of(
        "row_to_json", "to_json", "to_jsonb", "json_agg", "jsonb_agg",
        "json_agg_strict", "jsonb_agg_strict",
        "json_object_agg", "jsonb_object_agg",
        "json_object_agg_strict", "jsonb_object_agg_strict",
        "json_object_agg_unique", "jsonb_object_agg_unique",
        "json_object_agg_unique_strict", "jsonb_object_agg_unique_strict",
        "json_build_object", "jsonb_build_object",
        "json_build_array", "jsonb_build_array", "json_object", "jsonb_object",
        "json_array", "json_scalar", "json_serialize",
        "json_to_record", "jsonb_to_record", "json_to_recordset", "jsonb_to_recordset",
        "json_populate_record", "jsonb_populate_record", "json_populate_recordset", "jsonb_populate_recordset",
        "record_out", "record_send",
        "hstore", "xmlelement", "xmlforest", "xmlagg", "xmlconcat",
        "table_to_xml", "query_to_xml", "cursor_to_xml",
        "quote_literal", "quote_nullable", "quote_ident", "format", "concat", "concat_ws",
        "md5", "hashtext", "hashtextextended", "pg_column_size", "pg_typeof", "text",
        "cstring_out", "any_out", "anyelement_out", "anynonarray_out",
        "anycompatible_out", "anycompatiblearray_out", "anycompatiblenonarray_out",
        "anycompatiblerange_out", "anycompatiblemultirange_out",
        "anyarray_out", "anyrange_out", "anymultirange_out", "anyenum_out",
        "json_out", "jsonb_out", "xml_out", "hstore_out",
        "array_to_json", "to_tsvector", "ts_stat",
        "array_agg", "any_value", "hash_record", "hash_record_extended",
        "record_image_send", "record_image_eq", "record_image_cmp"
    );
    private static final Set<String> SQL_FROM_LIST_STOP_KEYWORDS = Set.of(
        "where", "group", "having", "window", "union", "intersect", "except",
        "order", "limit", "offset", "fetch", "for", "into"
    );
    private static final Set<String> SQL_JOIN_MODIFIERS = Set.of(
        "inner", "left", "right", "full", "outer", "cross"
    );
    private static final Set<String> FORBIDDEN_MASKED_CLAUSE_KEYWORDS = Set.of(
        "with", "values", "table", "lateral", "rows", "xmltable", "json_table", "tablesample", "only", "natural"
    );
    private static final Set<String> SQL_SET_OP_KEYWORDS = Set.of("union", "intersect", "except");
    private static final Set<String> EXPR_ENDING_KEYWORDS = Set.of("end", "null", "true", "false");

    private enum SqlTokKind { LITERAL, QUOTED_IDENT, WORD, SYMBOL, OTHER }
    private record SqlTok(SqlTokKind kind, String text, String lower) {}

    record CompiledSql(String sql, List<String> parameterNames) {}

    private SqlMaskingFirewall() {}

    static String validateSql(String sql) {
        String value = sql == null ? "" : sql.trim();
        require(value.length() <= 10_000, "SQL statement exceeds 10,000 characters");
        require(value.indexOf('\0') < 0, "SQL statement contains illegal null byte");
        String lexed = lexReadOnlySql(value);
        require(SAFE_SELECT.matcher(lexed).matches(), "Only SELECT statements are allowed");
        require(!FORBIDDEN_SQL.matcher(lexed).find(), "SQL contains a forbidden operation");
        require(!FORBIDDEN_SYSTEM_CATALOG.matcher(lexed).find(), "SQL references a restricted system catalog or function");
        require(!FORBIDDEN_FUNCTION.matcher(lexed).find(), "SQL contains a forbidden function");
        verifyNoStandaloneUserKeyword(value);
        return value;
    }

    private static void verifyNoStandaloneUserKeyword(String sql) {
        List<SqlTok> tokens = tokenizeProjectionSql(sql);
        int n = tokens.size();
        for (int k = 0; k < n; k++) {
            SqlTok cur = tokens.get(k);
            if (cur.kind() == SqlTokKind.WORD && "user".equals(cur.lower())) {
                boolean precededByDot = k > 0 && tokens.get(k - 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k - 1).text());
                boolean followedByDot = k + 1 < n && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k + 1).text());
                boolean isNamedParam = k > 0
                    && tokens.get(k - 1).kind() == SqlTokKind.OTHER
                    && tokens.get(k - 1).text().endsWith(":")
                    && !tokens.get(k - 1).text().endsWith("::");
                boolean precededByAs = k > 0 && tokens.get(k - 1).kind() == SqlTokKind.WORD && "as".equals(tokens.get(k - 1).lower());
                if (!precededByDot && !followedByDot && !isNamedParam && !precededByAs) {
                    throw new AccessDeniedException(422, "SQL references a restricted system catalog or function");
                }
            }
        }
    }

    static String lexReadOnlySql(String value) {
        StringBuilder out = new StringBuilder(value.length());
        final int NORMAL = 0, SINGLE_QUOTE = 1, DOUBLE_QUOTE = 2;
        int state = NORMAL;
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            require(c != '\\', "Backslash escapes are not allowed in read-only SQL");
            if (state == NORMAL) {
                require(c != ';', "Multiple statements and semicolons are not allowed");
                require(c != '$', "Dollar-quoted SQL strings and positional parameters are not allowed");
                require(c != '#', "SQL comments are not allowed");
                require(c != '`', "Backtick-quoted SQL identifiers are not allowed");
                if (c == '-' && i + 1 < len && value.charAt(i + 1) == '-') {
                    throw new AccessDeniedException(422, "SQL comments are not allowed");
                }
                if ((c == '/' && i + 1 < len && value.charAt(i + 1) == '*')
                    || (c == '*' && i + 1 < len && value.charAt(i + 1) == '/')) {
                    throw new AccessDeniedException(422, "SQL comments are not allowed");
                }
                if (c == '&' && i >= 1 && (value.charAt(i - 1) == 'u' || value.charAt(i - 1) == 'U')
                    && (i == 1 || !isSqlIdentPart(value.charAt(i - 2)))) {
                    throw new AccessDeniedException(422, "Unicode SQL literals and identifiers are not allowed");
                }
                if (c == '\'') {
                    if (i >= 1 && (value.charAt(i - 1) == 'e' || value.charAt(i - 1) == 'E')
                        && (i == 1 || !isSqlIdentPart(value.charAt(i - 2)))) {
                        throw new AccessDeniedException(422, "Escape SQL string literals are not allowed");
                    }
                    out.append(" '' ");
                    state = SINGLE_QUOTE;
                } else if (c == '"') {
                    out.append(' ');
                    state = DOUBLE_QUOTE;
                } else {
                    out.append(c);
                }
            } else if (state == SINGLE_QUOTE) {
                if (c == '\'') {
                    if (i + 1 < len && value.charAt(i + 1) == '\'') {
                        i++;
                    } else {
                        state = NORMAL;
                    }
                }
            } else {
                if (c == '"') {
                    if (i + 1 < len && value.charAt(i + 1) == '"') {
                        i++;
                        out.append(' ');
                    } else {
                        out.append(' ');
                        state = NORMAL;
                    }
                } else {
                    out.append(c);
                }
            }
        }
        require(state == NORMAL, "Unterminated SQL string literal or quoted identifier");
        return out.toString();
    }

    static CompiledSql compileParameters(String sql) {
        StringBuilder compiled = new StringBuilder();
        List<String> names = new ArrayList<>();
        final int NORMAL = 0, SINGLE_QUOTE = 1, DOUBLE_QUOTE = 2;
        int state = NORMAL;
        for (int index = 0; index < sql.length(); index++) {
            char current = sql.charAt(index);
            require(current != '\\', "Backslash escapes are not allowed in read-only SQL");
            if (state == SINGLE_QUOTE) {
                if (current == '\'' && index + 1 < sql.length() && sql.charAt(index + 1) == '\'') {
                    compiled.append("''");
                    index++;
                } else if (current == '\'') {
                    state = NORMAL;
                    compiled.append(current);
                } else {
                    compiled.append(current);
                }
                continue;
            }
            if (state == DOUBLE_QUOTE) {
                if (current == '"' && index + 1 < sql.length() && sql.charAt(index + 1) == '"') {
                    compiled.append("\"\"");
                    index++;
                } else if (current == '"') {
                    state = NORMAL;
                    compiled.append(current);
                } else {
                    compiled.append(current);
                }
                continue;
            }
            require(current != '#', "SQL comments are not allowed");
            require(current != '`', "Backtick-quoted SQL identifiers are not allowed");
            if (current == '\'') {
                state = SINGLE_QUOTE;
                compiled.append(current);
                continue;
            }
            if (current == '"') {
                state = DOUBLE_QUOTE;
                compiled.append(current);
                continue;
            }
            if (current == ':' && (index == 0 || sql.charAt(index - 1) != ':') && index + 1 < sql.length() && Character.isLetter(sql.charAt(index + 1))) {
                int end = index + 2;
                while (end < sql.length() && (Character.isLetterOrDigit(sql.charAt(end)) || sql.charAt(end) == '_')) end++;
                String name = sql.substring(index + 1, end);
                require(PARAMETER_NAME.matcher(name).matches(), "Invalid named parameter: " + name);
                names.add(name);
                compiled.append('?');
                index = end - 1;
            } else {
                compiled.append(current);
            }
        }
        require(state == NORMAL, "SQL contains an unterminated string literal or quoted identifier");
        return new CompiledSql(compiled.toString(), List.copyOf(names));
    }

    public static Map<String, String> maskingMap(List<MaskingRule> rules, Set<String> actorRoles) {
        Map<String, String> masks = new LinkedHashMap<>();
        rules.stream().filter(rule -> rule.unmaskedRoles().stream().noneMatch(actorRoles::contains))
            .forEach(rule -> masks.put(rule.column().toLowerCase(Locale.ROOT), rule.strategy()));
        return masks;
    }

    static Map<String, String> allActiveMasksMap(List<MaskingRule> rules) {
        Map<String, String> masks = new LinkedHashMap<>();
        for (MaskingRule rule : rules) {
            masks.put(rule.column().toLowerCase(Locale.ROOT), rule.strategy());
        }
        return masks;
    }

    static Map<String, MaskingRule> allMaskingRulesMap(List<MaskingRule> rules) {
        Map<String, MaskingRule> map = new LinkedHashMap<>();
        for (MaskingRule rule : rules) {
            map.put(rule.column().toLowerCase(Locale.ROOT), rule);
        }
        return map;
    }

    public static int strategyRank(String strategy) {
        if (strategy == null) return 0;
        return switch (strategy.trim().toUpperCase(Locale.ROOT)) {
            case "REDACT" -> 3;
            case "HASH" -> 2;
            case "PARTIAL" -> 1;
            default -> 0;
        };
    }

    private static String strategyOf(Map<?, ?> masks, String columnLower) {
        if (masks == null || columnLower == null || columnLower.isBlank()) return null;
        Object val = masks.get(columnLower);
        if (val == null) return null;
        if (val instanceof MaskingRule rule) return rule.strategy();
        return val.toString();
    }

    public static int strategyRankOf(Map<?, ?> masks, String columnLower) {
        return strategyRank(strategyOf(masks, columnLower));
    }

    private static MaskingRule ruleOf(Map<String, MaskingRule> fullRules, Map<?, ?> masks, String columnLower) {
        if (columnLower == null || columnLower.isBlank()) return null;
        if (fullRules != null && fullRules.containsKey(columnLower)) {
            return fullRules.get(columnLower);
        }
        if (masks != null && masks.get(columnLower) instanceof MaskingRule rule) {
            return rule;
        }
        return null;
    }

    static List<String> uniqueLabels(ResultSetMetaData metadata) throws SQLException {
        List<String> labels = new ArrayList<>();
        Set<String> usedLower = new HashSet<>();
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            String base = metadata.getColumnLabel(index);
            if (base == null || base.isBlank()) base = "column_" + index;
            if (!usedLower.add(base.toLowerCase(Locale.ROOT))) {
                throw new AccessDeniedException(422, "Query projects duplicate column label: " + base);
            }
            labels.add(base);
        }
        return labels;
    }

    static List<String> baseColumnNames(ResultSetMetaData metadata) throws SQLException {
        List<String> names = new ArrayList<>();
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            names.add(physicalBaseColumnName(metadata, index));
        }
        return names;
    }

    private static String physicalBaseColumnName(ResultSetMetaData metadata, int index) throws SQLException {
        if (PG_RESULT_SET_METADATA_IFACE != null && PG_GET_BASE_COLUMN_NAME != null) {
            try {
                if (metadata.isWrapperFor(PG_RESULT_SET_METADATA_IFACE)) {
                    Object unwrapped = metadata.unwrap(PG_RESULT_SET_METADATA_IFACE);
                    Object base = PG_GET_BASE_COLUMN_NAME.invoke(unwrapped, index);
                    if (base instanceof String s) {
                        return s.trim();
                    }
                }
            } catch (SQLException | ReflectiveOperationException ignored) {
            }
        }
        String name = metadata.getColumnName(index);
        return name == null ? "" : name.trim();
    }

    private record QualifiedTableRef(String schema, String table) {}
    private record DerivedSubqueryScope(int openParenIdx, int closeParenIdx, Set<String> explicitAliases, boolean hasWildcard) {}
    private record QueryScope(
        int selectIdx,
        int startIdx,
        int endIdx,
        int selectDepth,
        Map<String, QualifiedTableRef> baseTables,
        Map<String, DerivedSubqueryScope> derivedSubqueries
    ) {}

    static void verifyQualifiedRelationAttributesExist(
        java.sql.Connection connection,
        String sql,
        String defaultSchema,
        Map<String, String> masks
    ) throws SQLException {
        if (connection == null || masks == null || masks.isEmpty() || sql == null || sql.isBlank()) return;
        List<SqlTok> tokens = tokenizeProjectionSql(sql);
        int n = tokens.size();
        int[] depths = computeDepths(tokens);
        boolean[] isFromDeclToken = new boolean[n];
        Set<Integer> fromSubqueryScopes = new HashSet<>();
        List<QueryScope> queryScopes = new ArrayList<>();
        collectQueryScopesAndRelations(
            tokens, depths, 0, n, masks, isFromDeclToken, fromSubqueryScopes, queryScopes
        );

        Map<QualifiedTableRef, Set<String>> columnCache = new LinkedHashMap<>();
        Map<Integer, Set<String>> resolvedDerivedCache = new LinkedHashMap<>();
        java.sql.DatabaseMetaData dbMeta = connection.getMetaData();
        String catalog = connection.getCatalog();
        String fallbackSchema = (defaultSchema == null || defaultSchema.isBlank()) ? null : defaultSchema.trim();

        for (int k = 0; k < n; k++) {
            if (isFromDeclToken[k] || !isIdentToken(tokens.get(k))) continue;
            // Skip tokens that are not the start of a dotted identifier chain
            if (k >= 2 && tokens.get(k - 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k - 1).text())
                && isIdentToken(tokens.get(k - 2)) && !isFromDeclToken[k - 2]) {
                continue;
            }
            if (!(k + 2 < n && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k + 1).text())
                && isIdentToken(tokens.get(k + 2)))) {
                continue;
            }
            List<SqlTok> chain = new ArrayList<>();
            chain.add(tokens.get(k));
            int endIdx = k;
            while (endIdx + 2 < n
                && !isFromDeclToken[endIdx + 2]
                && tokens.get(endIdx + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(endIdx + 1).text())
                && isIdentToken(tokens.get(endIdx + 2))) {
                chain.add(tokens.get(endIdx + 2));
                endIdx += 2;
            }
            boolean followedByParen = endIdx + 1 < n
                && tokens.get(endIdx + 1).kind() == SqlTokKind.SYMBOL
                && "(".equals(tokens.get(endIdx + 1).text());
            int len = chain.size();
            if (len >= 4) {
                throw new AccessDeniedException(
                    422,
                    "Multi-part dotted attribute chain '" + chain.stream().map(SqlTok::text).reduce((a, b) -> a + "." + b).orElse("")
                        + "' is not allowed when column masking rules are active"
                );
            }
            if (len == 3) {
                SqlTok sch = chain.get(0);
                SqlTok tbl = chain.get(1);
                SqlTok attr = chain.get(2);
                QualifiedTableRef ref = new QualifiedTableRef(sch.text(), tbl.text());
                Set<String> cols = columnCache.computeIfAbsent(ref, r -> loadPhysicalColumns(dbMeta, catalog, fallbackSchema, r));
                if (followedByParen || cols.isEmpty() || !cols.contains(attr.lower())) {
                    throw new AccessDeniedException(
                        422,
                        "Attribute '" + sch.text() + "." + tbl.text() + "." + attr.text()
                            + "' is not a physical column of table '" + tbl.text()
                            + "' and is not allowed when column masking rules are active"
                    );
                }
            } else if (len == 2) {
                SqlTok qual = chain.get(0);
                SqlTok attr = chain.get(1);
                String qualLower = qual.lower();
                String attrLower = attr.lower();
                QueryScope boundScope = findInnermostBindingScope(queryScopes, k, qualLower);
                if (boundScope == null) {
                    throw new AccessDeniedException(
                        422,
                        "Unknown relation qualifier '" + qual.text() + "' in '" + qual.text() + "." + attr.text()
                            + "' is not allowed when column masking rules are active"
                    );
                }
                if (boundScope.baseTables().containsKey(qualLower)) {
                    QualifiedTableRef ref = boundScope.baseTables().get(qualLower);
                    Set<String> cols = columnCache.computeIfAbsent(ref, r -> loadPhysicalColumns(dbMeta, catalog, fallbackSchema, r));
                    if (followedByParen || cols.isEmpty() || !cols.contains(attrLower)) {
                        throw new AccessDeniedException(
                            422,
                            "Attribute '" + qual.text() + "." + attr.text()
                                + "' is not a physical column of table '" + ref.table()
                                + "' and is not allowed when column masking rules are active"
                        );
                    }
                } else {
                    DerivedSubqueryScope scope = boundScope.derivedSubqueries().get(qualLower);
                    Set<String> projected = resolvedDerivedCache.computeIfAbsent(
                        scope.openParenIdx(),
                        key -> resolveDerivedSubqueryColumns(scope, queryScopes, dbMeta, catalog, fallbackSchema, columnCache, 0)
                    );
                    if (followedByParen || projected.isEmpty() || !projected.contains(attrLower)) {
                        throw new AccessDeniedException(
                            422,
                            "Attribute '" + qual.text() + "." + attr.text()
                                + "' is not a projected column of subquery '" + qual.text()
                                + "' and is not allowed when column masking rules are active"
                        );
                    }
                }
            }
            k = endIdx;
        }
    }

    private static QueryScope findInnermostBindingScope(List<QueryScope> queryScopes, int tokenIdx, String qualLower) {
        QueryScope best = null;
        int bestSpan = Integer.MAX_VALUE;
        for (QueryScope scope : queryScopes) {
            if (tokenIdx < scope.startIdx() || tokenIdx > scope.endIdx()) continue;
            if (!scope.baseTables().containsKey(qualLower) && !scope.derivedSubqueries().containsKey(qualLower)) continue;
            int span = scope.endIdx() - scope.startIdx();
            if (span < bestSpan || (span == bestSpan && (best == null || scope.selectDepth() > best.selectDepth()))) {
                best = scope;
                bestSpan = span;
            }
        }
        return best;
    }

    private static Set<String> resolveDerivedSubqueryColumns(
        DerivedSubqueryScope scope,
        List<QueryScope> allQueryScopes,
        java.sql.DatabaseMetaData dbMeta,
        String catalog,
        String fallbackSchema,
        Map<QualifiedTableRef, Set<String>> columnCache,
        int recursionDepth
    ) {
        Set<String> resolved = new HashSet<>(scope.explicitAliases());
        if (!scope.hasWildcard() || recursionDepth >= 16) {
            return resolved;
        }
        QueryScope directScope = null;
        for (QueryScope qs : allQueryScopes) {
            if (qs.selectIdx() > scope.openParenIdx() && qs.selectIdx() < scope.closeParenIdx()) {
                if (directScope == null || qs.selectDepth() < directScope.selectDepth()
                    || (qs.selectDepth() == directScope.selectDepth() && qs.selectIdx() < directScope.selectIdx())) {
                    directScope = qs;
                }
            }
        }
        if (directScope == null) {
            return resolved;
        }
        for (QualifiedTableRef ref : directScope.baseTables().values()) {
            resolved.addAll(columnCache.computeIfAbsent(ref, r -> loadPhysicalColumns(dbMeta, catalog, fallbackSchema, r)));
        }
        for (DerivedSubqueryScope nested : directScope.derivedSubqueries().values()) {
            if (nested.openParenIdx() > scope.openParenIdx() && nested.closeParenIdx() < scope.closeParenIdx()) {
                resolved.addAll(resolveDerivedSubqueryColumns(
                    nested, allQueryScopes, dbMeta, catalog, fallbackSchema, columnCache, recursionDepth + 1
                ));
            }
        }
        return resolved;
    }

    private static Set<String> loadPhysicalColumns(
        java.sql.DatabaseMetaData dbMeta,
        String catalog,
        String fallbackSchema,
        QualifiedTableRef ref
    ) {
        Set<String> cols = new HashSet<>();
        String tableRaw = ref.table();
        String schemaRaw = ref.schema() != null && !ref.schema().isBlank() ? ref.schema() : fallbackSchema;
        String[] schemas = schemaRaw != null
            ? new String[] { schemaRaw, schemaRaw.toLowerCase(Locale.ROOT), schemaRaw.toUpperCase(Locale.ROOT), null }
            : new String[] { null };
        String[] tables = new String[] { tableRaw, tableRaw.toLowerCase(Locale.ROOT), tableRaw.toUpperCase(Locale.ROOT) };
        for (String s : schemas) {
            for (String t : tables) {
                try (java.sql.ResultSet rs = dbMeta.getColumns(catalog, s, t, null)) {
                    while (rs.next()) {
                        String col = rs.getString("COLUMN_NAME");
                        if (col != null && !col.isBlank()) {
                            cols.add(col.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                } catch (SQLException ignored) {
                }
                if (!cols.isEmpty()) return cols;
            }
        }
        return cols;
    }

    private static DerivedSubqueryScope collectDerivedSubqueryScope(
        List<SqlTok> tokens,
        int[] depths,
        int openParenIdx,
        int closeParenIdx
    ) {
        Set<String> aliases = new HashSet<>();
        boolean hasWildcard = false;
        int n = Math.min(closeParenIdx, tokens.size());
        int openDepth = depths[openParenIdx];
        int k = openParenIdx + 1;
        while (k < n && tokens.get(k).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k).text())) k++;
        if (k >= n || tokens.get(k).kind() != SqlTokKind.WORD || !"select".equals(tokens.get(k).lower())) {
            return new DerivedSubqueryScope(openParenIdx, closeParenIdx, aliases, false);
        }
        int selectDepth = depths[k];
        int j = skipSelectQuantifiers(tokens, depths, k, selectDepth);
        int itemStart = j;
        while (j <= n) {
            boolean atEnd = j == n
                || depths[j] < selectDepth
                || (depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD && SQL_PROJECTION_STOP_KEYWORDS.contains(tokens.get(j).lower()))
                || (depths[j] == openDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(j).text()));
            boolean atComma = !atEnd && depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ",".equals(tokens.get(j).text());
            if (atComma || atEnd) {
                if (itemStart < j) {
                    if (isWildcardProjectionItem(tokens, itemStart, j)) {
                        hasWildcard = true;
                    } else {
                        String alias = extractProjectionAliasLower(tokens, depths, selectDepth, itemStart, j);
                        if (!alias.isBlank()) aliases.add(alias);
                    }
                }
                if (atEnd) break;
                itemStart = j + 1;
            }
            j++;
        }
        return new DerivedSubqueryScope(openParenIdx, closeParenIdx, aliases, hasWildcard);
    }

    private static String extractProjectionAliasLower(List<SqlTok> tokens, int[] depths, int selectDepth, int start, int end) {
        int asIdx = -1;
        for (int k = start; k < end; k++) {
            if (depths[k] == selectDepth && tokens.get(k).kind() == SqlTokKind.WORD && "as".equals(tokens.get(k).lower())) {
                asIdx = k;
            }
        }
        if (asIdx >= start && asIdx + 1 == end - 1 && isIdentToken(tokens.get(end - 1))) {
            return tokens.get(end - 1).lower();
        }
        SqlTok last = tokens.get(end - 1);
        if (end - start == 1 && isIdentToken(last)) {
            return last.lower();
        }
        if (end - start >= 2 && isIdentToken(last)) {
            SqlTok prev = tokens.get(end - 2);
            if (prev.kind() == SqlTokKind.SYMBOL && ".".equals(prev.text())) {
                return last.lower();
            }
            if (last.kind() == SqlTokKind.QUOTED_IDENT || !SQL_NON_COLUMN_KEYWORDS.contains(last.lower())) {
                boolean prevCanEndExpr = (prev.kind() == SqlTokKind.SYMBOL && ")".equals(prev.text()))
                    || prev.kind() == SqlTokKind.LITERAL
                    || prev.kind() == SqlTokKind.QUOTED_IDENT
                    || (prev.kind() == SqlTokKind.OTHER && (prev.text().matches("[0-9.]+") || "?".equals(prev.text())))
                    || (prev.kind() == SqlTokKind.WORD
                        && (EXPR_ENDING_KEYWORDS.contains(prev.lower()) || !SQL_NON_COLUMN_KEYWORDS.contains(prev.lower())));
                if (prevCanEndExpr) {
                    return last.lower();
                }
            }
        }
        return "";
    }

    static void verifyNoDerivedCompositeMaskBypass(
        ResultSetMetaData metadata,
        List<String> labels,
        List<String> baseColumns,
        Map<String, String> masks
    ) throws SQLException {
        if (masks.isEmpty()) return;
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            String labelLower = labels.get(index - 1).toLowerCase(Locale.ROOT);
            if (masks.containsKey(labelLower)) continue;
            String baseCol = baseColumns.get(index - 1);
            int jdbcType = metadata.getColumnType(index);
            String typeName = metadata.getColumnTypeName(index);
            String typeLower = typeName == null ? "" : typeName.trim().toLowerCase(Locale.ROOT);
            if (jdbcType == Types.STRUCT || (baseCol.isBlank() && FORBIDDEN_DERIVED_COMPOSITE_TYPES.contains(typeLower))) {
                throw new AccessDeniedException(
                    422,
                    "Composite or serialized row expression on column '" + labels.get(index - 1) + "' is not allowed when column masking rules are active"
                );
            }
        }
    }

    static void verifyNoUnmaskedColumnAliases(List<String> labels, List<String> baseColumns, Map<String, String> masks) {
        if (masks == null || masks.isEmpty()) return;
        for (int i = 0; i < labels.size(); i++) {
            String labelLower = labels.get(i).toLowerCase(Locale.ROOT);
            String baseCol = baseColumns.get(i);
            String baseLower = baseCol.toLowerCase(Locale.ROOT);
            if (!baseLower.isBlank() && !baseLower.equals(labelLower) && masks.containsKey(baseLower)) {
                if (!masks.containsKey(labelLower)) {
                    throw new AccessDeniedException(422, "Masked column '" + baseCol + "' cannot be aliased to unmasked projection '" + labels.get(i) + "'");
                }
                int srcRank = strategyRankOf(masks, baseLower);
                int dstRank = strategyRankOf(masks, labelLower);
                if (dstRank < srcRank) {
                    throw new AccessDeniedException(
                        422,
                        "Masked column '" + baseCol + "' (" + strategyOf(masks, baseLower)
                            + ") cannot be downgraded to weaker masking strategy on alias '" + labels.get(i)
                            + "' (" + strategyOf(masks, labelLower) + ")"
                    );
                }
            }
        }
    }

    static void verifySqlProjectionMaskSafety(String sql, List<String> outerLabels, Map<String, String> masks) {
        verifySqlProjectionMaskSafety(sql, outerLabels, masks, null);
    }

    static void verifySqlProjectionMaskSafety(
        String sql,
        List<String> outerLabels,
        Map<String, String> masks,
        Map<String, MaskingRule> fullRules
    ) {
        if (masks == null || masks.isEmpty() || sql == null || sql.isBlank()) return;
        List<SqlTok> tokens = tokenizeProjectionSql(sql);
        int n = tokens.size();
        boolean hasSetOperation = false;
        int[] depths = computeDepths(tokens);
        for (int i = 0; i < n; i++) {
            SqlTok t = tokens.get(i);
            if (t.kind() == SqlTokKind.WORD) {
                if (FORBIDDEN_MASKED_CLAUSE_KEYWORDS.contains(t.lower())) {
                    throw new AccessDeniedException(
                        422,
                        "SQL clause '" + t.text().toUpperCase(Locale.ROOT) + "' is not allowed when column masking rules are active"
                    );
                }
                if ("intersect".equals(t.lower()) || "except".equals(t.lower())) {
                    throw new AccessDeniedException(
                        422,
                        "Set deduplication via INTERSECT or EXCEPT is not allowed when column masking rules are active"
                    );
                }
                if ("union".equals(t.lower())) {
                    if (!(i + 1 < n && depths[i + 1] == depths[i]
                        && tokens.get(i + 1).kind() == SqlTokKind.WORD
                        && "all".equals(tokens.get(i + 1).lower()))) {
                        throw new AccessDeniedException(
                            422,
                            "Distinct UNION (without ALL) is not allowed when column masking rules are active; use UNION ALL"
                        );
                    }
                }
                if (SQL_SET_OP_KEYWORDS.contains(t.lower())) {
                    hasSetOperation = true;
                }
            }
            if (isIdentToken(t) && FORBIDDEN_MASKED_ROW_FUNCTIONS.contains(t.lower())) {
                throw new AccessDeniedException(
                    422,
                    "Composite/JSON row serialization function '" + t.text() + "' is not allowed when column masking rules are active"
                );
            }
        }
        boolean[] isFromDeclToken = new boolean[n];
        Set<Integer> fromSubqueryScopes = new HashSet<>();
        Set<String> relations = collectRelationsAndRejectColumnAliasLists(tokens, depths, masks, isFromDeclToken, fromSubqueryScopes);
        boolean[] isProjectionToken = new boolean[n];
        Map<Integer, List<String>> unionHeadAliasesByScope = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            SqlTok tok = tokens.get(i);
            if (tok.kind() != SqlTokKind.WORD || !"select".equals(tok.lower())) continue;
            int selectDepth = depths[i];
            int unwrappedScope = unwrapQueryScopeOpenParen(tokens, depths, i, selectDepth);
            boolean isResultProjectionScope = unwrappedScope == -1 || fromSubqueryScopes.contains(unwrappedScope);
            int j = skipSelectQuantifiers(tokens, depths, i, selectDepth, !masks.isEmpty());
            List<String> branchAliases = new ArrayList<>();
            List<String> headAliases = unionHeadAliasesByScope.get(unwrappedScope);
            int itemIndex = 0;
            int itemStart = j;
            boolean sawWildcard = false;
            while (j <= n) {
                boolean atEnd = j == n
                    || (depths[j] < selectDepth)
                    || (depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD && SQL_PROJECTION_STOP_KEYWORDS.contains(tokens.get(j).lower()));
                boolean atComma = !atEnd && depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ",".equals(tokens.get(j).text());
                if (atComma || atEnd) {
                    boolean itemIsWildcard = isWildcardProjectionItem(tokens, itemStart, j);
                    if (hasSetOperation && itemIsWildcard) {
                        throw new AccessDeniedException(422, "Wildcard projection is not allowed inside UNION/INTERSECT/EXCEPT queries when column masking rules are active");
                    }
                    if (itemIsWildcard) {
                        sawWildcard = true;
                    }
                    String effectiveOuter = !sawWildcard && unwrappedScope == -1 && outerLabels != null && itemIndex < outerLabels.size()
                        ? outerLabels.get(itemIndex).toLowerCase(Locale.ROOT)
                        : null;
                    // When headAliases != null (non-head branch of UNION/INTERSECT/EXCEPT), preserve blank ""
                    // so a masked column can never flow into an unaliased expression or out-of-bounds head slot.
                    String effectiveUnionHead = headAliases == null
                        ? null
                        : (itemIndex < headAliases.size() && headAliases.get(itemIndex) != null ? headAliases.get(itemIndex) : "");
                    String itemAlias = checkProjectionItemMaskSafety(
                        tokens, depths, selectDepth, itemStart, j, masks, fullRules, relations, effectiveOuter, effectiveUnionHead
                    );
                    if (isResultProjectionScope) {
                        markProjectionRange(tokens, depths, itemStart, j, isProjectionToken);
                    }
                    branchAliases.add(itemAlias);
                    itemIndex++;
                    if (atEnd) break;
                    itemStart = j + 1;
                }
                j++;
            }
            if (headAliases == null) {
                unionHeadAliasesByScope.put(unwrappedScope, branchAliases);
            }
        }
        verifyNonProjectionInferenceGuards(tokens, depths, isProjectionToken, isFromDeclToken, relations, masks);
    }

    private static void verifyNonProjectionInferenceGuards(
        List<SqlTok> tokens,
        int[] depths,
        boolean[] isProjectionToken,
        boolean[] isFromDeclToken,
        Set<String> relations,
        Map<String, String> masks
    ) {
        int n = tokens.size();
        for (int k = 0; k < n; k++) {
            if (isProjectionToken[k] || isFromDeclToken[k]) continue;
            SqlTok tok = tokens.get(k);
            if (!masks.isEmpty() && tok.kind() == SqlTokKind.WORD
                && ("order".equals(tok.lower()) || "group".equals(tok.lower()))
                && k + 1 < n && tokens.get(k + 1).kind() == SqlTokKind.WORD && "by".equals(tokens.get(k + 1).lower())) {
                int clauseDepth = depths[k];
                int m = k + 2;
                while (m < n && depths[m] >= clauseDepth) {
                    SqlTok cur = tokens.get(m);
                    if (depths[m] == clauseDepth && cur.kind() == SqlTokKind.WORD
                        && ("limit".equals(cur.lower()) || "offset".equals(cur.lower()) || "fetch".equals(cur.lower())
                            || "having".equals(cur.lower()) || "window".equals(cur.lower()) || "order".equals(cur.lower())
                            || "group".equals(cur.lower()) || "for".equals(cur.lower())
                            || SQL_SET_OP_KEYWORDS.contains(cur.lower()))) {
                        break;
                    }
                    if (cur.kind() == SqlTokKind.WORD
                        && ("rollup".equals(cur.lower()) || "cube".equals(cur.lower()) || "grouping".equals(cur.lower()))) {
                        throw new AccessDeniedException(
                            422,
                            "GROUP BY ROLLUP / CUBE / GROUPING SETS are not allowed when column masking rules are active"
                        );
                    }
                    if (cur.kind() == SqlTokKind.OTHER && cur.text().matches("\\d+")) {
                        boolean precededByDot = m > 0 && tokens.get(m - 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(m - 1).text());
                        boolean followedByDot = m + 1 < n && tokens.get(m + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(m + 1).text());
                        if (!precededByDot && !followedByDot && !isInsideFunctionCallAboveDepth(tokens, depths, m, clauseDepth)) {
                            throw new AccessDeniedException(
                                422,
                                "Positional ORDER BY / GROUP BY ordinals are not allowed when column masking rules are active"
                            );
                        }
                    }
                    m++;
                }
            }
            if (!isIdentToken(tok)) continue;
            boolean precededByDot = k > 0 && tokens.get(k - 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k - 1).text());
            boolean followedByDot = k + 1 < n && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k + 1).text());
            boolean followedByParen = k + 1 < n && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k + 1).text());
            if (!followedByParen && masks.containsKey(tok.lower())) {
                throw new AccessDeniedException(
                    422,
                    "Masked column '" + tok.text() + "' (" + strategyOf(masks, tok.lower())
                        + ") cannot be referenced outside SELECT projections"
                );
            }
            if (!followedByParen && !precededByDot && !followedByDot && relations.contains(tok.lower())) {
                throw new AccessDeniedException(
                    422,
                    "Whole-row relation reference '" + tok.text() + "' is not allowed outside SELECT projections when column masking rules are active"
                );
            }
        }
    }

    private static boolean isInsideFunctionCallAboveDepth(List<SqlTok> tokens, int[] depths, int idx, int minDepth) {
        int curDepth = depths[idx];
        int pos = idx;
        while (curDepth > minDepth) {
            int openIdx = findEnclosingOpenParen(tokens, depths, pos, curDepth);
            if (openIdx < 0) break;
            if (openIdx > 0 && isIdentToken(tokens.get(openIdx - 1))) {
                String prevLower = tokens.get(openIdx - 1).lower();
                if (!"by".equals(prevLower) && !"sets".equals(prevLower) && !"on".equals(prevLower)) {
                    return true;
                }
            }
            pos = openIdx;
            curDepth = depths[openIdx];
        }
        return false;
    }

    private static void markProjectionRange(
        List<SqlTok> tokens,
        int[] depths,
        int itemStart,
        int itemEnd,
        boolean[] isProjectionToken
    ) {
        int k = itemStart;
        while (k < itemEnd) {
            SqlTok tok = tokens.get(k);
            if (tok.kind() == SqlTokKind.WORD && ("over".equals(tok.lower()) || "filter".equals(tok.lower()))
                && k + 1 < itemEnd && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k + 1).text())) {
                isProjectionToken[k] = true;
                int openDepth = depths[k + 1];
                k += 2;
                while (k < itemEnd && !(tokens.get(k).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(k).text()) && depths[k] == openDepth)) {
                    k++;
                }
                if (k < itemEnd) k++;
                continue;
            }
            if (tok.kind() == SqlTokKind.SYMBOL && "(".equals(tok.text())) {
                int openDepth = depths[k];
                int peek = k;
                while (peek < itemEnd && tokens.get(peek).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(peek).text())) {
                    peek++;
                }
                if (peek < itemEnd && tokens.get(peek).kind() == SqlTokKind.WORD && "select".equals(tokens.get(peek).lower())) {
                    k++;
                    while (k < itemEnd && !(tokens.get(k).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(k).text()) && depths[k] == openDepth)) {
                        k++;
                    }
                    if (k < itemEnd) k++;
                    continue;
                }
            }
            isProjectionToken[k] = true;
            k++;
        }
    }

    private static int[] computeDepths(List<SqlTok> tokens) {
        int n = tokens.size();
        int[] depths = new int[n];
        int depth = 0;
        for (int i = 0; i < n; i++) {
            SqlTok t = tokens.get(i);
            if (t.kind() == SqlTokKind.SYMBOL && "(".equals(t.text())) {
                depths[i] = depth++;
            } else if (t.kind() == SqlTokKind.SYMBOL && ")".equals(t.text())) {
                depth = Math.max(0, depth - 1);
                depths[i] = depth;
            } else {
                depths[i] = depth;
            }
        }
        return depths;
    }

    private static int skipSelectQuantifiers(List<SqlTok> tokens, int[] depths, int selectIdx, int selectDepth) {
        return skipSelectQuantifiers(tokens, depths, selectIdx, selectDepth, false);
    }

    private static int skipSelectQuantifiers(
        List<SqlTok> tokens,
        int[] depths,
        int selectIdx,
        int selectDepth,
        boolean rejectDistinct
    ) {
        int n = tokens.size();
        int j = selectIdx + 1;
        if (j < n && depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD
            && ("distinct".equals(tokens.get(j).lower()) || "all".equals(tokens.get(j).lower()))) {
            boolean isDistinct = "distinct".equals(tokens.get(j).lower());
            if (isDistinct && rejectDistinct) {
                throw new AccessDeniedException(
                    422,
                    "SELECT DISTINCT is not allowed when column masking rules are active"
                );
            }
            j++;
            if (isDistinct && j < n && depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD
                && "on".equals(tokens.get(j).lower())) {
                j++;
                if (j < n && tokens.get(j).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(j).text())) {
                    j++;
                    while (j < n && !(tokens.get(j).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(j).text()) && depths[j] == selectDepth)) {
                        j++;
                    }
                    if (j < n) j++;
                }
            }
        }
        return j;
    }

    private static String checkProjectionItemMaskSafety(
        List<SqlTok> tokens,
        int[] depths,
        int selectDepth,
        int start,
        int end,
        Map<String, String> masks,
        Map<String, MaskingRule> fullRules,
        Set<String> relations,
        String effectiveOuterLabel,
        String effectiveUnionHeadAlias
    ) {
        if (start >= end) return "";
        String aliasLower = "";
        int exprEnd = end;
        int asIdx = -1;
        for (int k = start; k < end; k++) {
            if (depths[k] == selectDepth && tokens.get(k).kind() == SqlTokKind.WORD && "as".equals(tokens.get(k).lower())) {
                asIdx = k;
            }
        }
        if (asIdx >= start && asIdx + 1 == end - 1 && isIdentToken(tokens.get(end - 1))) {
            aliasLower = tokens.get(end - 1).lower();
            exprEnd = asIdx;
        } else {
            SqlTok last = tokens.get(end - 1);
            if (end - start == 1 && isIdentToken(last)) {
                aliasLower = last.lower();
            } else if (end - start >= 2 && isIdentToken(last)) {
                SqlTok prev = tokens.get(end - 2);
                if (prev.kind() == SqlTokKind.SYMBOL && ".".equals(prev.text())) {
                    aliasLower = last.lower();
                } else if (last.kind() == SqlTokKind.QUOTED_IDENT || !SQL_NON_COLUMN_KEYWORDS.contains(last.lower())) {
                    boolean prevCanEndExpr = (prev.kind() == SqlTokKind.SYMBOL && ")".equals(prev.text()))
                        || prev.kind() == SqlTokKind.LITERAL
                        || prev.kind() == SqlTokKind.QUOTED_IDENT
                        || (prev.kind() == SqlTokKind.OTHER && (prev.text().matches("[0-9.]+") || "?".equals(prev.text())))
                        || (prev.kind() == SqlTokKind.WORD
                            && (EXPR_ENDING_KEYWORDS.contains(prev.lower()) || !SQL_NON_COLUMN_KEYWORDS.contains(prev.lower())));
                    if (prevCanEndExpr) {
                        aliasLower = last.lower();
                        exprEnd = end - 1;
                    }
                }
            }
        }
        boolean isTopLevelWildcard = isWildcardProjectionItem(tokens, start, end);
        for (int k = start; k < exprEnd; k++) {
            SqlTok tok = tokens.get(k);
            if (!isTopLevelWildcard && tok.kind() == SqlTokKind.SYMBOL && "*".equals(tok.text())) {
                boolean isCountStar = k >= start + 2 && k + 1 < exprEnd
                    && tokens.get(k - 1).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k - 1).text())
                    && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(k + 1).text())
                    && tokens.get(k - 2).kind() == SqlTokKind.WORD && "count".equals(tokens.get(k - 2).lower());
                if (!isCountStar) {
                    throw new AccessDeniedException(422, "Wildcard expansion inside expressions is not allowed when column masking rules are active");
                }
            }
            if (!isIdentToken(tok)) continue;
            boolean followedByDot = k + 1 < end && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k + 1).text());
            boolean followedByParen = k + 1 < end && tokens.get(k + 1).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k + 1).text());
            boolean precededByDot = k > start && tokens.get(k - 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(k - 1).text());
            if (FORBIDDEN_MASKED_ROW_FUNCTIONS.contains(tok.lower())) {
                throw new AccessDeniedException(
                    422,
                    "Composite/JSON row serialization function '" + tok.text() + "' is not allowed when column masking rules are active"
                );
            }
            if (tok.kind() == SqlTokKind.WORD && "user".equals(tok.lower()) && !precededByDot && !followedByDot) {
                throw new AccessDeniedException(422, "SQL references a restricted system catalog or function");
            }
            if (followedByParen) {
                continue;
            }
            if (followedByDot) {
                continue;
            }
            if (!precededByDot && relations.contains(tok.lower())) {
                throw new AccessDeniedException(
                    422,
                    "Whole-row relation projection '" + tok.text() + "' is not allowed when column masking rules are active"
                );
            }
            if (masks.containsKey(tok.lower())) {
                if (!isBareColumnReference(tokens, start, exprEnd)) {
                    throw new AccessDeniedException(
                        422,
                        "Masked column '" + tok.text()
                            + "' cannot be used inside derived expressions, functions, casts, or operators; project the column directly"
                    );
                }
                boolean hasWildcard = tokens.subList(start, end).stream()
                    .anyMatch(t -> t.kind() == SqlTokKind.SYMBOL && "*".equals(t.text()));
                verifyTargetAliasPreservesMask(tok.text(), tok.lower(), aliasLower, masks, fullRules);
                if (!hasWildcard && effectiveOuterLabel != null) {
                    verifyTargetAliasPreservesMask(tok.text(), tok.lower(), effectiveOuterLabel, masks, fullRules);
                }
                if (!hasWildcard && effectiveUnionHeadAlias != null) {
                    verifyTargetAliasPreservesMask(tok.text(), tok.lower(), effectiveUnionHeadAlias, masks, fullRules);
                }
            }
            if (tok.kind() == SqlTokKind.WORD && SQL_NON_COLUMN_KEYWORDS.contains(tok.lower())) continue;
        }
        if (!isTopLevelWildcard) {
            for (String target : new String[] { aliasLower, effectiveOuterLabel, effectiveUnionHeadAlias }) {
                if (target != null && !target.isBlank() && masks.containsKey(target)) {
                    if (!isBareColumnReference(tokens, start, exprEnd)) {
                        throw new AccessDeniedException(
                            422,
                            "Non-masked expression, literal, or parameter cannot be aliased to masked column '" + target + "'"
                        );
                    }
                    SqlTok srcTok = tokens.get(exprEnd - 1);
                    String srcLower = srcTok.lower();
                    if ((srcTok.kind() == SqlTokKind.WORD && SQL_NON_COLUMN_KEYWORDS.contains(srcLower))
                        || !masks.containsKey(srcLower)) {
                        throw new AccessDeniedException(
                            422,
                            "Non-masked expression, literal, or parameter cannot be aliased to masked column '" + target + "'"
                        );
                    }
                    verifyTargetAliasPreservesMask(srcTok.text(), srcLower, target, masks, fullRules);
                }
            }
        }
        return aliasLower;
    }

    private static boolean isBareColumnReference(List<SqlTok> tokens, int start, int exprEnd) {
        int len = exprEnd - start;
        if (len == 1) {
            return isIdentToken(tokens.get(start));
        }
        if (len == 3) {
            return isIdentToken(tokens.get(start))
                && tokens.get(start + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(start + 1).text())
                && isIdentToken(tokens.get(start + 2));
        }
        if (len == 5) {
            return isIdentToken(tokens.get(start))
                && tokens.get(start + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(start + 1).text())
                && isIdentToken(tokens.get(start + 2))
                && tokens.get(start + 3).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(start + 3).text())
                && isIdentToken(tokens.get(start + 4));
        }
        return false;
    }

    private static void verifyTargetAliasPreservesMask(
        String srcText,
        String srcLower,
        String targetLower,
        Map<String, String> masks,
        Map<String, MaskingRule> fullRules
    ) {
        if (targetLower == null || targetLower.isBlank() || !masks.containsKey(targetLower)) {
            throw new AccessDeniedException(
                422,
                "Masked column '" + srcText + "' cannot be projected or derived under unmasked alias '"
                    + (targetLower == null || targetLower.isBlank() ? "<expression>" : targetLower) + "'"
            );
        }
        int srcRank = strategyRankOf(masks, srcLower);
        int dstRank = strategyRankOf(masks, targetLower);
        if (dstRank < srcRank) {
            throw new AccessDeniedException(
                422,
                "Masked column '" + srcText + "' (" + strategyOf(masks, srcLower)
                    + ") cannot be projected or derived under weaker masking alias '" + targetLower
                    + "' (" + strategyOf(masks, targetLower) + ")"
            );
        }
        MaskingRule srcRule = ruleOf(fullRules, masks, srcLower);
        MaskingRule dstRule = ruleOf(fullRules, masks, targetLower);
        if (srcRule != null && dstRule != null && !srcLower.equals(targetLower)) {
            Set<String> srcUnmasked = srcRule.unmaskedRoles() == null ? Set.of() : Set.copyOf(srcRule.unmaskedRoles());
            Set<String> dstUnmasked = dstRule.unmaskedRoles() == null ? Set.of() : Set.copyOf(dstRule.unmaskedRoles());
            if (!srcUnmasked.containsAll(dstUnmasked)) {
                throw new AccessDeniedException(
                    422,
                    "Masked column '" + srcText + "' cannot be aliased to '" + targetLower
                        + "' because the target rule grants broader unmasked role visibility"
                );
            }
        }
    }

    static String effectiveMaskStrategy(Map<String, String> masks, String label, String baseColumn) {
        if (masks == null || masks.isEmpty()) return null;
        String byLabel = (label == null || label.isBlank()) ? null : strategyOf(masks, label.toLowerCase(Locale.ROOT));
        String byBase = (baseColumn == null || baseColumn.isBlank()) ? null : strategyOf(masks, baseColumn.toLowerCase(Locale.ROOT));
        if (byLabel == null) return byBase;
        if (byBase == null) return byLabel;
        return strategyRank(byBase) > strategyRank(byLabel) ? byBase : byLabel;
    }

    static List<QueryColumn> columns(ResultSetMetaData metadata, List<String> labels, List<String> baseColumns, Map<String, String> masks) throws SQLException {
        List<QueryColumn> columns = new ArrayList<>();
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            String label = labels.get(index - 1);
            String baseCol = baseColumns.get(index - 1);
            columns.add(new QueryColumn(
                label,
                metadata.getColumnTypeName(index),
                metadata.isNullable(index) != ResultSetMetaData.columnNoNulls,
                effectiveMaskStrategy(masks, label, baseCol) != null
            ));
        }
        return columns;
    }

    public static Object mask(Object value, String strategy) {
        if (strategy == null) return value;
        if ("REDACT".equals(strategy)) return "***";
        if (value == null) return null;
        String string = value.toString();
        return switch (strategy) {
            case "PARTIAL" -> string.length() <= 4 ? "****" : string.substring(0, 2) + "****" + string.substring(string.length() - 2);
            case "HASH" -> fingerprint(string);
            default -> value;
        };
    }

    static Object safeValue(Object value, int jdbcType) {
        if (value == null || value instanceof Number || value instanceof Boolean) return value;
        if (value instanceof Instant instant) return instant.toString();
        if (value instanceof OffsetDateTime dateTime) return dateTime.toInstant().toString();
        if (value instanceof java.time.ZonedDateTime dateTime) return dateTime.toInstant().toString();
        if (value instanceof java.sql.Timestamp timestamp) {
            return jdbcType == Types.TIMESTAMP
                ? timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC).toString()
                : timestamp.toInstant().toString();
        }
        if (value instanceof java.time.LocalDateTime dateTime) return dateTime.toInstant(ZoneOffset.UTC).toString();
        if (value instanceof java.sql.Date date) return date.toLocalDate().toString();
        if (value instanceof LocalDate date) return date.toString();
        if (value instanceof byte[] bytes) return "[binary " + bytes.length + " bytes]";
        String text = value.toString();
        return text.length() <= MAXIMUM_CELL_CHARS ? text : text.substring(0, MAXIMUM_CELL_CHARS) + "…";
    }

    private static List<SqlTok> tokenizeProjectionSql(String sql) {
        List<SqlTok> out = new ArrayList<>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        i++;
                    }
                }
                out.add(new SqlTok(SqlTokKind.LITERAL, "''", "''"));
                continue;
            }
            if (c == '"') {
                StringBuilder ident = new StringBuilder();
                i++;
                while (i < n) {
                    if (sql.charAt(i) == '"') {
                        if (i + 1 < n && sql.charAt(i + 1) == '"') {
                            ident.append('"');
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        ident.append(sql.charAt(i++));
                    }
                }
                String raw = ident.toString();
                out.add(new SqlTok(SqlTokKind.QUOTED_IDENT, raw, raw.toLowerCase(Locale.ROOT)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i++;
                while (i < n && isSqlIdentPart(sql.charAt(i))) i++;
                String word = sql.substring(start, i);
                out.add(new SqlTok(SqlTokKind.WORD, word, word.toLowerCase(Locale.ROOT)));
                continue;
            }
            if (c == '(' || c == ')' || c == ',' || c == '.' || c == '*') {
                String sym = String.valueOf(c);
                out.add(new SqlTok(SqlTokKind.SYMBOL, sym, sym));
                i++;
                continue;
            }
            int start = i++;
            while (i < n) {
                char nc = sql.charAt(i);
                if (Character.isWhitespace(nc) || nc == '\'' || nc == '"' || Character.isLetter(nc) || nc == '_'
                    || nc == '(' || nc == ')' || nc == ',' || nc == '.' || nc == '*') {
                    break;
                }
                i++;
            }
            String other = sql.substring(start, i);
            out.add(new SqlTok(SqlTokKind.OTHER, other, other.toLowerCase(Locale.ROOT)));
        }
        return out;
    }

    private static int parseFromClauseList(
        List<SqlTok> tokens,
        int[] depths,
        int pos,
        int clauseDepth,
        Set<String> relations,
        Map<String, String> masks,
        boolean[] isFromDeclToken,
        Set<Integer> fromSubqueryScopes,
        Map<String, QualifiedTableRef> baseTableBindings,
        Map<String, DerivedSubqueryScope> derivedSubqueryScopes
    ) {
        int n = tokens.size();
        int j = parseFromItem(tokens, depths, pos, clauseDepth, relations, masks, isFromDeclToken, fromSubqueryScopes, baseTableBindings, derivedSubqueryScopes);
        while (j < n && depths[j] >= clauseDepth) {
            if (depths[j] > clauseDepth) {
                j++;
                continue;
            }
            SqlTok tok = tokens.get(j);
            if (tok.kind() == SqlTokKind.SYMBOL && ",".equals(tok.text())) {
                j = parseFromItem(tokens, depths, j + 1, clauseDepth, relations, masks, isFromDeclToken, fromSubqueryScopes, baseTableBindings, derivedSubqueryScopes);
                continue;
            }
            if (tok.kind() == SqlTokKind.WORD) {
                String w = tok.lower();
                if (SQL_FROM_LIST_STOP_KEYWORDS.contains(w)) break;
                if (SQL_JOIN_MODIFIERS.contains(w)) {
                    j++;
                    continue;
                }
                if ("join".equals(w)) {
                    j = parseFromItem(tokens, depths, j + 1, clauseDepth, relations, masks, isFromDeclToken, fromSubqueryScopes, baseTableBindings, derivedSubqueryScopes);
                    continue;
                }
                if ("on".equals(w)) {
                    j++;
                    while (j < n && depths[j] >= clauseDepth) {
                        if (depths[j] == clauseDepth) {
                            SqlTok cur = tokens.get(j);
                            if (cur.kind() == SqlTokKind.SYMBOL && ",".equals(cur.text())) break;
                            if (cur.kind() == SqlTokKind.WORD
                                && (SQL_FROM_LIST_STOP_KEYWORDS.contains(cur.lower())
                                    || SQL_JOIN_MODIFIERS.contains(cur.lower())
                                    || "join".equals(cur.lower()))) {
                                break;
                            }
                        }
                        j++;
                    }
                    continue;
                }
                if ("using".equals(w)) {
                    j++;
                    if (j < n && depths[j] == clauseDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(j).text())) {
                        j++;
                        while (j < n && !(depths[j] == clauseDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(j).text()))) {
                            j++;
                        }
                        if (j < n) j++;
                    }
                    continue;
                }
            }
            break;
        }
        return j;
    }

    private static int parseFromItem(
        List<SqlTok> tokens,
        int[] depths,
        int pos,
        int clauseDepth,
        Set<String> relations,
        Map<String, String> masks,
        boolean[] isFromDeclToken,
        Set<Integer> fromSubqueryScopes,
        Map<String, QualifiedTableRef> baseTableBindings,
        Map<String, DerivedSubqueryScope> derivedSubqueryScopes
    ) {
        int n = tokens.size();
        int j = pos;
        if (j >= n || depths[j] < clauseDepth) return j;
        QualifiedTableRef parsedTableRef = null;
        String parsedTableNameLower = null;
        DerivedSubqueryScope parsedSubqueryScope = null;
        boolean isParenthesizedJoinGroup = false;
        if (tokens.get(j).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(j).text())) {
            int openParenIdx = j;
            int openDepth = depths[j];
            int peek = j;
            while (peek < n && tokens.get(peek).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(peek).text())) {
                peek++;
            }
            if (peek < n && tokens.get(peek).kind() == SqlTokKind.WORD && "select".equals(tokens.get(peek).lower())) {
                fromSubqueryScopes.add(openParenIdx);
                j++;
                while (j < n && !(depths[j] == openDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(j).text()))) {
                    j++;
                }
                int closeParenIdx = j;
                if (derivedSubqueryScopes != null) {
                    parsedSubqueryScope = collectDerivedSubqueryScope(tokens, depths, openParenIdx, closeParenIdx);
                }
                if (j < n) j++;
            } else {
                isParenthesizedJoinGroup = true;
                j = parseFromClauseList(tokens, depths, j + 1, openDepth + 1, relations, masks, isFromDeclToken, fromSubqueryScopes, baseTableBindings, derivedSubqueryScopes);
                while (j < n && !(depths[j] == openDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && ")".equals(tokens.get(j).text()))) {
                    j++;
                }
                if (j < n) j++;
            }
        } else if (isIdentToken(tokens.get(j))) {
            isFromDeclToken[j] = true;
            String schemaPart = null;
            String tableText = tokens.get(j).text();
            String tableName = tokens.get(j).lower();
            j++;
            while (j + 1 < n && depths[j] == clauseDepth
                && tokens.get(j).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(j).text())
                && isIdentToken(tokens.get(j + 1))) {
                isFromDeclToken[j] = true;
                isFromDeclToken[j + 1] = true;
                schemaPart = tableText;
                tableText = tokens.get(j + 1).text();
                tableName = tokens.get(j + 1).lower();
                j += 2;
            }
            if (j < n && depths[j] == clauseDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(j).text())) {
                throw new AccessDeniedException(422, "Table-valued functions in FROM/JOIN are not allowed when column masking rules are active");
            }
            relations.add(tableName);
            parsedTableRef = new QualifiedTableRef(schemaPart, tableText);
            parsedTableNameLower = tableName;
        } else {
            return j;
        }
        boolean hadAs = false;
        int asTokenIdx = -1;
        if (j < n && depths[j] == clauseDepth && tokens.get(j).kind() == SqlTokKind.WORD && "as".equals(tokens.get(j).lower())) {
            hadAs = true;
            asTokenIdx = j;
            j++;
        }
        boolean boundAlias = false;
        if (j < n && depths[j] == clauseDepth && isIdentToken(tokens.get(j))
            && (hadAs
                || (tokens.get(j).kind() == SqlTokKind.QUOTED_IDENT)
                || (!SQL_FROM_LIST_STOP_KEYWORDS.contains(tokens.get(j).lower())
                    && !SQL_JOIN_MODIFIERS.contains(tokens.get(j).lower())
                    && !"join".equals(tokens.get(j).lower())
                    && !"on".equals(tokens.get(j).lower())
                    && !"using".equals(tokens.get(j).lower())))) {
            if (isParenthesizedJoinGroup && !masks.isEmpty()) {
                throw new AccessDeniedException(
                    422,
                    "Aliased parenthesized JOIN groups in FROM are not allowed when column masking rules are active"
                );
            }
            String aliasLower = tokens.get(j).lower();
            if (!masks.isEmpty() && (SQL_NON_COLUMN_KEYWORDS.contains(aliasLower) || masks.containsKey(aliasLower))) {
                throw new AccessDeniedException(
                    422,
                    "Table alias '" + tokens.get(j).text() + "' collides with a reserved keyword or masked column when column masking rules are active"
                );
            }
            if (asTokenIdx >= 0) isFromDeclToken[asTokenIdx] = true;
            isFromDeclToken[j] = true;
            relations.add(aliasLower);
            if (!masks.isEmpty() && ((baseTableBindings != null && baseTableBindings.containsKey(aliasLower))
                || (derivedSubqueryScopes != null && derivedSubqueryScopes.containsKey(aliasLower)))) {
                throw new AccessDeniedException(
                    422,
                    "Duplicate relation alias '" + tokens.get(j).text() + "' in FROM clause is not allowed when column masking rules are active"
                );
            }
            if (parsedTableRef != null && baseTableBindings != null) {
                baseTableBindings.put(aliasLower, parsedTableRef);
            }
            if (parsedSubqueryScope != null && derivedSubqueryScopes != null) {
                derivedSubqueryScopes.put(aliasLower, parsedSubqueryScope);
            }
            boundAlias = true;
            j++;
        }
        if (!boundAlias && parsedTableRef != null && parsedTableNameLower != null && baseTableBindings != null) {
            if (!masks.isEmpty() && (baseTableBindings.containsKey(parsedTableNameLower)
                || (derivedSubqueryScopes != null && derivedSubqueryScopes.containsKey(parsedTableNameLower)))) {
                throw new AccessDeniedException(
                    422,
                    "Duplicate relation '" + parsedTableRef.table() + "' in FROM clause is not allowed when column masking rules are active"
                );
            }
            baseTableBindings.put(parsedTableNameLower, parsedTableRef);
        }
        if (j < n && depths[j] == clauseDepth && tokens.get(j).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(j).text())) {
            throw new AccessDeniedException(422, "Table-alias column renaming lists are not allowed when column masking rules are active");
        }
        return j;
    }

    private static Set<String> collectRelationsAndRejectColumnAliasLists(
        List<SqlTok> tokens,
        int[] depths,
        Map<String, String> masks,
        boolean[] isFromDeclToken,
        Set<Integer> fromSubqueryScopes
    ) {
        return collectQueryScopesAndRelations(tokens, depths, 0, tokens.size(), masks, isFromDeclToken, fromSubqueryScopes, null);
    }

    private static Set<String> collectQueryScopesAndRelations(
        List<SqlTok> tokens,
        int[] depths,
        int rangeStart,
        int rangeEnd,
        Map<String, String> masks,
        boolean[] isFromDeclToken,
        Set<Integer> fromSubqueryScopes,
        List<QueryScope> queryScopes
    ) {
        Set<String> relations = new HashSet<>();
        int n = Math.min(rangeEnd, tokens.size());
        for (int i = Math.max(0, rangeStart); i < n; i++) {
            SqlTok tok = tokens.get(i);
            if (tok.kind() != SqlTokKind.WORD || !"select".equals(tok.lower())) continue;
            int selectDepth = depths[i];
            int scopeEnd = computeSelectScopeEnd(tokens, depths, i, selectDepth, n);
            Map<String, QualifiedTableRef> scopeBaseTables = new LinkedHashMap<>();
            Map<String, DerivedSubqueryScope> scopeDerived = new LinkedHashMap<>();
            int j = i + 1;
            while (j <= scopeEnd && depths[j] >= selectDepth) {
                if (depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD) {
                    String w = tokens.get(j).lower();
                    if ("from".equals(w)) {
                        parseFromClauseList(
                            tokens, depths, j + 1, selectDepth, relations, masks,
                            isFromDeclToken, fromSubqueryScopes, scopeBaseTables, scopeDerived
                        );
                        break;
                    }
                    if (SQL_FROM_LIST_STOP_KEYWORDS.contains(w)) break;
                }
                j++;
            }
            if (queryScopes != null) {
                queryScopes.add(new QueryScope(i, i, scopeEnd, selectDepth, scopeBaseTables, scopeDerived));
            }
        }
        return relations;
    }

    private static int computeSelectScopeEnd(List<SqlTok> tokens, int[] depths, int selectIdx, int selectDepth, int limit) {
        int end = selectIdx;
        for (int j = selectIdx + 1; j < limit; j++) {
            if (depths[j] < selectDepth) {
                break;
            }
            if (depths[j] == selectDepth && tokens.get(j).kind() == SqlTokKind.WORD
                && SQL_SET_OP_KEYWORDS.contains(tokens.get(j).lower())) {
                break;
            }
            end = j;
        }
        return end;
    }

    private static boolean isWildcardProjectionItem(List<SqlTok> tokens, int start, int end) {
        return (end - start == 1 && tokens.get(start).kind() == SqlTokKind.SYMBOL && "*".equals(tokens.get(start).text()))
            || (end - start == 3 && isIdentToken(tokens.get(start))
                && tokens.get(start + 1).kind() == SqlTokKind.SYMBOL && ".".equals(tokens.get(start + 1).text())
                && tokens.get(start + 2).kind() == SqlTokKind.SYMBOL && "*".equals(tokens.get(start + 2).text()));
    }

    private static int findEnclosingOpenParen(List<SqlTok> tokens, int[] depths, int idx, int currentDepth) {
        if (currentDepth <= 0) return -1;
        for (int k = idx - 1; k >= 0; k--) {
            if (depths[k] == currentDepth - 1 && tokens.get(k).kind() == SqlTokKind.SYMBOL && "(".equals(tokens.get(k).text())) {
                return k;
            }
        }
        return -1;
    }

    private static int unwrapQueryScopeOpenParen(List<SqlTok> tokens, int[] depths, int selectIdx, int selectDepth) {
        int cur = findEnclosingOpenParen(tokens, depths, selectIdx, selectDepth);
        while (cur >= 0) {
            if (cur == 0) return -1;
            SqlTok prev = tokens.get(cur - 1);
            boolean isGroupingParen = (prev.kind() == SqlTokKind.SYMBOL && "(".equals(prev.text()))
                || (prev.kind() == SqlTokKind.WORD && SQL_SET_OP_KEYWORDS.contains(prev.lower()))
                || (prev.kind() == SqlTokKind.WORD && ("all".equals(prev.lower()) || "distinct".equals(prev.lower()))
                    && cur >= 2 && tokens.get(cur - 2).kind() == SqlTokKind.WORD
                    && SQL_SET_OP_KEYWORDS.contains(tokens.get(cur - 2).lower()));
            if (!isGroupingParen) break;
            cur = findEnclosingOpenParen(tokens, depths, cur, depths[cur]);
        }
        return cur;
    }

    private static boolean isSqlIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static boolean isIdentToken(SqlTok tok) {
        return tok.kind() == SqlTokKind.WORD || tok.kind() == SqlTokKind.QUOTED_IDENT;
    }

    static String fingerprint(String value) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("Unable to fingerprint SQL statement", error);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AccessDeniedException(422, message);
    }
}
