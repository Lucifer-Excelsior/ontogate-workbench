// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.solution.SolutionModels.SemanticMapping;

/** Shared SQL scope gate. Mapping rows and revisions remain the authoritative mapping stores. */
public final class MappingScopeService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public MappingScopeService(JdbcTemplate jdbc,ObjectMapper json){this.jdbc=jdbc;this.json=json;}
    public record Baseline(long version,String scopeSha256,String revisionId,boolean managed) {}
    public record Snapshot(Baseline baseline,List<SemanticMapping> mappings) {}
    public void lockSolution(String solution) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Mapping writes require a transaction");
        if(jdbc.queryForList("SELECT id FROM solutions WHERE id=? FOR UPDATE",solution).isEmpty())throw fail(404,"SOLUTION_NOT_FOUND");
    }
    public Snapshot snapshot(String solution,String resource,String scope,List<String> selectors) {
        var allowed=new HashSet<>(selectors);
        List<SemanticMapping> mappings=jdbc.query("SELECT id,solution_id,resource_id,source_selector,target_iri,mapping_kind,target_class_iri,lookup_selector,transform_expression,created_at FROM semantic_mappings WHERE solution_id=? AND resource_id=? ORDER BY source_selector,id",
            (rs,n)->new SemanticMapping(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getObject(10,OffsetDateTime.class).toInstant()),solution,resource).stream().filter(m->allowed.contains(m.sourceSelector())).toList();
        var markers=jdbc.queryForList("SELECT scope_version,mapping_revision_id FROM semantic_mapping_scopes WHERE solution_id=? AND resource_id=? AND source_scope=?",solution,resource,scope);
        var revisions=jdbc.queryForList("SELECT id FROM semantic_mapping_revisions WHERE solution_id=? AND resource_id=? AND source_scope=? ORDER BY created_at DESC,id DESC LIMIT 1",String.class,solution,resource,scope);
        return new Snapshot(new Baseline(markers.isEmpty()?0:((Number)markers.getFirst().get("scope_version")).longValue(),hash(mappings),markers.isEmpty()?(revisions.isEmpty()?null:revisions.getFirst()):(String)markers.getFirst().get("mapping_revision_id"),!markers.isEmpty()),mappings);
    }
    /** Direct legacy endpoints cannot borrow a managed scope's approval. Caller holds the Solution lock. */
    void rejectDirect(String solution,String resource,String selector) {
        for(String encoded:jdbc.queryForList("SELECT selectors_json FROM semantic_mapping_scopes WHERE solution_id=? AND resource_id=?",String.class,solution,resource))
            if(strings(encoded).contains(selector))throw fail(409,"MAPPING_RECONFIRM_REQUIRED");
    }
    static final class Lease {
        private final String solution,resource,scope;
        private final List<String> selectors;
        private final Object transaction;
        private final boolean managed;
        private final Snapshot before;
        private Lease(String solution,String resource,String scope,List<String> selectors,Object transaction,boolean managed,Snapshot before) {
            this.solution=solution;this.resource=resource;this.scope=scope;this.selectors=selectors;this.transaction=transaction;this.managed=managed;this.before=before;
        }
        boolean managed(){return managed;}
    }
    Lease lock(String solution,String resource,String scope,List<String> selectors,Long expectedVersion,String expectedSha,boolean manage) {
        lockSolution(solution);
        jdbc.queryForList("SELECT source_scope FROM semantic_mapping_scopes WHERE solution_id=? AND resource_id=? ORDER BY source_scope FOR UPDATE",solution,resource);
        var sorted=selectors.stream().sorted().distinct().toList();
        for(var row:jdbc.queryForList("SELECT source_scope,selectors_json FROM semantic_mapping_scopes WHERE solution_id=? AND resource_id=?",solution,resource)) {
            List<String> existing=strings((String)row.get("selectors_json"));
            if(!scope.equals(row.get("source_scope")) && existing.stream().anyMatch(sorted::contains))throw fail(409,"AMBIGUOUS_MAPPING_SCOPE");
            if(scope.equals(row.get("source_scope")) && !existing.equals(sorted))throw fail(409,"MAPPING_SCOPE_DEFINITION_CHANGED");
        }
        var before=snapshot(solution,resource,scope,sorted);
        if(before.baseline().managed() || manage) {
            if(expectedVersion==null || expectedSha==null)throw fail(409,"MAPPING_RECONFIRM_REQUIRED");
            if(expectedVersion!=before.baseline().version() || !expectedSha.equals(before.baseline().scopeSha256()))throw fail(409,"MAPPING_BASE_CHANGED");
        }
        return new Lease(solution,resource,scope,sorted,TransactionSynchronizationManager.getResource(jdbc.getDataSource()),manage || before.baseline().managed(),before);
    }
    void permit(Lease lease,String solution,String resource,String selector) {
        if(lease==null || !TransactionSynchronizationManager.isActualTransactionActive() || lease.transaction!=TransactionSynchronizationManager.getResource(jdbc.getDataSource()) || !lease.solution.equals(solution) || !lease.resource.equals(resource) || !lease.selectors.contains(selector))throw fail(409,"MAPPING_SCOPE_LEASE_REQUIRED");
    }
    void finish(Lease lease,String revision) {
        if(!lease.managed)return;
        var after=snapshot(lease.solution,lease.resource,lease.scope,lease.selectors);
        if(lease.before.baseline().managed()) {
            if(jdbc.update("UPDATE semantic_mapping_scopes SET scope_version=scope_version+1,scope_sha256=?,mapping_revision_id=? WHERE solution_id=? AND resource_id=? AND source_scope=? AND scope_version=?",after.baseline().scopeSha256(),revision,lease.solution,lease.resource,lease.scope,lease.before.baseline().version())!=1)throw fail(409,"MAPPING_BASE_CHANGED");
        } else jdbc.update("INSERT INTO semantic_mapping_scopes(solution_id,resource_id,source_scope,selectors_json,scope_version,scope_sha256,mapping_revision_id) VALUES (?,?,?,?,1,?,?)",lease.solution,lease.resource,lease.scope,write(lease.selectors),after.baseline().scopeSha256(),revision);
    }
    public String hash(Object value) {
        try{return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(write(canonical(json.valueToTree(value))).getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}
    }
    private JsonNode canonical(JsonNode n){if(n.isObject()){var out=json.createObjectNode();var sorted=new TreeMap<String,JsonNode>();n.properties().forEach(e->sorted.put(e.getKey(),canonical(e.getValue())));sorted.forEach(out::set);return out;}if(n.isArray()){var out=json.createArrayNode();n.forEach(v->out.add(canonical(v)));return out;}return n;}
    private List<String> strings(String raw){try{return json.readValue(raw,json.getTypeFactory().constructCollectionType(List.class,String.class));}catch(Exception e){throw new IllegalStateException(e);}}
    private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    private AccessDeniedException fail(int status,String code){return new AccessDeniedException(status,code);}
}
