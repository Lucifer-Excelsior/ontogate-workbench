// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.project.OntologyImpactService;
import io.ontogate.ontology.project.OntologyImpactService.ProjectImpact;
import io.ontogate.ontology.project.OntologyReferenceRewriteService;
import io.ontogate.ontology.project.OntologyReferenceRewriteService.ReferenceRewriteView;
import io.ontogate.ontology.project.OntologyWorkbenchService;
import io.ontogate.ontology.project.OntologyWorkbenchService.WorkbenchSession;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class OntologyWorkbenchController {
    private static final String ACTOR_ID = "X-Actor-Id";
    private static final String ACTOR_NAME = "X-Actor-Name";
    private static final Pattern REVISION_PATTERN = Pattern.compile("^sha256:[a-f0-9]{64}$");
    private static final Set<String> ALLOWED_SESSION_FIELDS = Set.of("draft", "redoRevisions");
    private final OntologyWorkbenchService workbench;
    private final OntologyImpactService impact;
    private final OntologyReferenceRewriteService referenceRewrites;
    private final ActorResolver actors;

    public OntologyWorkbenchController(
        OntologyWorkbenchService workbench,
        OntologyImpactService impact,
        OntologyReferenceRewriteService referenceRewrites,
        ActorResolver actors
    ) {
        this.workbench = workbench;
        this.impact = impact;
        this.referenceRewrites = referenceRewrites;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/reference-rewrites")
    public List<ReferenceRewriteView> referenceRewrites(
        @PathVariable String projectId,
        @RequestHeader(name = ACTOR_ID, required = false) String actorId,
        @RequestHeader(name = ACTOR_NAME, required = false) String actorName
    ) {
        return referenceRewrites.list(projectId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/ontology-impact")
    public ProjectImpact ontologyImpact(
        @PathVariable String projectId,
        @RequestHeader(name = ACTOR_ID, required = false) String actorId,
        @RequestHeader(name = ACTOR_NAME, required = false) String actorName
    ) {
        return impact.impact(projectId, actors.resolve(actorId, actorName));
    }

    @GetMapping("/projects/{projectId}/ontology-workbench-session")
    public WorkbenchSession get(
        @PathVariable String projectId,
        @RequestHeader(name = ACTOR_ID, required = false) String actorId,
        @RequestHeader(name = ACTOR_NAME, required = false) String actorName
    ) {
        return workbench.get(projectId, actors.resolve(actorId, actorName));
    }

    @PutMapping("/projects/{projectId}/ontology-workbench-session")
    public WorkbenchSession save(
        @PathVariable String projectId,
        @RequestBody JsonNode body,
        @RequestHeader(name = ACTOR_ID, required = false) String actorId,
        @RequestHeader(name = ACTOR_NAME, required = false) String actorName
    ) {
        SaveWorkbenchSession request = parseSaveRequest(body);
        return workbench.save(projectId, request.draft(), request.redoRevisions(), actors.resolve(actorId, actorName));
    }

    private static SaveWorkbenchSession parseSaveRequest(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new AccessDeniedException(422, "Workbench session payload must be a JSON object");
        }
        var names = body.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            if (!ALLOWED_SESSION_FIELDS.contains(field)) {
                throw new AccessDeniedException(422, "Unsupported field in workbench session payload: " + field);
            }
        }
        JsonNode draft = body.get("draft");
        if (draft == null || !draft.isObject()) {
            throw new AccessDeniedException(422, "Workbench session requires a JSON object 'draft' field");
        }
        JsonNode redoNode = body.get("redoRevisions");
        if (redoNode == null || !redoNode.isArray()) {
            throw new AccessDeniedException(422, "Workbench session requires a 'redoRevisions' array field");
        }
        if (redoNode.size() > 50) {
            throw new AccessDeniedException(422, "redoRevisions must contain at most 50 entries");
        }
        List<String> redoRevisions = new ArrayList<>(redoNode.size());
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode entry : redoNode) {
            if (entry == null || !entry.isTextual() || !REVISION_PATTERN.matcher(entry.asText()).matches()) {
                throw new AccessDeniedException(422, "Every redoRevisions item must match sha256:<64 lowercase hex chars>");
            }
            String value = entry.asText();
            if (!seen.add(value)) {
                throw new AccessDeniedException(422, "redoRevisions must not contain duplicate revisions");
            }
            redoRevisions.add(value);
        }
        return new SaveWorkbenchSession(draft, List.copyOf(redoRevisions));
    }

    @DeleteMapping("/projects/{projectId}/ontology-workbench-session")
    public ResponseEntity<Void> clear(
        @PathVariable String projectId,
        @RequestHeader(name = ACTOR_ID, required = false) String actorId,
        @RequestHeader(name = ACTOR_NAME, required = false) String actorName
    ) {
        workbench.clear(projectId, actors.resolve(actorId, actorName));
        return ResponseEntity.noContent().build();
    }

    public record SaveWorkbenchSession(JsonNode draft, List<String> redoRevisions) {}
}
