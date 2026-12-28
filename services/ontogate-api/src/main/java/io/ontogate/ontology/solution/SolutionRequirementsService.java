// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.solution;

import static io.ontogate.ontology.solution.SolutionModels.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import io.ontogate.ontology.datasource.DataSourceService;
import io.ontogate.ontology.project.ProjectService;
import io.ontogate.ontology.security.*;

/** One domain codec, aggregate lock and capture implementation for all consumers. */
@Service
public class SolutionRequirementsService {
    private static final Pattern KEY = Pattern.compile("^[a-z][a-z0-9_-]{0,63}$");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectService projects;
    private final ProjectAccessService access;
    private final DataSourceService dataSources;

    public SolutionRequirementsService(JdbcTemplate jdbc, ObjectMapper json, ProjectService projects,
                                       ProjectAccessService access, DataSourceService dataSources) {
        this.jdbc=jdbc; this.json=json; this.projects=projects; this.access=access; this.dataSources=dataSources;
    }

    public record LockedSolution(String id, String projectId, long requirementsRevision, String status) {}

    @Transactional(propagation=Propagation.MANDATORY)
    public LockedSolution lockForWrite(String id, Long expected, Actor actor, boolean extensionWrite) {
        if (extensionWrite && expected==null) throw invalid("expectedRequirementsRevision is required for new fields");
        if (expected!=null && expected<1) throw invalid("expectedRequirementsRevision must be positive");
        LockedSolution value=jdbc.query("SELECT id,ontology_project_id,requirements_revision,status FROM solutions WHERE id=? FOR UPDATE",
            (rs,n)->new LockedSolution(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getString(4)),id).stream()
            .findFirst().orElseThrow(()->new AccessDeniedException(404,"Solution not found"));
        access.requireRole(value.projectId(),actor,ProjectRole.MODELER);
        if (expected!=null && expected!=value.requirementsRevision())
            throw new AccessDeniedException(409,"REQUIREMENTS_REVISION_CONFLICT: refresh the requirements workspace");
        if (extensionWrite && "ARCHIVED".equals(value.status())) throw new AccessDeniedException(409,"Archived requirements are read-only");
        return value;
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public LockedSolution lockProjectForWrite(String projectId, Long expected, Actor actor) {
        access.requireRole(projectId,actor,ProjectRole.MODELER);
        return lockForWrite(solutionId(projectId),expected,actor,false);
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void touch(String solutionId) {
        if(jdbc.update("UPDATE solutions SET requirements_revision=requirements_revision+1,updated_at=? WHERE id=?",
            OffsetDateTime.now(ZoneOffset.UTC),solutionId)!=1) throw new AccessDeniedException(404,"Solution not found");
    }

    private String solutionId(String projectId) {
        List<String> ids=jdbc.queryForList("SELECT id FROM solutions WHERE ontology_project_id=?",String.class,projectId);
        if(ids.size()>1) throw new AccessDeniedException(409,"Multiple solutions for this ontology project");
        if(ids.isEmpty()) throw invalid("Project is not linked to a solution");
        return ids.getFirst();
    }

    public List<AcceptanceTarget> targets(JsonNode input) {
        if(input==null || !input.isArray() || input.size()>20) throw invalid("acceptanceTargets must be an array of at most 20 targets");
        for (JsonNode item : input) if (!item.path("target").isNumber() || (item.has("critical") && !item.path("critical").isBoolean()))
            throw invalid("Target ratio and critical flag must be typed JSON values");
        List<AcceptanceTarget> result=read(input,new TypeReference<List<AcceptanceTarget>>(){});
        Set<String> keys=new HashSet<>();
        for(AcceptanceTarget target:result) {
            if(target==null) throw invalid("Invalid acceptance target");
            key(target.key(),keys); text(target.description(),1000);
            if(!Set.of("TECHNICAL_PASS_RATE","MANUAL_TIME_REDUCTION_RATE").contains(Objects.toString(target.metric(),"")) ||
               !"GTE".equals(target.comparator()) || !"RATIO".equals(target.unit()) || target.target()==null ||
               target.target().signum()<0 || target.target().compareTo(java.math.BigDecimal.ONE)>0)
                throw invalid("Invalid acceptance target metric, comparator, unit or ratio");
        }
        return List.copyOf(result);
    }

    public List<AcceptanceTarget> readTargets(String stored) { return targets(tree(stored)); }

    public QuestionTraceability trace(JsonNode input) {
        if(input==null || !input.isObject() || input.toString().getBytes(StandardCharsets.UTF_8).length>131072)
            throw invalid("traceability must be an object of at most 128 KiB");
        ObjectNode node=((ObjectNode)input).deepCopy();
        if(!node.has("schemaVersion")) node.put("schemaVersion",1);
        if(!node.path("schemaVersion").isIntegralNumber() || !node.path("schemaVersion").canConvertToInt() || node.path("schemaVersion").asInt()!=1) throw invalid("Unsupported traceability schemaVersion");
        for(String field:List.of("dataRequirements","applicationTargets","capabilityTestIds","semanticCaseRefs")) array(node,field);
        for (JsonNode need : node.path("dataRequirements")) {
            if (!need.isObject() || (need.has("required") && !need.path("required").isBoolean())) throw invalid("Invalid data requirement");
            for (String field : List.of("resourceRefs", "documentRefs", "mappingRevisionIds"))
                if (need.has(field) && !need.path(field).isArray()) throw invalid("Reference collections must be arrays");
            for (JsonNode document : need.path("documentRefs"))
                if (!document.isObject() || (document.has("blockIds") && !document.path("blockIds").isArray())) throw invalid("Invalid document reference");
        }
        QuestionTraceability raw=read(node,new TypeReference<QuestionTraceability>(){});
        limited(raw.dataRequirements(),30); limited(raw.applicationTargets(),20); limited(raw.capabilityTestIds(),100); limited(raw.semanticCaseRefs(),100);
        Set<String> keys=new HashSet<>(); List<DataRequirement> needs=new ArrayList<>();
        for(DataRequirement need:raw.dataRequirements()) {
            if(need==null) throw invalid("Invalid data requirement");
            key(need.key(),keys); text(need.description(),1000);
            List<ResourceReference> resources=list(need.resourceRefs(),100);
            List<DocumentReference> documents=new ArrayList<>();
            for(ResourceReference ref:resources) { if(ref==null)throw invalid("Invalid resource reference"); id(ref.resourceId());id(ref.discoveryId()); }
            for(DocumentReference ref:list(need.documentRefs(),100)) {
                if(ref==null)throw invalid("Invalid document reference"); id(ref.documentId());
                List<String> blocks=strings(ref.blockIds(),100);
                if(ref.parseRunId()!=null)id(ref.parseRunId());
                if(!blocks.isEmpty()&&ref.parseRunId()==null)throw invalid("Block references require parseRunId");
                documents.add(new DocumentReference(ref.documentId(),ref.parseRunId(),blocks));
            }
            needs.add(new DataRequirement(need.key(),need.description(),need.required()==null?true:need.required(),
                unique(resources),unique(documents),strings(need.mappingRevisionIds(),100)));
        }
        for(ApplicationTarget target:raw.applicationTargets()) {
            if(target==null)throw invalid("Invalid application target"); id(target.applicationId());id(target.applicationVersionId());
            if(target.scenarioBindingId()!=null)id(target.scenarioBindingId());
        }
        for(SemanticCaseReference ref:raw.semanticCaseRefs()) {
            if(ref==null)throw invalid("Invalid semantic case reference"); id(ref.applicationId());id(ref.suiteId());id(ref.caseId());
            if(raw.applicationTargets().stream().noneMatch(t->t.applicationId().equals(ref.applicationId())))
                throw invalid("Semantic case requires an application target");
        }
        return new QuestionTraceability(1,List.copyOf(needs),unique(raw.applicationTargets()),strings(raw.capabilityTestIds(),100),unique(raw.semanticCaseRefs()));
    }

    public QuestionTraceability readTrace(String stored) { return trace(tree(stored)); }

    public String write(Object value) { try { return json.writeValueAsString(value); } catch(Exception e) { throw new IllegalStateException(e); } }

    public void validateTrace(String solutionId, String projectId, QuestionTraceability trace, Actor actor) {
        List<SourceReference> refs=resolve(solutionId,projectId,trace,actor);
        if(refs.stream().anyMatch(ref->"UNAVAILABLE".equals(ref.status()))) throw invalid("A traceability reference is unavailable in this scope");
    }

    private record EvidenceBlock(String needKey,String documentId,String parseRunId,String blockId) {}

    private Set<EvidenceBlock> evidenceBlocks(QuestionTraceability trace) {
        Set<EvidenceBlock> blocks=new HashSet<>();
        for(DataRequirement need:trace.dataRequirements()) {
            for(DocumentReference ref:need.documentRefs()) {
                for(String block:ref.blockIds()) blocks.add(new EvidenceBlock(need.key(),ref.documentId(),ref.parseRunId(),block));
            }
        }
        return blocks;
    }

    /** Check newly attached blocks in the question write transaction; old references retain their original shape. */
    @Transactional(propagation=Propagation.MANDATORY)
    public void validateNewDocumentEvidence(String projectId,QuestionTraceability previous,QuestionTraceability next,Actor actor) {
        var added=evidenceBlocks(next);
        added.removeAll(evidenceBlocks(previous));
        if(added.isEmpty())return;

        access.lockVerificationRole(projectId,List.of(ProjectRole.MODELER.name()),actor);
        Set<String> sourceIds=new TreeSet<>();
        // Parse and archive serialize against the same asset row.
        for(String documentId:added.stream().map(EvidenceBlock::documentId).distinct().sorted().toList()) {
            var sources=jdbc.query("""
                SELECT data_source_id FROM document_assets
                 WHERE id=? AND project_id=? AND status='PARSED' FOR UPDATE
                """,(rs,n)->rs.getString(1),documentId,projectId);
            if(sources.size()!=1)throw documentEvidenceChanged();
            if(sources.getFirst()!=null)sourceIds.add(sources.getFirst());
        }
        for(String sourceId:sourceIds) {
            // Membership before source, the same order as source deletion.
            var member=jdbc.queryForList("""
                SELECT role FROM data_source_members WHERE data_source_id=? AND actor_id=? FOR UPDATE
                """,String.class,sourceId,actor.id());
            if(member.size()!=1)throw documentEvidenceChanged();
            var source=jdbc.queryForList("""
                SELECT id FROM data_sources
                 WHERE id=? AND tenant_id=? AND organization_id=? AND status='ACTIVE' FOR UPDATE
                """,String.class,sourceId,actor.tenantId(),actor.organizationId());
            if(source.size()!=1)throw documentEvidenceChanged();
        }
        for(EvidenceBlock block:added) {
            var digests=jdbc.queryForList("""
                SELECT b.text_sha256 FROM document_blocks b
                JOIN document_parse_runs r ON r.id=b.parse_run_id AND r.document_id=b.document_id
                 WHERE b.id=? AND b.document_id=? AND r.id=? AND r.status='COMPLETED'
                   AND r.completed_at IS NOT NULL
                """,String.class,block.blockId(),block.documentId(),block.parseRunId());
            if(digests.size()!=1 || digests.getFirst()==null || !digests.getFirst().matches("sha256:[0-9a-f]{64}"))
                throw documentEvidenceChanged();
        }
    }

    private static AccessDeniedException documentEvidenceChanged() {
        return new AccessDeniedException(409,"REQUIREMENTS_DOCUMENT_EVIDENCE_CHANGED");
    }

    /** Repeatable JDBC snapshot; ontology access is pinned to the captured immutable revision. No writes. */
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ,propagation=Propagation.REQUIRES_NEW)
    public RequirementsCapture capture(String solutionId, List<String> questionIds, Actor actor) {
        return captureInternal(solutionId,questionIds,actor);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ,propagation=Propagation.REQUIRES_NEW)
    public RequirementsCapture captureForProject(String projectId, List<String> questionIds, Actor actor) {
        access.requireMember(projectId,actor);
        return captureInternal(solutionId(projectId),questionIds,actor);
    }

    /** Internal delivery capture: never suspend the caller's SQL snapshot. */
    @Transactional(propagation=Propagation.MANDATORY)
    public RequirementsCapture captureInCurrentSnapshot(String solutionId, List<String> questionIds, Actor actor) {
        requireSnapshot();
        return captureInternal(solutionId,questionIds,actor);
    }

    /** Work-package source authorization loads metadata only; definition hashing is unchanged. */
    @Transactional(propagation=Propagation.MANDATORY)
    public RequirementsCapture captureForWorkPackageInCurrentSnapshot(String solutionId,List<String> questionIds,Actor actor) {
        requireSnapshot();
        return captureInternal(solutionId,questionIds,actor,SourceReadProfile.WORK_PACKAGE_METADATA);
    }

    private void requireSnapshot() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new AccessDeniedException(409,"SNAPSHOT_TRANSACTION_REQUIRED");
        Integer isolation=org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (isolation==null || (isolation!=java.sql.Connection.TRANSACTION_REPEATABLE_READ && isolation!=java.sql.Connection.TRANSACTION_SERIALIZABLE))
            throw new AccessDeniedException(409,"SNAPSHOT_ISOLATION_REQUIRED");
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            if (!org.springframework.jdbc.datasource.DataSourceUtils.isConnectionTransactional(org.springframework.jdbc.datasource.DataSourceUtils.getTargetConnection(connection),jdbc.getDataSource()))
                throw new AccessDeniedException(409,"SNAPSHOT_TRANSACTION_REQUIRED");
            if (connection.getTransactionIsolation()!=isolation)
                throw new AccessDeniedException(409,"SNAPSHOT_ISOLATION_REQUIRED");
            return null;
        });
    }

    private enum SourceReadProfile { LEGACY, WORK_PACKAGE_METADATA }
    private RequirementsCapture captureInternal(String solutionId,List<String> requestedIds,Actor actor) {
        return captureInternal(solutionId,requestedIds,actor,SourceReadProfile.LEGACY);
    }

    private RequirementsCapture captureInternal(String solutionId,List<String> requestedIds,Actor actor,SourceReadProfile profile) {
        Map<String,Object> solution=one("SELECT ontology_project_id,requirements_revision,business_goal,target_users,acceptance_targets_json FROM solutions WHERE id=?",solutionId);
        if(solution==null)throw new AccessDeniedException(404,"Solution not found");
        String projectId=str(solution,"ontology_project_id"); access.requireMember(projectId,actor);
        List<AcceptanceTarget> targets=readTargets(str(solution,"acceptance_targets_json"));
        List<CapabilityQuestion> questions=jdbc.query("SELECT * FROM capability_questions WHERE solution_id=? ORDER BY sort_order,id",(rs,n)->new CapabilityQuestion(
            rs.getString("id"),solutionId,rs.getString("question"),rs.getString("acceptance_criteria"),rs.getString("status"),rs.getInt("sort_order"),
            rs.getObject("created_at",OffsetDateTime.class).toInstant(),readTrace(rs.getString("traceability_json"))),solutionId);
        List<String> allIds=questions.stream().map(CapabilityQuestion::id).toList();
        List<String> selected=requestedIds==null?allIds:strings(requestedIds,1000);
        if(!allIds.containsAll(selected))throw invalid("Question selection is outside this solution");
        String ontologyRevision=jdbc.queryForObject("SELECT current_revision FROM projects WHERE id=?",String.class,projectId);
        Map<String,List<EntityCoverage>> coverage=new TreeMap<>();
        jdbc.query("SELECT question_id,entity_iri,coverage_kind,rationale FROM capability_question_entity_bindings WHERE project_id=?",rs->{
            while(rs.next())coverage.computeIfAbsent(rs.getString(1),unused->new ArrayList<>()).add(new EntityCoverage(rs.getString(2),rs.getString(3),rs.getString(4)));return null;
        },projectId);
        List<Map<String,Object>> definitions=new ArrayList<>();
        for(CapabilityQuestion q:questions) definitions.add(Map.of("id",q.id(),"question",q.question(),"acceptanceCriteria",q.acceptanceCriteria(),
            "status",q.status(),"traceability",q.traceability(),"entityCoverage",coverage.getOrDefault(q.id(),List.of())));
        String requirementsSha=hash(Map.of("businessGoal",str(solution,"business_goal"),"targetUsers",str(solution,"target_users"),"acceptanceTargets",targets,"questions",definitions));
        List<QuestionRequirements> views=new ArrayList<>(); List<SourceReference> sources=new ArrayList<>();
        var ontology=projects.getRevision(projectId,ontologyRevision).ontology();
        for(CapabilityQuestion q:questions) {
            if(!selected.contains(q.id()))continue;
            List<RequirementsGap> gaps=new ArrayList<>();
            List<EntityCoverage> entities=List.copyOf(coverage.getOrDefault(q.id(),List.of()));
            if(entities.isEmpty())gap(gaps,"MODEL_UNCONFIRMED","entityCoverage");
            else if(entities.stream().anyMatch(e->!ontology.containsResource(ontology.createResource(e.entityIri())))) gap(gaps,"MODEL_UNAVAILABLE","entityCoverage");
            QuestionTraceability trace=q.traceability();
            if(trace.dataRequirements().isEmpty())gap(gaps,"DATA_UNLINKED","dataRequirements");
            for(DataRequirement need:trace.dataRequirements())if(Boolean.TRUE.equals(need.required())&&need.resourceRefs().isEmpty()&&need.documentRefs().isEmpty())gap(gaps,"DATA_UNLINKED","dataRequirements."+need.key());
            List<SourceReference> refs=resolve(solutionId,projectId,trace,actor,profile);sources.addAll(refs);
            for(SourceReference ref:refs)if(!"AVAILABLE".equals(ref.status()))gap(gaps,"UNAVAILABLE".equals(ref.status())?"REFERENCE_UNAVAILABLE":"REFERENCE_NOT_READY",ref.kind()+":"+ref.id());
            if(trace.applicationTargets().isEmpty())gap(gaps,"APPLICATION_UNLINKED","applicationTargets");
            if(trace.capabilityTestIds().isEmpty()&&trace.semanticCaseRefs().isEmpty())gap(gaps,"CASE_UNLINKED","acceptance");
            views.add(new QuestionRequirements(q,entities,List.copyOf(gaps),"SATISFIED".equals(q.status())?"UNVERIFIED":"NOT_RECORDED"));
        }
        sources=sources.stream().distinct().toList();
        Map<String,String> dimensions=new TreeMap<>();
        dimensions.put("ontology",ontologyRevision==null?"UNKNOWN":ontologyRevision);
        dimensions.put("materials",sources.stream().anyMatch(r->Set.of("DISCOVERY","DOCUMENT").contains(r.kind()))?"CAPTURED_REFERENCES_ONLY":"UNKNOWN");
        dimensions.put("runtimeData","UNKNOWN"); dimensions.put("authorization","UNKNOWN"); dimensions.put("provider","UNKNOWN");
        String snapshotSha=hash(Map.of("requirementsRevision",solution.get("requirements_revision"),"requirementsSha256",requirementsSha,"questionIds",selected,"ontologyRevision",Objects.toString(ontologyRevision,"UNKNOWN"),"sources",sources,"dimensions",dimensions));
        return new RequirementsCapture(solutionId,projectId,((Number)solution.get("requirements_revision")).longValue(),requirementsSha,snapshotSha,List.copyOf(selected),ontologyRevision,
            targets,List.copyOf(views),List.copyOf(sources),Collections.unmodifiableMap(dimensions),
            views.stream().anyMatch(v->"UNVERIFIED".equals(v.evidenceStatus()))?"UNVERIFIED":"NOT_RECORDED",Instant.now());
    }

    private List<SourceReference> resolve(String solutionId,String projectId,QuestionTraceability trace,Actor actor) {
        return resolve(solutionId,projectId,trace,actor,SourceReadProfile.LEGACY);
    }
    private List<SourceReference> resolve(String solutionId,String projectId,QuestionTraceability trace,Actor actor,SourceReadProfile profile) {
        List<SourceReference> refs=new ArrayList<>();
        for(DataRequirement need:trace.dataRequirements()) {
            Set<String> resourceIds=new HashSet<>();
            for(ResourceReference ref:need.resourceRefs()) {
                Map<String,Object> row=one("SELECT r.data_source_id,d.source_fingerprint FROM solution_resources r JOIN resource_discoveries d ON d.resource_id=r.id AND d.solution_id=r.solution_id WHERE r.id=? AND r.solution_id=? AND d.id=?",ref.resourceId(),solutionId,ref.discoveryId());
                boolean allowed=row!=null&&sourceAllowed(row,actor,profile);
                if(allowed)resourceIds.add(ref.resourceId());
                refs.add(reference("DISCOVERY",ref.discoveryId(),allowed?"AVAILABLE":"UNAVAILABLE",allowed?Map.of("resourceId",ref.resourceId(),"sourceFingerprint",known(row,"source_fingerprint")):Map.of()));
            }
            for(DocumentReference ref:need.documentRefs()) {
                Map<String,Object> row=one("SELECT data_source_id,content_sha256,parser_version,status FROM document_assets WHERE id=? AND project_id=?",ref.documentId(),projectId);
                boolean allowed=row!=null&&sourceAllowed(row,actor,profile)&&!"ARCHIVED".equals(str(row,"status"));
                refs.add(reference("DOCUMENT",ref.documentId(),!allowed?"UNAVAILABLE":"PARSED".equals(str(row,"status"))?"AVAILABLE":"NOT_READY",
                    allowed?Map.of("contentSha256",known(row,"content_sha256"),"parserVersion",known(row,"parser_version")):Map.of()));
                if(ref.parseRunId()!=null) {
                    Map<String,Object> parse=allowed?one("SELECT parser_version,status FROM document_parse_runs WHERE id=? AND document_id=?",ref.parseRunId(),ref.documentId()):null;
                    refs.add(reference("PARSE",ref.parseRunId(),parse==null?"UNAVAILABLE":"COMPLETED".equals(str(parse,"status"))?"AVAILABLE":"NOT_READY",parse==null?Map.of():Map.of("parserVersion",known(parse,"parser_version"))));
                }
                for(String block:ref.blockIds()) {
                    Map<String,Object> rowBlock=allowed?one("SELECT text_sha256 FROM document_blocks WHERE id=? AND document_id=? AND parse_run_id=?",block,ref.documentId(),ref.parseRunId()):null;
                    refs.add(reference("BLOCK",block,rowBlock==null?"UNAVAILABLE":"AVAILABLE",rowBlock==null?Map.of():Map.of("textSha256",known(rowBlock,"text_sha256"))));
                }
            }
            for(String mapping:need.mappingRevisionIds()) {
                Map<String,Object> row=one("SELECT resource_id,mapping_fingerprint,ontology_revision FROM semantic_mapping_revisions WHERE id=? AND solution_id=?",mapping,solutionId);
                boolean allowed=row!=null&&resourceIds.contains(str(row,"resource_id"));
                refs.add(reference("MAPPING",mapping,allowed?"AVAILABLE":"UNAVAILABLE",allowed?Map.of("mappingFingerprint",known(row,"mapping_fingerprint"),"ontologyRevision",known(row,"ontology_revision")):Map.of()));
            }
        }
        for(ApplicationTarget target:trace.applicationTargets()) {
            refs.add(reference("APPLICATION",target.applicationVersionId(),"UNAVAILABLE",Map.of()));
            if(target.scenarioBindingId()!=null) {
                refs.add(reference("SCENARIO_BINDING",target.scenarioBindingId(),"UNAVAILABLE",Map.of()));
            }
        }
        for(String test:trace.capabilityTestIds()) {
            Map<String,Object> row=one("SELECT t.test_mode,t.input_text,t.expected_output,t.tool_name,t.tool_arguments_json,t.assertions_json,r.data_source_id FROM capability_tests t JOIN solution_resources r ON r.id=t.resource_id WHERE t.id=? AND t.solution_id=? AND r.solution_id=?",test,solutionId,solutionId);
            boolean allowed=row!=null&&sourceAllowed(row,actor,profile);
            if(allowed)row.remove("data_source_id");
            refs.add(reference("CAPABILITY_TEST",test,allowed?"AVAILABLE":"UNAVAILABLE",allowed?Map.of("definitionSha256",hash(row)):Map.of()));
        }
        for(SemanticCaseReference ref:trace.semanticCaseRefs()) {
            refs.add(reference("SEMANTIC_CASE",ref.caseId(),"UNAVAILABLE",Map.of()));
        }
        return List.copyOf(refs);
    }

    private boolean sourceAllowed(Map<String,Object> row,Actor actor,SourceReadProfile profile) {
        String source=str(row,"data_source_id"); if(source.isEmpty())return true;
        try { return !"ARCHIVED".equals(profile==SourceReadProfile.LEGACY?dataSources.get(source,actor).status():dataSources.memberMetadataInCurrentSnapshot(source,actor).status()); }
        catch(AccessDeniedException e) { if(e.status()==403||e.status()==404)return false;throw e; }
    }
    private SourceReference reference(String kind,String id,String status,Map<String,Object> version) {
        return new SourceReference(kind,id,status,version.isEmpty()?Map.of("fingerprint","UNKNOWN"):Map.copyOf(version));
    }
    private Map<String,Object> one(String sql,Object... args) { var rows=jdbc.queryForList(sql,args);return rows.isEmpty()?null:rows.getFirst(); }
    private static String str(Map<String,Object> row,String key) { return Objects.toString(row.get(key),""); }
    private static String known(Map<String,Object> row,String key) { String value=str(row,key);return value.isBlank()?"UNKNOWN":value; }
    private static void gap(List<RequirementsGap> gaps,String code,String path) { gaps.add(new RequirementsGap(code,path,code)); }
    private static void key(String value,Set<String> keys) { if(value==null||!KEY.matcher(value).matches()||!keys.add(value))throw invalid("Invalid or duplicate requirement key"); }
    private static void id(String value) { text(value,110); }
    private static void text(String value,int max) { if(value==null||value.isBlank()||value.length()>max||!value.equals(value.trim()))throw invalid("Invalid requirement text or reference"); }
    private static <T> List<T> list(List<T> value,int max) { if(value==null)return List.of();limited(value,max);if(value.stream().anyMatch(Objects::isNull))throw invalid("Null requirement reference");return List.copyOf(value); }
    private static void limited(List<?> values,int max) { if(values==null||values.size()>max)throw invalid("Requirement collection exceeds limit"); }
    private static <T> List<T> unique(List<T> values) { if(new HashSet<>(values).size()!=values.size())throw invalid("Duplicate requirement reference");return List.copyOf(values); }
    private static List<String> strings(List<String> values,int max) { List<String> result=list(values,max);result.forEach(SolutionRequirementsService::id);return unique(result); }
    private void array(ObjectNode node,String field) { if(!node.has(field))node.putArray(field);if(!node.path(field).isArray())throw invalid(field+" must be an array"); }
    private JsonNode tree(String stored) { try { return json.readTree(stored); } catch(Exception e) { throw new IllegalStateException("Invalid stored requirements",e); } }
    private <T> T read(JsonNode node,TypeReference<T> type) { try { return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(node); } catch(Exception e) { throw invalid("Invalid requirements structure"); } }

    private String hash(Object value) {
        try { byte[] bytes=json.writeValueAsBytes(canonical(json.valueToTree(value)));return "sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    private JsonNode canonical(JsonNode node) {
        if(node.isObject()) { ObjectNode out=json.createObjectNode();var keys=new TreeSet<String>();node.fieldNames().forEachRemaining(keys::add);keys.forEach(k->out.set(k,canonical(node.get(k))));return out; }
        if(node.isArray()) { ArrayNode out=json.createArrayNode();List<JsonNode> values=new ArrayList<>();node.forEach(n->values.add(canonical(n)));values.sort(Comparator.comparing(JsonNode::toString));values.forEach(out::add);return out; }
        if(node.isNumber())return DecimalNode.valueOf(node.decimalValue().stripTrailingZeros());
        return node;
    }
    private static AccessDeniedException invalid(String message) { return new AccessDeniedException(422,message); }
}
