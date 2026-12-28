// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import org.springframework.jdbc.core.JdbcTemplate;
import io.ontogate.ontology.security.AccessDeniedException;

/** Checks the stored definition mode before executing a query template revision. */
final class RuntimeTemplateExecutionMode {
    private RuntimeTemplateExecutionMode() {}

    static void requireLegacyDatabase(JdbcTemplate jdbc, String revisionId) {
        if (jdbc.queryForList("""
            SELECT id FROM connector_query_template_revisions
             WHERE id=? AND execution_mode='LEGACY' AND runtime_authorization_contract_json IS NULL
            """, String.class, revisionId).size() != 1) {
            throw new AccessDeniedException(409, "SOURCE_AUTHORIZATION_REQUIRED");
        }
    }
}
