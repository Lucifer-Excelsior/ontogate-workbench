// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.materialization;

import static io.ontogate.ontology.materialization.GraphStoreModels.*;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import jakarta.annotation.PreDestroy;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.riot.RDFDataMgr;
import org.apache.jena.riot.RDFFormat;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;
import io.ontogate.ontology.solution.ConnectorSecretResolver;

@Service
public class GraphStoreService {
    private static final Set<String> STORE_KINDS = Set.of("LOCAL", "SPARQL_GSP");
    private static final Set<String> AUTH_TYPES = Set.of("NONE", "BEARER", "BASIC", "API_KEY");

    private final JdbcTemplate jdbc;
    private final ProjectAccessService access;
    private final ConnectorSecretResolver secrets;
    private final AuditService audit;
    private final TransactionTemplate txTemplate;
    private final boolean allowPrivateNetwork;
    private final String deploymentMode;
    private final java.util.concurrent.ExecutorService httpExecutor;
    private final HttpClient http;

    @org.springframework.beans.factory.annotation.Autowired
    public GraphStoreService(JdbcTemplate jdbc, ProjectAccessService access, ConnectorSecretResolver secrets, AuditService audit,
        PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.connectors.allow-private-network:false}") boolean allowPrivateNetwork,
        @Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode) {
        this.jdbc=jdbc; this.access=access; this.secrets=secrets; this.audit=audit;
        this.txTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.allowPrivateNetwork=allowPrivateNetwork; this.deploymentMode=deploymentMode;
        this.httpExecutor = allowPrivateNetwork ? null : io.ontogate.ontology.connector.NetworkAddressGuard.newPublicOnlyHttpExecutor("graph-store-http");
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER);
        if (this.httpExecutor != null) builder.executor(this.httpExecutor);
        this.http = builder.build();
    }

    public GraphStoreService(JdbcTemplate jdbc, ProjectAccessService access, ConnectorSecretResolver secrets, AuditService audit,
        boolean allowPrivateNetwork, String deploymentMode) {
        this(jdbc, access, secrets, audit, null, allowPrivateNetwork, deploymentMode);
    }

    public GraphStoreService(JdbcTemplate jdbc, ProjectAccessService access, ConnectorSecretResolver secrets, AuditService audit,
        boolean allowPrivateNetwork) {
        this(jdbc, access, secrets, audit, null, allowPrivateNetwork, "LOCAL");
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        return txTemplate == null ? action.get() : txTemplate.execute(status -> action.get());
    }

    @PreDestroy
    void closeHttpClient() {
        http.close();
        if (httpExecutor != null) httpExecutor.shutdownNow();
    }

    public GraphStoreConfiguration configure(String projectId, String storeKind, String endpoint, String graphIri, String authType,
        String username, String credentialAlias, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.OWNER);
        String kind=allowed(storeKind,STORE_KINDS,"graph store kind");
        String auth=allowed(authType,AUTH_TYPES,"authentication type");
        String normalizedEndpoint=blank(endpoint); String graph=blank(graphIri); String requestedAlias=blank(credentialAlias);
        if ("SPARQL_GSP".equals(kind)) {
            absolute(graph,"Named graph IRI");
            URI endpointUri;
            try {
                endpointUri = URI.create(required(normalizedEndpoint, "Graph Store endpoint"));
            } catch (IllegalArgumentException error) {
                throw invalid("Graph Store endpoint is not a valid URI");
            }
            if (endpointUri.getRawFragment() != null) {
                throw invalid("Graph Store endpoint must not contain a URI fragment");
            }
            if (hasGraphQueryParam(endpointUri.getRawQuery())) {
                throw invalid("Graph Store endpoint must not include a pre-existing graph query parameter");
            }
            validateRemote(endpointUri, !"NONE".equals(auth));
            if (!"NONE".equals(auth) && requestedAlias == null) {
                throw invalid("Credential alias is required for authenticated graph stores");
            }
        } else { normalizedEndpoint=null; graph=null; auth="NONE"; requestedAlias=null; }
        final String finalEndpoint = normalizedEndpoint;
        final String finalGraph = graph;
        final String finalAuth = auth;
        final String finalRequestedAlias = requestedAlias;
        return inTx(() -> {
            jdbc.queryForList("SELECT id FROM projects WHERE id=? FOR UPDATE", String.class, projectId);
            access.requireRole(projectId, actor, ProjectRole.OWNER);
            String alias = "SPARQL_GSP".equals(kind) && !"NONE".equals(finalAuth)
                ? io.ontogate.ontology.connector.CredentialAliasPolicy.requireAuthorized(jdbc, finalRequestedAlias, actor, deploymentMode)
                : null;
            Instant now=Instant.now();
            boolean exists=Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM materialization_graph_stores WHERE project_id=?)",Boolean.class,projectId));
            if(exists) jdbc.update("UPDATE materialization_graph_stores SET store_kind=?,endpoint=?,graph_iri=?,auth_type=?,username=?,credential_alias=?,status='ACTIVE',updated_by=?,updated_at=? WHERE project_id=?",
                kind,finalEndpoint,finalGraph,finalAuth,blank(username),alias,actor.id(),offset(now),projectId);
            else jdbc.update("INSERT INTO materialization_graph_stores (project_id,store_kind,endpoint,graph_iri,auth_type,username,credential_alias,status,created_by,created_at,updated_by,updated_at) VALUES (?,?,?,?,?,?,?,'ACTIVE',?,?,?,?)",
                projectId,kind,finalEndpoint,finalGraph,finalAuth,blank(username),alias,actor.id(),offset(now),actor.id(),offset(now));
            audit.record(projectId,"materialization.graph-store.configured",actor.id(),projectId,null,"Configured graph store adapter "+kind+"; secret values were not persisted");
            return configuration(projectId,actor);
        });
    }

    public GraphStoreConfiguration configuration(String projectId,Actor actor){
        access.requireMember(projectId,actor);
        GraphStoreConfiguration cfg=requiredConfiguration(projectId,actor);
        return canInspectCredentials(projectId,actor)?cfg:redact(cfg);
    }
    public GraphStoreStatus status(String projectId,Actor actor){
        access.requireMember(projectId,actor);
        List<GraphStoreConfiguration> found=jdbc.query(configSelect()+" WHERE project_id=?",(rs,row)->mapConfiguration(rs,row,actor),projectId);
        if(found.isEmpty())return null;
        GraphStoreConfiguration cfg=canInspectCredentials(projectId,actor)?found.getFirst():redact(found.getFirst());
        return new GraphStoreStatus(cfg,syncs(projectId,actor));
    }
    public List<GraphStoreSync> syncs(String projectId,Actor actor){access.requireMember(projectId,actor);return jdbc.query(syncSelect()+" WHERE project_id=? ORDER BY executed_at DESC,id LIMIT 20",this::mapSync,projectId);}

    public GraphStoreSync synchronize(String runId,Actor actor){
        RunReference run=run(runId); access.requireRole(run.projectId(),actor,ProjectRole.OPERATOR); return synchronize(run,requiredConfiguration(run.projectId(),actor),actor,true);
    }

    public GraphStoreSync synchronizeIfConfigured(String runId,Actor actor){
        RunReference run=run(runId); List<GraphStoreConfiguration> found=jdbc.query(configSelect()+" WHERE project_id=?",(rs,row)->mapConfiguration(rs,row,actor),run.projectId());
        if(found.isEmpty()||!"ACTIVE".equals(found.getFirst().status()))return null;
        return synchronize(run,found.getFirst(),actor,false);
    }

    private boolean canInspectCredentials(String projectId, Actor actor) {
        Set<ProjectRole> roles = access.roles(projectId, actor.id());
        return roles.contains(ProjectRole.OWNER);
    }

    private static GraphStoreConfiguration redact(GraphStoreConfiguration c) {
        return new GraphStoreConfiguration(
            c.projectId(), c.storeKind(), c.endpoint(), c.graphIri(), c.authType(),
            null, null, false, c.status(), c.lastSyncedRunId(), c.lastSyncStatus(),
            c.lastSyncAt(), c.createdBy(), c.createdAt(), c.updatedBy(), c.updatedAt()
        );
    }

    private GraphStoreSync synchronize(RunReference run,GraphStoreConfiguration configuration,Actor actor,boolean requireOperatorUnderLock){
        long started=System.nanoTime(); Instant now=Instant.now();
        Model model=activeModel(run.projectId(), run.ontologyRevision()); ByteArrayOutputStream output=new ByteArrayOutputStream(); RDFDataMgr.write(output,model,RDFFormat.TURTLE_PRETTY);
        byte[] payload=output.toByteArray(); String sha=fingerprint(payload); String status="SUCCEEDED"; Integer httpStatus=null; String category=null; String error="";
        if("SPARQL_GSP".equals(configuration.storeKind())){
            try{
                URI endpoint = buildGspTargetUri(URI.create(configuration.endpoint()), configuration.graphIri());
                validateRemote(endpoint, !"NONE".equals(configuration.authType()));
                HttpRequest.Builder request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(30)).header("Content-Type","text/turtle; charset=utf-8").PUT(HttpRequest.BodyPublishers.ofByteArray(payload));
                authenticate(request,configuration,actor);
                HttpResponse<java.io.InputStream> response;
                try (var ignored = io.ontogate.ontology.connector.NetworkAddressGuard.enterPublicOnlyScope(!allowPrivateNetwork)) {
                    response=http.send(request.build(),HttpResponse.BodyHandlers.ofInputStream());
                }
                httpStatus=response.statusCode();
                try(java.io.InputStream in=response.body()){in.readNBytes(65_536);}
                if(httpStatus<200||httpStatus>=300){status="FAILED";category=httpStatus>=500?"REMOTE_RETRYABLE":"REMOTE_REJECTED";error="Graph Store endpoint returned HTTP "+httpStatus;}
            }catch(InterruptedException exception){Thread.currentThread().interrupt();status="FAILED";category="INTERRUPTED";error="Graph Store synchronization was interrupted";}
            catch(Exception exception){status="FAILED";category="NETWORK_RETRYABLE";error=safe(exception);}
        }
        String id="urn:graph-store-sync:"+UUID.randomUUID(); long duration=Math.max(1,(System.nanoTime()-started)/1_000_000);
        final String finalStatus = status;
        final Integer finalHttpStatus = httpStatus;
        final String finalCategory = category;
        final String finalError = error;
        return inTx(() -> {
            if (requireOperatorUnderLock) {
                jdbc.queryForList("SELECT id FROM projects WHERE id=? FOR UPDATE", String.class, run.projectId());
                access.requireRole(run.projectId(), actor, ProjectRole.OPERATOR);
            }
            jdbc.update("INSERT INTO materialization_graph_store_syncs (id,project_id,run_id,store_kind,graph_iri,payload_sha256,statement_count,status,http_status,error_category,error_summary,duration_ms,executed_by,executed_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id,run.projectId(),run.id(),configuration.storeKind(),configuration.graphIri(),sha,(int)model.size(),finalStatus,finalHttpStatus,finalCategory,finalError,duration,actor.id(),offset(now));
            jdbc.update("UPDATE materialization_graph_stores SET last_synced_run_id=?,last_sync_status=?,last_sync_at=?,updated_at=? WHERE project_id=?",
                run.id(),finalStatus,offset(now),offset(now),run.projectId());
            audit.record(run.projectId(),"materialization.graph-store.sync."+finalStatus.toLowerCase(Locale.ROOT),actor.id(),id,null,
                "Graph store sync "+finalStatus.toLowerCase(Locale.ROOT)+" statements="+model.size()+", payload="+sha);
            return jdbc.query(syncSelect()+" WHERE id=?",this::mapSync,id).getFirst();
        });
    }

    private Model activeModel(String projectId, String ontologyRevision){
        Model model=ModelFactory.createDefaultModel();
        jdbc.query("SELECT s.subject_iri,s.predicate_iri,s.object_value,s.object_kind,s.datatype_iri,s.language FROM materialized_statements s JOIN materialization_runs r ON r.id=s.run_id WHERE s.project_id=? AND s.active=TRUE AND r.ontology_revision=?",
            rs->{String subject=rs.getString("subject_iri"),predicate=rs.getString("predicate_iri"),value=rs.getString("object_value");RDFNode object;
                if("IRI".equals(rs.getString("object_kind")))object=model.createResource(value);
                else if(rs.getString("language")!=null)object=model.createLiteral(value,rs.getString("language"));
                else if(rs.getString("datatype_iri")!=null)object=model.createTypedLiteral(value,TypeMapper.getInstance().getSafeTypeByName(rs.getString("datatype_iri")));
                else object=model.createLiteral(value);
                model.add(model.createResource(subject),model.createProperty(predicate),object);},projectId,ontologyRevision);
        return model;
    }

    private void authenticate(HttpRequest.Builder request,GraphStoreConfiguration configuration,Actor actor){if("NONE".equals(configuration.authType()))return;String secret=secrets.resolve(actor.tenantId(),actor.organizationId(),configuration.credentialAlias());switch(configuration.authType()){case"BEARER"->request.header("Authorization","Bearer "+secret);case"BASIC"->request.header("Authorization","Basic "+Base64.getEncoder().encodeToString((text(configuration.username())+":"+secret).getBytes(StandardCharsets.UTF_8)));case"API_KEY"->request.header("X-API-Key",secret);default->throw invalid("Unsupported graph store authentication type");}}
    private GraphStoreConfiguration requiredConfiguration(String projectId,Actor actor){return jdbc.query(configSelect()+" WHERE project_id=?",(rs,row)->mapConfiguration(rs,row,actor),projectId).stream().findFirst().orElseThrow(()->new AccessDeniedException(404,"Graph store configuration not found"));}
    private RunReference run(String id){return jdbc.query("SELECT id,project_id,ontology_revision FROM materialization_runs WHERE id=?",(rs,n)->new RunReference(rs.getString("id"),rs.getString("project_id"),rs.getString("ontology_revision")),id).stream().findFirst().orElseThrow(()->new AccessDeniedException(404,"Materialization run not found"));}
    private GraphStoreConfiguration mapConfiguration(ResultSet rs,int row,Actor actor)throws SQLException{String alias=rs.getString("credential_alias");return new GraphStoreConfiguration(rs.getString("project_id"),rs.getString("store_kind"),rs.getString("endpoint"),rs.getString("graph_iri"),rs.getString("auth_type"),rs.getString("username"),alias,alias!=null&&secrets.isConfigured(actor.tenantId(),actor.organizationId(),alias),rs.getString("status"),rs.getString("last_synced_run_id"),rs.getString("last_sync_status"),instant(rs,"last_sync_at"),rs.getString("created_by"),instant(rs,"created_at"),rs.getString("updated_by"),instant(rs,"updated_at"));}
    private GraphStoreSync mapSync(ResultSet rs,int row)throws SQLException{return new GraphStoreSync(rs.getString("id"),rs.getString("project_id"),rs.getString("run_id"),rs.getString("store_kind"),rs.getString("graph_iri"),rs.getString("payload_sha256"),rs.getInt("statement_count"),rs.getString("status"),(Integer)rs.getObject("http_status"),rs.getString("error_category"),rs.getString("error_summary"),rs.getLong("duration_ms"),rs.getString("executed_by"),instant(rs,"executed_at"));}
    private static String configSelect(){return"SELECT project_id,store_kind,endpoint,graph_iri,auth_type,username,credential_alias,status,last_synced_run_id,last_sync_status,last_sync_at,created_by,created_at,updated_by,updated_at FROM materialization_graph_stores";}
    private static String syncSelect(){return"SELECT id,project_id,run_id,store_kind,graph_iri,payload_sha256,statement_count,status,http_status,error_category,error_summary,duration_ms,executed_by,executed_at FROM materialization_graph_store_syncs";}
    private static String fingerprint(byte[] value){try{return"sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));}catch(Exception e){throw new IllegalStateException(e);}}
    private static boolean hasGraphQueryParam(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return false;
        if (rawQuery.indexOf('\r') >= 0 || rawQuery.indexOf('\n') >= 0 || rawQuery.indexOf('\0') >= 0) {
            throw invalid("Graph store endpoint query string contains illegal control characters");
        }
        for (String pair : rawQuery.split("[&;]")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String rawVal = eq >= 0 ? pair.substring(eq + 1) : "";
            String decodedKey = decodeQueryComponent(rawKey);
            String decodedVal = decodeQueryComponent(rawVal);
            if (hasSmuggledQueryChars(decodedKey) || hasSmuggledQueryChars(decodedVal)) {
                throw invalid("Graph store endpoint must not use double percent-encoding, control characters, or smuggled delimiters in query parameters");
            }
            String normalizedKey = decodedKey.trim();
            if ("graph".equalsIgnoreCase(normalizedKey) || "default".equalsIgnoreCase(normalizedKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSmuggledQueryChars(String decoded) {
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c == '%' || c == '&' || c == ';' || c == '=' || c == '\r' || c == '\n' || c == '\0') {
                return true;
            }
        }
        return false;
    }

    private static String decodeQueryComponent(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '%') {
                if (i + 2 >= raw.length()
                    || Character.digit(raw.charAt(i + 1), 16) < 0
                    || Character.digit(raw.charAt(i + 2), 16) < 0) {
                    throw invalid("Graph store endpoint contains malformed percent-encoding in query string");
                }
                i += 2;
            }
        }
        try {
            return URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw invalid("Graph store endpoint contains malformed percent-encoding in query string");
        }
    }

    private static URI buildGspTargetUri(URI base, String graphIri) {
        if (base.getRawFragment() != null) {
            throw invalid("Graph Store endpoint must not contain a URI fragment");
        }
        String existingQuery = base.getRawQuery();
        if (hasGraphQueryParam(existingQuery)) {
            throw invalid("Graph Store endpoint must not include a pre-existing graph query parameter");
        }
        String graphParam = "graph=" + URLEncoder.encode(graphIri, StandardCharsets.UTF_8);
        String combinedQuery = (existingQuery == null || existingQuery.isBlank())
            ? graphParam
            : existingQuery + "&" + graphParam;
        String baseWithoutQueryOrFragment = base.toString();
        int hashIdx = baseWithoutQueryOrFragment.indexOf('#');
        if (hashIdx >= 0) baseWithoutQueryOrFragment = baseWithoutQueryOrFragment.substring(0, hashIdx);
        int qIdx = baseWithoutQueryOrFragment.indexOf('?');
        if (qIdx >= 0) baseWithoutQueryOrFragment = baseWithoutQueryOrFragment.substring(0, qIdx);
        return URI.create(baseWithoutQueryOrFragment + "?" + combinedQuery);
    }

    private void validateRemote(URI uri, boolean hasCredentials){
        boolean strictHttps = hasCredentials && ("PRODUCTION".equalsIgnoreCase(deploymentMode) || !allowPrivateNetwork);
        io.ontogate.ontology.connector.NetworkAddressGuard.verifyHttpUri(uri,allowPrivateNetwork,strictHttps,"Graph Store endpoint");
    }
    private static String allowed(String value,Set<String> values,String label){String normalized=text(value).toUpperCase(Locale.ROOT);if(!values.contains(normalized))throw invalid("Unsupported "+label+": "+value);return normalized;}
    private static String required(String value,String label){if(text(value).isBlank())throw invalid(label+" is required");return text(value);}
    private static void absolute(String value,String label){try{URI uri=URI.create(required(value,label));if(!uri.isAbsolute())throw invalid(label+" must be absolute");}catch(IllegalArgumentException e){throw invalid(label+" must be an absolute IRI");}}
    private static String text(String value){return value==null?"":value.trim();}private static String blank(String value){return text(value).isBlank()?null:text(value);}
    private static AccessDeniedException invalid(String value){return new AccessDeniedException(422,value);}private static OffsetDateTime offset(Instant value){return value.atOffset(ZoneOffset.UTC);}private static Instant instant(ResultSet rs,String column)throws SQLException{OffsetDateTime value=rs.getObject(column,OffsetDateTime.class);return value==null?null:value.toInstant();}
    private static String safe(Throwable error){String value=error.getMessage()==null?error.getClass().getSimpleName():error.getMessage();return value.replaceAll("(?i)(password|token|secret|authorization)\\s*[:=]\\s*[^,;\\s]+","$1=[REDACTED]");}
    private record RunReference(String id,String projectId,String ontologyRevision){}
}
