// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.project;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.AccessDeniedException;

@Service
public class ProjectNamespaceService {
    private static final Pattern PREFIX = Pattern.compile("^[A-Za-z][A-Za-z0-9._-]{0,63}$");
    private static final Set<String> RESERVED = Set.of("base", "rdf", "rdfs", "owl", "xsd", "sh");
    private static final List<NamespaceBinding> STANDARDS = List.of(
        new NamespaceBinding("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#", "RDF", true),
        new NamespaceBinding("rdfs", "http://www.w3.org/2000/01/rdf-schema#", "RDF Schema", true),
        new NamespaceBinding("owl", "http://www.w3.org/2002/07/owl#", "OWL", true),
        new NamespaceBinding("xsd", "http://www.w3.org/2001/XMLSchema#", "XML Schema", true),
        new NamespaceBinding("sh", "http://www.w3.org/ns/shacl#", "SHACL", true)
    );

    private final JdbcTemplate jdbc;
    private final AuditService audit;

    public ProjectNamespaceService(JdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public List<NamespaceBinding> list(ProjectState project) {
        List<NamespaceBinding> result = new ArrayList<>();
        result.add(new NamespaceBinding("base", project.baseIri(), "Project Default Namespace", true));
        result.addAll(STANDARDS);
        result.addAll(jdbc.query(
            "SELECT prefix, namespace_iri, label FROM project_namespaces WHERE project_id = ? ORDER BY prefix",
            (row, number) -> new NamespaceBinding(
                row.getString("prefix"), row.getString("namespace_iri"), row.getString("label"), false
            ),
            project.id()
        ));
        return result;
    }

    @Transactional
    public List<NamespaceBinding> replace(ProjectState project, List<NamespaceInput> requested, String actorId) {
        List<NamespaceInput> values = requested == null ? List.of() : requested;
        if (values.size() > 100) throw invalid("A project can define at most 100 custom namespaces");
        Set<String> seen = new HashSet<>();
        List<NamespaceInput> normalized = values.stream().map(this::normalize).toList();
        for (NamespaceInput item : normalized) {
            String key = item.prefix().toLowerCase();
            if (RESERVED.contains(key)) throw invalid("Reserved prefix cannot be replaced: " + item.prefix());
            if (!seen.add(key)) throw invalid("Duplicate prefix: " + item.prefix());
        }
        jdbc.queryForList("SELECT id FROM projects WHERE id = ? FOR UPDATE", project.id());
        jdbc.update("DELETE FROM project_namespaces WHERE project_id = ?", project.id());
        Instant now = Instant.now();
        for (NamespaceInput item : normalized) jdbc.update(
            "INSERT INTO project_namespaces (project_id, prefix, namespace_iri, label, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            project.id(), item.prefix(), item.namespaceIri(), item.label(), now.atOffset(ZoneOffset.UTC), now.atOffset(ZoneOffset.UTC)
        );
        audit.record(
            project.id(), "project.namespaces.updated", actorId, project.id(), project.revision(),
            "Replaced custom namespace bindings; count=" + normalized.size()
        );
        return list(project);
    }

    private NamespaceInput normalize(NamespaceInput input) {
        if (input == null) throw invalid("Namespace item is required");
        String prefix = input.prefix() == null ? "" : input.prefix().trim();
        String namespaceIri = input.namespaceIri() == null ? "" : input.namespaceIri().trim();
        String label = input.label() == null ? "" : input.label().trim();
        if (!PREFIX.matcher(prefix).matches()) throw invalid("Invalid namespace prefix: " + prefix);
        try {
            URI iri = URI.create(namespaceIri);
            if (!iri.isAbsolute() || namespaceIri.chars().anyMatch(Character::isWhitespace)) throw invalid("Namespace IRI must be absolute: " + namespaceIri);
        } catch (IllegalArgumentException error) {
            throw invalid("Namespace IRI must be absolute: " + namespaceIri);
        }
        if (label.isBlank()) label = prefix;
        if (label.length() > 255) throw invalid("Namespace label is too long: " + prefix);
        return new NamespaceInput(prefix, namespaceIri, label);
    }

    private static AccessDeniedException invalid(String message) {
        return new AccessDeniedException(422, message);
    }

    public record NamespaceBinding(String prefix, String namespaceIri, String label, boolean builtIn) {}
    public record NamespaceInput(String prefix, String namespaceIri, String label) {}
}
