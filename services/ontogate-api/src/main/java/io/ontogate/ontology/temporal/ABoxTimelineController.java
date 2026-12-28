// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.temporal;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class ABoxTimelineController {
    private final ABoxTimelineService timeline;
    private final ActorResolver actors;

    public ABoxTimelineController(ABoxTimelineService timeline, ActorResolver actors) {
        this.timeline = timeline;
        this.actors = actors;
    }

    /**
     * Returns currently recorded bi-temporal assertions ({@code recorded_until IS NULL}).
     * By default returns open-ended current facts ({@code valid_until IS NULL}); pass
     * {@code includeBounded=true} to include finite-window bi-temporal occurrences as well.
     */
    @GetMapping("/projects/{projectId}/abox/facts")
    public ABoxTimelineService.TimelineView facts(
        @PathVariable String projectId,
        @RequestParam(defaultValue = "false") boolean includeBounded,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return timeline.facts(projectId, includeBounded, actors.resolve(actorId, actorName));
    }

    /** Point-in-time bi-temporal query: asOf (transaction time, defaults to now) x validAt (domain validity time). */
    @GetMapping("/projects/{projectId}/abox/state-at")
    public ABoxTimelineService.TimelineView stateAt(
        @PathVariable String projectId,
        @RequestParam(required = false) String asOf,
        @RequestParam(required = false) String validAt,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return timeline.stateAt(projectId, asOf, validAt, actors.resolve(actorId, actorName));
    }

    /** Exports the full bi-temporal fact timeline as portable W3C Turtle (RDF Reification + PROV-O + OWL-Time). */
    @GetMapping(value = "/projects/{projectId}/abox/timeline/export", produces = "text/turtle")
    public ResponseEntity<byte[]> exportTimeline(
        @PathVariable String projectId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        byte[] turtle = timeline.exportTimelineTurtle(projectId, actors.resolve(actorId, actorName));
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/turtle;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("timeline.ttl").build().toString())
            .body(turtle);
    }
}
