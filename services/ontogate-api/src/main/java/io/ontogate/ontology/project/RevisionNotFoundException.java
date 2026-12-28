// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

public class RevisionNotFoundException extends RuntimeException {
    public RevisionNotFoundException(String message) {
        super(message);
    }
}
