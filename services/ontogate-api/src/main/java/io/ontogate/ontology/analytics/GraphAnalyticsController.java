// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.analytics;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.security.ActorResolver;

@RestController
@RequestMapping("/api/v1")
public class GraphAnalyticsController {
    private final GraphAnalyticsService analytics;
    private final ActorResolver actors;

    public GraphAnalyticsController(GraphAnalyticsService analytics, ActorResolver actors) {
        this.analytics = analytics;
        this.actors = actors;
    }

    @GetMapping("/projects/{projectId}/graph-analytics")
    public GraphAnalyticsService.AnalyticsView analytics(
        @PathVariable String projectId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return analytics.analytics(projectId, actors.resolve(actorId, actorName));
    }
}
