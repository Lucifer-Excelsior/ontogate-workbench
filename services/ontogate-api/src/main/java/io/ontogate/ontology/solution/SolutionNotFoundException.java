// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

public class SolutionNotFoundException extends RuntimeException {
    public SolutionNotFoundException(String id) {
        super("Resource not found");
    }
}
