// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.publishing;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReleaseRepository {
    private final JdbcTemplate jdbc;

    public ReleaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(ReleaseArtifact artifact) {
        jdbc.update(
            "INSERT INTO releases (id, project_id, review_id, version, revision, package_sha256, zip_path, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            artifact.id(), artifact.projectId(), artifact.reviewId(), artifact.version(), artifact.revision(),
            artifact.packageSha256(), artifact.zipPath().toString(), artifact.createdAt().atOffset(ZoneOffset.UTC)
        );
    }

    public Optional<ReleaseArtifact> findById(String id) {
        return jdbc.query(
            "SELECT id, project_id, review_id, version, revision, package_sha256, zip_path, created_at FROM releases WHERE id = ?",
            this::map,
            id
        ).stream().findFirst();
    }

    public List<ReleaseArtifact> findByProject(String projectId) {
        return jdbc.query(
            "SELECT id, project_id, review_id, version, revision, package_sha256, zip_path, created_at " +
            "FROM releases WHERE project_id = ? ORDER BY created_at DESC, id DESC",
            this::map,
            projectId
        );
    }

    public List<ReleaseArtifact> findAll() {
        return jdbc.query(
            "SELECT id, project_id, review_id, version, revision, package_sha256, zip_path, created_at FROM releases ORDER BY created_at, id",
            this::map
        );
    }

    public boolean existsByProjectAndVersion(String projectId, String version) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM releases WHERE project_id = ? AND version = ?",
            Integer.class,
            projectId,
            version
        );
        return count != null && count > 0;
    }

    private ReleaseArtifact map(ResultSet result, int rowNumber) throws SQLException {
        return new ReleaseArtifact(
            result.getString("id"),
            result.getString("project_id"),
            result.getString("review_id"),
            result.getString("version"),
            result.getString("revision"),
            result.getString("package_sha256"),
            Path.of(result.getString("zip_path")),
            result.getObject("created_at", OffsetDateTime.class).toInstant()
        );
    }
}
