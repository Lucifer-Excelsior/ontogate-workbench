// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.document;

import static io.ontogate.ontology.document.DocumentModels.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.security.AccessDeniedException;
import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ProjectAccessService;
import io.ontogate.ontology.security.ProjectRole;

@Service
public class DocumentEvidenceService {
    private static final Logger LOG = LoggerFactory.getLogger(DocumentEvidenceService.class);
    private static final Set<String> EXTENSIONS = Set.of("pdf", "docx", "html", "htm", "md", "markdown", "txt");
    private static final String ASSET_METADATA = """
        id,project_id,data_source_id,file_name,title,media_type,file_extension,byte_size,
        content_sha256,language,status,parser_name,parser_version,parse_error,warning_json,
        page_count,block_count,created_by,created_at,updated_at
        """.strip();
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectAccessService access;
    private final AuditService audit;
    private final DocumentParserService parser;
    private final TransactionTemplate parseWrites;
    private final long maximumBytes;

    public DocumentEvidenceService(
        JdbcTemplate jdbc,
        ObjectMapper json,
        ProjectAccessService access,
        AuditService audit,
        DocumentParserService parser,
        PlatformTransactionManager transactionManager,
        @Value("${ontology.platform.documents.maximum-bytes:20971520}") long maximumBytes
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.access = access;
        this.audit = audit;
        this.parser = parser;
        this.parseWrites = new TransactionTemplate(transactionManager);
        this.parseWrites.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.parseWrites.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.maximumBytes = maximumBytes;
    }

    public List<DocumentAsset> list(String projectId, String query, String status, Actor actor) {
        access.requireMember(projectId, actor);
        String needle = text(query).toLowerCase(Locale.ROOT);
        String state = text(status).toUpperCase(Locale.ROOT);
        return jdbc.query("SELECT " + ASSET_METADATA + " FROM document_assets WHERE project_id=? ORDER BY updated_at DESC",
            this::mapAsset, projectId)
            .stream()
            .filter(item -> needle.isBlank() || (item.title() + " " + item.fileName()).toLowerCase(Locale.ROOT).contains(needle))
            .filter(item -> state.isBlank() || item.status().equals(state))
            .toList();
    }

    public DocumentDetail detail(String documentId, Actor actor) {
        var scope = parseAccess(documentId, false);
        access.requireMember(scope.projectId(), actor);
        DocumentAsset asset = asset(documentId, scope.projectId());
        List<ParseRun> runs = jdbc.query(
            """
            SELECT r.* FROM document_parse_runs r JOIN document_assets a ON a.id=r.document_id
            WHERE r.document_id=? AND a.project_id=? ORDER BY r.attempt DESC
            """,
            this::mapRun,
            documentId, scope.projectId()
        );
        List<DocumentBlock> blocks = jdbc.query(
            """
            SELECT b.* FROM document_blocks b JOIN document_assets a ON a.id=b.document_id
            WHERE b.document_id=? AND a.project_id=? ORDER BY b.ordinal
            """,
            this::mapBlock,
            documentId, scope.projectId()
        );
        return new DocumentDetail(asset, runs, blocks, parser.ocrCapability());
    }

