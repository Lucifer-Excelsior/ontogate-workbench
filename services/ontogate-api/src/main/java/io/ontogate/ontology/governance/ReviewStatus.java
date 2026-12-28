// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.governance;

import com.fasterxml.jackson.annotation.JsonValue;

public enum ReviewStatus {
    PENDING,
    APPROVED,
    REJECTED;

    @JsonValue
    public String value() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
