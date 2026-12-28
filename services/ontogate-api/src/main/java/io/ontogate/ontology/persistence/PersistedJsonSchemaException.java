// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.persistence;

public class PersistedJsonSchemaException extends RuntimeException {
    public PersistedJsonSchemaException(String message) {
        super(message);
    }

    public PersistedJsonSchemaException(String message, Throwable cause) {
        super(message, cause);
    }
}
