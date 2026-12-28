// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

public class ProjectNotFoundException extends RuntimeException {
    public ProjectNotFoundException(String id) {
        super("Project not found: " + id);
    }
}
