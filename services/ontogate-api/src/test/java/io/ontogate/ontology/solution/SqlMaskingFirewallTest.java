// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.ontogate.ontology.security.AccessDeniedException;

class SqlMaskingFirewallTest {
    @Test
    void blocksPostgres17CatalogPrivilegeAndQueryIntrospectionFunctions() {
        List<String> forbiddenQueries = List.of(
            "SELECT current_query() AS q",
            "SELECT \"current_query\"() AS q",
            "SELECT current_schemas(true) AS s",
            "SELECT session_user AS u",
            "SELECT system_user AS u",
            "SELECT to_regclass('public.projects') AS r",
            "SELECT to_regrole('ontogate') AS r",
            "SELECT to_regnamespace('public') AS r",
            "SELECT to_regproc('now') AS r",
            "SELECT to_regprocedure('now()') AS r",
            "SELECT to_regoper('+') AS r",
            "SELECT to_regoperator('+(integer,integer)') AS r",
            "SELECT to_regtype('integer') AS r",
            "SELECT to_regcollation('default') AS r",
            "SELECT to_regdictionary('simple') AS r",
            "SELECT format_type(23, -1) AS t",
            "SELECT obj_description(1259, 'pg_class') AS d",
            "SELECT col_description(1259, 1) AS d",
            "SELECT shobj_description(1259, 'pg_database') AS d",
            "SELECT has_table_privilege('projects', 'SELECT') AS p",
            "SELECT has_column_privilege('projects', 'id', 'SELECT') AS p",
            "SELECT has_any_column_privilege('projects', 'SELECT') AS p",
            "SELECT has_schema_privilege('public', 'USAGE') AS p",
            "SELECT has_database_privilege('ontogate', 'CONNECT') AS p",
            "SELECT has_function_privilege('now()', 'EXECUTE') AS p",
            "SELECT has_sequence_privilege('my_seq', 'SELECT') AS p",
            "SELECT has_server_privilege('srv', 'USAGE') AS p",
            "SELECT has_tablespace_privilege('pg_default', 'CREATE') AS p",
            "SELECT has_type_privilege('integer', 'USAGE') AS p",
            "SELECT has_foreign_data_wrapper_privilege('fdw', 'USAGE') AS p",
            "SELECT has_language_privilege('sql', 'USAGE') AS p",
            "SELECT has_parameter_privilege('work_mem', 'SET') AS p"
        );
        for (String sql : forbiddenQueries) {
            assertThatThrownBy(() -> SqlMaskingFirewall.validateSql(sql))
                .as("Expected forbidden PG17 introspection SQL to be rejected: %s", sql)
                .isInstanceOf(AccessDeniedException.class)
                .satisfies(err -> assertThat(((AccessDeniedException) err).status()).isEqualTo(422));
        }
    }

    @Test
    void allowsNormalReadOnlySelectQueries() {
        String valid = "SELECT id, name, status FROM equipment WHERE id > :minId ORDER BY id";
        assertThat(SqlMaskingFirewall.validateSql(valid)).isEqualTo(valid);
    }
}
