// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.collaboration;

public class OntologyCollaborationException extends RuntimeException {
    private final int status;

    public OntologyCollaborationException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() { return status; }
}
