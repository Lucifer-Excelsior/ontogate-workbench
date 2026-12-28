// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

public class AccessDeniedException extends RuntimeException {
    private final int status;

    public AccessDeniedException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