    @Transactional
    public DocumentDetail upload(String projectId, String dataSourceId, String title, String language, MultipartFile file, Actor actor) {
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        lockProject(projectId);
        access.requireRole(projectId, actor, ProjectRole.MODELER);
        String resolvedDataSourceId = blankToNull(dataSourceId);
        if (resolvedDataSourceId != null) {
            // Serialize against concurrent DataSourceService.delete() on the same data_sources row lock
            List<String> locked = jdbc.queryForList(
                "SELECT id FROM data_sources WHERE id = ? AND tenant_id = ? AND organization_id = ? FOR UPDATE",
                String.class, resolvedDataSourceId, actor.tenantId(), actor.organizationId()
            );
            if (locked.isEmpty()) {
                throw new AccessDeniedException(403, "Data source is not accessible in this project organization");
            }
            Boolean accessible = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM data_sources ds " +
                "JOIN data_source_members dsm ON dsm.data_source_id = ds.id " +
                "JOIN projects p ON p.id = ? " +
                "WHERE ds.id = ? AND dsm.actor_id = ? AND ds.tenant_id = p.tenant_id AND ds.organization_id = p.organization_id " +
                "AND p.tenant_id = ? AND p.organization_id = ?)",
                Boolean.class, projectId, resolvedDataSourceId, actor.id(), actor.tenantId(), actor.organizationId()
            );
            if (!Boolean.TRUE.equals(accessible)) {
                throw new AccessDeniedException(403, "Data source is not accessible in this project organization");
            }
        }
        if (file == null || file.isEmpty()) throw invalid("Document file is required");
        String fileName = sanitizeFileName(file.getOriginalFilename());
        if (fileName.isBlank()) throw invalid("Document file name is required and must be valid");
        String extension = extension(fileName);
        if (!EXTENSIONS.contains(extension)) throw invalid("Supported formats are PDF, DOCX, HTML, Markdown and TXT");
        if (file.getSize() > maximumBytes) throw invalid("Document exceeds the configured maximum size of " + maximumBytes + " bytes");
        try {
            byte[] bytes = file.getBytes();
            verifyFileMagicBytes(extension, bytes);
            if (Set.of("txt", "md", "markdown", "html", "htm").contains(extension)) {
                for (byte b : bytes) {
                    if (b == 0) {
                        throw invalid("Text document contains invalid NUL (0x00) bytes");
                    }
                }
            }
            String digest = sha(bytes);
            String id = "urn:document:" + UUID.randomUUID();
            Instant now = Instant.now();
            try {
                jdbc.update("""
                    INSERT INTO document_assets(
                        id,project_id,data_source_id,file_name,title,media_type,file_extension,byte_size,content_sha256,
                        content_bytes,language,status,parser_name,parser_version,parse_error,warning_json,page_count,
                        block_count,created_by,created_at,updated_at
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,'UPLOADED','','','',?,0,0,?,?,?)
                    """,
                    id, projectId, resolvedDataSourceId, fileName, text(title).isBlank() ? fileName : text(title),
                    mediaType(extension), extension, bytes.length, digest, bytes, text(language).isBlank() ? "en" : text(language),
                    write(List.of()), actor.id(), offset(now), offset(now)
                );
            } catch (DuplicateKeyException error) {
                throw new AccessDeniedException(409, "The same document content already exists in this project");
            } catch (DataIntegrityViolationException error) {
                throw new AccessDeniedException(409, "Referenced data source no longer exists");
            } catch (DataAccessException dbError) {
                LOG.error("Document asset persistence failed for project {}", projectId, dbError);
                throw invalid("Document persistence failed due to invalid content encoding or constraint");
            }
            audit.record(projectId, "document.uploaded", actor.id(), id, digest, "Uploaded " + fileName + " (" + bytes.length + " bytes)");
            return detail(id, actor);
        } catch (AccessDeniedException error) {
            throw error;
        } catch (Exception error) {
            LOG.warn("Document upload failed for project {}", projectId, error);
            throw invalid("Document upload failed");
        }
    }

    private record ParseAttempt(String runId, AssetBytes stored) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DocumentDetail parse(String documentId, int resumeFromOrdinal, Actor actor) {
        ParseAccess initial = parseAccess(documentId, false);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        int resume = Math.max(0, resumeFromOrdinal);
        ParseAttempt attempt = parseWrites.execute(status -> claimParse(documentId, initial, resume, actor));
        if (attempt == null) return detail(documentId, actor);

        var stored = attempt.stored();
        try {
            var parsed = parser.parse(stored.asset().fileExtension(), stored.bytes(), stored.asset().language());
            parseWrites.executeWithoutResult(status -> {
                lockProject(stored.asset().projectId());
                requireActiveAttempt(documentId, attempt.runId());
                access.requireRole(stored.asset().projectId(), actor, ProjectRole.MODELER);
                int processed = persistBlocks(documentId, attempt.runId(), parsed, resume);
                Instant completed = Instant.now();
                jdbc.update("""
                    UPDATE document_parse_runs SET status='COMPLETED',parser_name=?,parser_version=?,processed_blocks=?,
                        completed_at=? WHERE id=?
                    """,
                    parsed.parserName(), parsed.parserVersion(), processed, offset(completed), attempt.runId()
                );
                jdbc.update("""
                    UPDATE document_assets SET status='PARSED',parser_name=?,parser_version=?,warning_json=?,page_count=?,
                        block_count=?,parse_error='',updated_at=? WHERE id=?
                    """,
                    parsed.parserName(), parsed.parserVersion(), write(parsed.warnings()), parsed.pageCount(), parsed.blocks().size(),
                    offset(completed), documentId
                );
                audit.record(stored.asset().projectId(), "document.parsed", actor.id(), documentId, stored.asset().contentSha256(),
                    (resume == 0 ? "Parsed " : "Resumed from block " + resume + " and completed ")
                        + parsed.blocks().size() + " evidence blocks with " + parsed.parserName());
            });
        } catch (Exception error) {
            String detail;
            if (error instanceof AccessDeniedException) {
                detail = "Document parsing could not be completed";
            } else if (error instanceof DataAccessException) {
                LOG.error("Document block persistence failed for document {}", documentId, error);
                detail = "Document persistence failed due to invalid content encoding or constraint";
            } else {
                LOG.warn("Document parsing failed for document {}", documentId, error);
                detail = sanitizeParseError(error.getMessage());
            }
            try {
                parseWrites.executeWithoutResult(status -> failActiveAttempt(documentId, attempt, detail, actor));
            } catch (RuntimeException failure) {
                error.addSuppressed(failure);
            }
            if (error instanceof AccessDeniedException denied) throw denied;
            throw invalid(detail);
        }
        return detail(documentId, actor);
    }

    private ParseAttempt claimParse(String documentId, ParseAccess initial, int resume, Actor actor) {
        lockProject(initial.projectId());
        var scope = parseAccess(documentId, true);
        if (!initial.equals(scope)) throw new AccessDeniedException(409, "Document asset changed before parsing");
        access.requireRole(scope.projectId(), actor, ProjectRole.MODELER);
        if ("PARSED".equals(scope.status())) return null;
        if (Set.of("ARCHIVED", "PARSING").contains(scope.status()))
            throw new AccessDeniedException(409, "Document asset is not available for parsing");
        AssetBytes stored = assetBytes(documentId, scope);
        int attempt = jdbc.queryForObject(
            "SELECT COALESCE(MAX(attempt),0)+1 FROM document_parse_runs WHERE document_id=?", Integer.class, documentId);
        String runId = "urn:document-parse:" + UUID.randomUUID();
        Instant started = Instant.now();
        jdbc.update("""
            INSERT INTO document_parse_runs(
                id,document_id,attempt,status,parser_name,parser_version,resumed_from_ordinal,processed_blocks,
                error_code,error_detail,started_by,started_at,completed_at
            ) VALUES (?,?,?,'RUNNING','',?,?,0,'','',?,?,NULL)
            """,
            runId, documentId, attempt, DocumentParserService.PARSER_VERSION, resume, actor.id(), offset(started)
        );
        jdbc.update("UPDATE document_assets SET status='PARSING',parse_error='',updated_at=? WHERE id=?", offset(started), documentId);
        return new ParseAttempt(runId, stored);
    }

    private boolean activeAttempt(String documentId, String runId) {
        var scope = parseAccess(documentId, true);
        return "PARSING".equals(scope.status()) && jdbc.queryForList("""
            SELECT id FROM document_parse_runs WHERE id=? AND document_id=? AND status='RUNNING'
            """, String.class, runId, documentId).size() == 1;
    }

    private void requireActiveAttempt(String documentId, String runId) {
        if (!activeAttempt(documentId, runId))
            throw new AccessDeniedException(409, "Document parse attempt is no longer current");
    }

    private void failActiveAttempt(String documentId, ParseAttempt attempt, String detail, Actor actor) {
        if (!activeAttempt(documentId, attempt.runId())) return;
        Instant failed = Instant.now();
        jdbc.update("""
            UPDATE document_parse_runs SET status='FAILED',error_code='PARSER_ERROR',error_detail=?,completed_at=? WHERE id=?
            """, detail, offset(failed), attempt.runId());
        jdbc.update("UPDATE document_assets SET status='FAILED',parse_error=?,updated_at=? WHERE id=?", detail, offset(failed), documentId);
        var asset = attempt.stored().asset();
        audit.record(asset.projectId(), "document.parse-failed", actor.id(), documentId, asset.contentSha256(), detail);
    }

    @Transactional
    public void archive(String documentId, Actor actor) {
        ParseAccess initial = parseAccess(documentId, false);
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        lockProject(initial.projectId());
        access.requireRole(initial.projectId(), actor, ProjectRole.MODELER);
        ParseAccess scope = parseAccess(documentId, true);
        if ("PARSING".equals(scope.status())) {
            throw new AccessDeniedException(409, "Document asset cannot be archived during parsing");
        }
        int changed = jdbc.update("""
            UPDATE document_assets SET status='ARCHIVED',updated_at=?
             WHERE id=? AND project_id=? AND status<>'PARSING'
            """, offset(Instant.now()), documentId, scope.projectId());
        if (changed != 1) throw new AccessDeniedException(409, "Document asset cannot be archived during parsing");
        audit.record(scope.projectId(), "document.archived", actor.id(), documentId, scope.contentSha256(), "Archived document evidence asset");
    }

    private void lockProject(String projectId) {
        String lockClause = io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)
            ? " FOR NO KEY UPDATE"
            : " FOR UPDATE";
        jdbc.queryForList("SELECT id FROM projects WHERE id = ?" + lockClause, String.class, projectId);
    }

    private int persistBlocks(String documentId, String runId, DocumentParserService.ParsedDocument parsed, int resume) {
        if (resume > parsed.blocks().size()) {
            throw invalid("Resume ordinal exceeds the parsed block count");
        }
        int cursor = 0;
        if (resume == 0) {
            jdbc.update("DELETE FROM document_blocks WHERE document_id=?", documentId);
        } else {
            Integer prefix = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_blocks WHERE document_id=? AND ordinal<?",
                Integer.class,
                documentId,
                resume
            );
            if (prefix == null || prefix != resume) {
                throw invalid("Resume requires a complete persisted prefix from ordinal 0 through " + (resume - 1));
            }
            Integer previousEnd = jdbc.queryForObject(
                "SELECT COALESCE(MAX(char_end),0) FROM document_blocks WHERE document_id=? AND ordinal<?",
                Integer.class,
                documentId,
                resume
            );
            cursor = (previousEnd == null ? 0 : previousEnd) + 2;
            jdbc.update("DELETE FROM document_blocks WHERE document_id=? AND ordinal>=?", documentId, resume);
        }
        Instant now = Instant.now();
        for (int ordinal = resume; ordinal < parsed.blocks().size(); ordinal++) {
            var block = parsed.blocks().get(ordinal);
            String id = "urn:document-block:" + UUID.randomUUID();
            int start = cursor;
            int end = start + block.text().length();
            jdbc.update("""
                INSERT INTO document_blocks(
                    id,document_id,parse_run_id,ordinal,block_kind,page_number,heading_level,table_index,row_index,column_index,
                    char_start,char_end,text_content,text_sha256,locator_json,created_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id, documentId, runId, ordinal, block.kind(), block.page(), block.headingLevel(), block.tableIndex(),
                block.rowIndex(), block.columnIndex(), start, end, block.text(), sha(block.text().getBytes(StandardCharsets.UTF_8)),
                write(block.locator()), offset(now)
            );
            cursor = end + 2;
        }
        return parsed.blocks().size() - resume;
    }

    private DocumentAsset asset(String id, String projectId) {
        return jdbc.query("SELECT " + ASSET_METADATA + " FROM document_assets WHERE id=? AND project_id=?",
            this::mapAsset, id, projectId).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Resource not found"));
    }

    private ParseAccess parseAccess(String id, boolean lock) {
        return jdbc.query("""
            SELECT project_id,data_source_id,content_sha256,status,created_at,updated_at
            FROM document_assets WHERE id=?
            """ + (lock ? " FOR UPDATE" : ""), (rs, row) -> new ParseAccess(rs.getString("project_id"), rs.getString("data_source_id"),
                rs.getString("content_sha256"), rs.getString("status"), rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)), id)
            .stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Resource not found"));
    }

    private AssetBytes assetBytes(String id, ParseAccess scope) {
        return jdbc.query("SELECT " + ASSET_METADATA + ",content_bytes FROM document_assets " + """
            WHERE id=? AND project_id=? AND data_source_id IS NOT DISTINCT FROM ?
                AND content_sha256=? AND status=? AND created_at=? AND updated_at=?
            """, (rs, row) -> new AssetBytes(mapAsset(rs, row), rs.getBytes("content_bytes")), id,
            scope.projectId(), scope.dataSourceId(), scope.contentSha256(), scope.status(), scope.createdAt(), scope.updatedAt())
            .stream().findFirst().orElseThrow(() -> new AccessDeniedException(409, "Document asset changed before parsing"));
    }

    private DocumentAsset mapAsset(ResultSet rs, int row) throws SQLException {
        return new DocumentAsset(
            rs.getString("id"), rs.getString("project_id"), rs.getString("data_source_id"), rs.getString("file_name"),
            rs.getString("title"), rs.getString("media_type"), rs.getString("file_extension"), rs.getLong("byte_size"),
            rs.getString("content_sha256"), rs.getString("language"), rs.getString("status"), rs.getString("parser_name"),
            rs.getString("parser_version"), rs.getString("parse_error"), readList(rs.getString("warning_json")),
            rs.getInt("page_count"), rs.getInt("block_count"), rs.getString("created_by"), instant(rs, "created_at"), instant(rs, "updated_at")
        );
    }

    private ParseRun mapRun(ResultSet rs, int row) throws SQLException {
        return new ParseRun(
            rs.getString("id"), rs.getString("document_id"), rs.getInt("attempt"), rs.getString("status"),
            rs.getString("parser_name"), rs.getString("parser_version"), rs.getInt("resumed_from_ordinal"),
            rs.getInt("processed_blocks"), rs.getString("error_code"), rs.getString("error_detail"),
            rs.getString("started_by"), instant(rs, "started_at"), instant(rs, "completed_at")
        );
    }

    private DocumentBlock mapBlock(ResultSet rs, int row) throws SQLException {
        return new DocumentBlock(
            rs.getString("id"), rs.getString("document_id"), rs.getString("parse_run_id"), rs.getInt("ordinal"),
            rs.getString("block_kind"), integer(rs, "page_number"), integer(rs, "heading_level"), integer(rs, "table_index"),
            integer(rs, "row_index"), integer(rs, "column_index"), rs.getInt("char_start"), rs.getInt("char_end"),
            rs.getString("text_content"), rs.getString("text_sha256"), readMap(rs.getString("locator_json")), instant(rs, "created_at")
        );
    }

    private static Integer integer(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private List<String> readList(String value) {
        try { return json.readValue(value, new TypeReference<>() {}); }
        catch (Exception error) {
            LOG.warn("Failed to deserialize document evidence list JSON: {}", error.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> readMap(String value) {
        try { return json.readValue(value, new TypeReference<>() {}); }
        catch (Exception error) {
            LOG.warn("Failed to deserialize document evidence map JSON: {}", error.getMessage());
            return Map.of();
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw invalid("Could not serialize document evidence"); }
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null) return "";
        int lastSep = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        String base = lastSep >= 0 ? raw.substring(lastSep + 1) : raw;
        StringBuilder clean = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c == '\0' || Character.isISOControl(c)) continue;
            clean.append(c);
        }
        String trimmed = clean.toString().trim();
        if (trimmed.isEmpty() || ".".equals(trimmed) || "..".equals(trimmed) || trimmed.length() > 255) {
            return "";
        }
        return trimmed;
    }

    private static void verifyFileMagicBytes(String extension, byte[] bytes) {
        if ("pdf".equals(extension)) {
            boolean matchesPdf = bytes != null && bytes.length >= 5
                && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
            if (!matchesPdf) {
                throw invalid("Uploaded PDF file does not match the required %PDF- file signature");
            }
        } else if ("docx".equals(extension)) {
            boolean matchesZip = bytes != null && bytes.length >= 4
                && bytes[0] == 'P' && bytes[1] == 'K'
                && ((bytes[2] == 0x03 && bytes[3] == 0x04)
                    || (bytes[2] == 0x05 && bytes[3] == 0x06)
                    || (bytes[2] == 0x07 && bytes[3] == 0x08));
            if (!matchesZip) {
                throw invalid("Uploaded DOCX file does not match the required ZIP/PK file signature");
            }
        }
    }

    private static String sanitizeParseError(String rawMessage) {
        String msg = text(rawMessage);
        if (msg.isBlank() || msg.length() > 240
            || msg.contains("\n") || msg.contains("\r")
            || msg.contains("org.apache.") || msg.contains("java.") || msg.contains("javax.")
            || msg.contains("com.sun.") || msg.contains("io.ontogate.")
            || msg.contains("ZipSecureFile") || msg.contains("OLE2") || msg.contains("SAX")
            || msg.contains("XML") || msg.contains("PDFBox") || msg.contains("POI")) {
            return "Document parsing failed: malformed or unsupported document content";
        }
        return msg;
    }

    private static String extension(String fileName) {
        int index = fileName.lastIndexOf('.');
        return index < 0 ? "" : fileName.substring(index + 1).toLowerCase(Locale.ROOT);
    }

    private static String mediaType(String extension) {
        return switch (extension) {
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "html", "htm" -> "text/html";
            case "md", "markdown" -> "text/markdown";
            default -> "text/plain";
        };
    }

    private static String sha(byte[] value) {
        try { return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (Exception error) { throw new IllegalStateException(error); }
    }

    private static String text(String value) { return value == null ? "" : value.trim(); }
    private static String blankToNull(String value) { return text(value).isBlank() ? null : text(value); }
    private static OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
    private static AccessDeniedException invalid(String detail) { return new AccessDeniedException(422, detail); }
    private record ParseAccess(String projectId, String dataSourceId, String contentSha256, String status,
                               OffsetDateTime createdAt, OffsetDateTime updatedAt) {}
    private record AssetBytes(DocumentAsset asset, byte[] bytes) {}
}
