// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

/** Thrown when a bi-temporal query request contains invalid parameters (e.g., malformed ISO-8601 timestamp). */
public class TemporalQueryRejectedException extends RuntimeException {
    private final int status;

    public TemporalQueryRejectedException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
