// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.time.Instant;

import org.apache.jena.rdf.model.Model;

public record ProjectState(
    String id,
    String name,
    String baseIri,
    String defaultLanguage,
    Model ontology,
    Model shapes,
    String revision,
    Instant createdAt
) {}
