// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import io.ontogate.ontology.datasource.DataSourceModels.DataSource;
import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.materialization.ProductionMaterializationService;
import io.ontogate.ontology.solution.SolutionModels.SolutionResource;
import io.ontogate.ontology.solution.SolutionModels.SolutionWorkspace;
import io.ontogate.ontology.solution.SolutionService;

@SpringBootTest(properties = {
    "ontology.platform.dataset-directory=target/test-data/tenant-scope-${random.uuid}",
    "ontology.platform.release-directory=target/test-releases/tenant-scope-${random.uuid}"
})
@ActiveProfiles("test")
class TenantAssetIsolationIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSourceService dataSources;
    @Autowired SolutionService solutions;
    @Autowired ProductionMaterializationService productionMaterializations;

    @Test
    void isolatesAssetsForTheSameActorAcrossOrganizationsAndTenants() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String tenantOne = "urn:tenant:scope-" + suffix;
        String tenantTwo = "urn:tenant:other-" + suffix;
        String organizationA = "urn:organization:a-" + suffix;
        String organizationB = "urn:organization:b-" + suffix;
        String organizationC = "urn:organization:c-" + suffix;
        insertTenant(tenantOne, "tenant-a-" + suffix);
        insertTenant(tenantTwo, "tenant-b-" + suffix);
        insertOrganization(organizationA, tenantOne, "org-a-" + suffix);
        insertOrganization(organizationB, tenantOne, "org-b-" + suffix);
        insertOrganization(organizationC, tenantTwo, "org-c-" + suffix);

        String actorId = "urn:user:same-actor-" + suffix;
        Actor actorA = new Actor(actorId, "Same Actor", organizationA, tenantOne);
        Actor actorB = new Actor(actorId, "Same Actor", organizationB, tenantOne);
        Actor actorC = new Actor(actorId, "Same Actor", organizationC, tenantTwo);

        SolutionWorkspace solutionA = solution("A", suffix, actorA);
        SolutionWorkspace solutionB = solution("B", suffix, actorB);
        SolutionWorkspace solutionC = solution("C", suffix, actorC);
        DataSource sourceA = source("A", suffix, actorA);
        DataSource sourceB = source("B", suffix, actorB);
        DataSource sourceC = source("C", suffix, actorC);
        String sharedAlias = "CRED_SHARED_" + suffix.toUpperCase();
        dataSources.saveCredential(sharedAlias, "Credential A", "ACTIVE", "A", actorA);
        dataSources.saveCredential(sharedAlias, "Credential B", "ACTIVE", "B", actorB);
        dataSources.saveCredential(sharedAlias, "Credential C", "ACTIVE", "C", actorC);

        assertThat(solutions.list(actorA)).extracting(item -> item.id()).contains(solutionA.solution().id()).doesNotContain(solutionB.solution().id(), solutionC.solution().id());
        assertThat(solutions.list(actorB)).extracting(item -> item.id()).contains(solutionB.solution().id()).doesNotContain(solutionA.solution().id(), solutionC.solution().id());
        assertThat(solutions.list(actorC)).extracting(item -> item.id()).contains(solutionC.solution().id()).doesNotContain(solutionA.solution().id(), solutionB.solution().id());
        assertThat(dataSources.list("", "", "", "", actorA)).extracting(DataSource::id).contains(sourceA.id()).doesNotContain(sourceB.id(), sourceC.id());
        assertThat(dataSources.list("", "", "", "", actorB)).extracting(DataSource::id).contains(sourceB.id()).doesNotContain(sourceA.id(), sourceC.id());
        assertThat(dataSources.list("", "", "", "", actorC)).extracting(DataSource::id).contains(sourceC.id()).doesNotContain(sourceA.id(), sourceB.id());
        assertThat(dataSources.credentials(actorA)).extracting(item -> item.displayName()).containsExactly("Credential A");
        assertThat(dataSources.credentials(actorB)).extracting(item -> item.displayName()).containsExactly("Credential B");
        assertThat(dataSources.credentials(actorC)).extracting(item -> item.displayName()).containsExactly("Credential C");

        assertThatThrownBy(() -> dataSources.get(sourceA.id(), actorB))
            .isInstanceOf(AccessDeniedException.class).extracting("status").isEqualTo(403);
        assertThatThrownBy(() -> dataSources.get(sourceA.id(), actorC))
            .isInstanceOf(AccessDeniedException.class).extracting("status").isEqualTo(403);

        SolutionResource resource = dataSources.bind(sourceA.id(), solutionA.solution().id(), actorA);
        String discoveryId = "urn:discovery:scope-" + suffix;
        jdbc.update("INSERT INTO resource_discoveries (id,solution_id,resource_id,document_type,document_title,document_version,source_fingerprint,operation_count,field_count,discovery_json,created_by,created_at) VALUES (?,?,?,'OPENAPI','Scope','1','sha256:scope',0,0,'{}',?,?)",
            discoveryId, solutionA.solution().id(), resource.id(), actorA.id(), OffsetDateTime.now());
        String projectId = solutionA.solution().ontologyProjectId();
        String revision = jdbc.queryForObject("SELECT current_revision FROM projects WHERE id=?", String.class, projectId);
        String planId = "urn:materialization-plan:scope-" + suffix;
        jdbc.update("INSERT INTO materialization_plans (id,solution_id,resource_id,discovery_id,project_id,name,source_scope,record_class_iri,identity_selector,entity_iri_prefix,row_limit,null_policy,ontology_revision,mapping_revision,mapping_count,mapping_snapshot_json,status,created_by,created_at) VALUES (?,?,?,?,?,'Scope plan','GET /scope','https://example.org/Scope','id','https://example.org/items/',100,'SKIP_NULL',?,'sha256:mapping',0,'[]','ACTIVE',?,?)",
            planId, solutionA.solution().id(), resource.id(), discoveryId, projectId, revision, actorA.id(), OffsetDateTime.now());
        productionMaterializations.configure(planId, "INTERVAL", 30, "FULL", "WATERMARK", "IGNORE", null, null,
            "SINGLE", null, null, 100, 10, 100, 100, 60, 0.1, 3, actorA);
        assertThat(jdbc.queryForMap("SELECT tenant_id,organization_id FROM materialization_run_policies WHERE plan_id=?", planId))
            .containsEntry("tenant_id", tenantOne).containsEntry("organization_id", organizationA);
    }

    private SolutionWorkspace solution(String label, String suffix, Actor actor) {
        return solutions.create("Isolated Solution " + label + " " + suffix, "Isolated asset", "Verify tenant scope", "Governance", "Domain Engineers",
            "https://example.org/tenant/" + suffix + "/" + label + "#", "en", List.of(), actor);
    }

    private DataSource source(String label, String suffix, Actor actor) {
        return dataSources.create("Isolated DataSource " + label + " " + suffix, "API", "GOVERNANCE", List.of("scope"), "MOCK", null,
            "Isolated asset", "{\"items\":[]}", actor);
    }

    private void insertTenant(String id, String slug) {
        jdbc.update("INSERT INTO identity_tenants (id,name,slug,status,created_at) VALUES (?,?,?,'ACTIVE',?)",
            id, slug, slug, OffsetDateTime.now());
    }

    private void insertOrganization(String id, String tenantId, String slug) {
        jdbc.update("INSERT INTO identity_organizations (id,tenant_id,name,slug,status,created_at) VALUES (?,?,?,?,'ACTIVE',?)",
            id, tenantId, slug, slug, OffsetDateTime.now());
    }
}
