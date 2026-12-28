// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.changes;

public class ChangeSetRejectedException extends RuntimeException {
    public ChangeSetRejectedException(String message) {
        super(message);
    }

    public ChangeSetRejectedException(String message, Throwable cause) {
        super(message, cause);
    }
}
