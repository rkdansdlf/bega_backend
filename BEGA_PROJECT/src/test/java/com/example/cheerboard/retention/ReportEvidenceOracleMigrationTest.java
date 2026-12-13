package com.example.cheerboard.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class ReportEvidenceOracleMigrationTest {
    @Test
    void eventMigrationMatchesEntityAndDeclaresAppendOnlyTrigger() throws Exception {
        var resource = new ClassPathResource("db/migration/V194__create_report_evidence_retention_events.sql");
        String sql;
        try (var input = resource.getInputStream()) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(sql).contains("BEFORE UPDATE OR DELETE ON report_evidence_media_retention_event")
                .contains("FOR EACH ROW")
                .contains("RAISE_APPLICATION_ERROR");
        String h2Sql = sql.replaceFirst("(?s)CREATE OR REPLACE TRIGGER.*", "");
        try (var connection = DriverManager.getConnection(
                "jdbc:h2:mem:oracle_evidence_event_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=Oracle", "sa", "");
             var statement = connection.createStatement()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(h2Sql.getBytes(StandardCharsets.UTF_8)));
            var columns = new java.util.HashSet<String>();
            try (var metadata = connection.getMetaData().getColumns(null, null, "REPORT_EVIDENCE_MEDIA_RETENTION_EVENT", null)) {
                while (metadata.next()) columns.add(metadata.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));
            }
            for (var field : ReportEvidenceMediaRetentionEvent.class.getDeclaredFields()) {
                var column = field.getAnnotation(jakarta.persistence.Column.class);
                if (column != null) assertThat(columns).contains(column.name());
            }
            statement.executeUpdate("INSERT INTO report_evidence_media_retention_event (retention_id, event_type, actor, created_at) VALUES (1, 'REGISTERED', 'SYSTEM', CURRENT_TIMESTAMP)");
            try (var rows = statement.executeQuery("SELECT id FROM report_evidence_media_retention_event")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isPositive();
            }
        }
    }

    @Test
    void migrationAddsRetentionSchemaAndBackfillsExistingRequestTime() throws Exception {
        var resource = new ClassPathResource("db/migration/V192__create_report_evidence_media_retention.sql");
        String sql;
        try (var input = resource.getInputStream()) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        // H2 does not implement Oracle function-based indexes; check its definition separately.
        assertThat(sql).contains("CASE WHEN status <> 'RESOLVED_RESTORED' THEN storage_path END");
        String h2Sql = sql.replaceFirst("(?s)CREATE UNIQUE INDEX uq_report_evidence_media_live_path.*?;", "");
        try (var connection = DriverManager.getConnection(
                "jdbc:h2:mem:oracle_evidence_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=Oracle", "sa", "");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE users (id NUMBER(19) PRIMARY KEY, deletion_requested_at TIMESTAMP)");
            statement.execute("INSERT INTO users (id, deletion_requested_at) VALUES (1, TIMESTAMP '2026-01-02 03:04:05')");
            statement.execute("INSERT INTO users (id, deletion_requested_at) VALUES (2, NULL)");
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(h2Sql.getBytes(StandardCharsets.UTF_8)));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V195__fence_started_report_evidence_deletion.sql"));
            var columns = new java.util.HashSet<String>();
            try (var metadata = connection.getMetaData().getColumns(null, null, "REPORT_EVIDENCE_MEDIA_RETENTION", null)) {
                while (metadata.next()) columns.add(metadata.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));
            }
            for (var field : ReportEvidenceMediaRetention.class.getDeclaredFields()) {
                var column = field.getAnnotation(jakarta.persistence.Column.class);
                if (column != null) assertThat(columns).contains(column.name());
            }
            try (var rows = statement.executeQuery("SELECT first_deletion_requested_at, deletion_cycle_started_at FROM users WHERE id=1")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
                assertThat(rows.getTimestamp(2).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 1, 2, 3, 4, 5));
            }
            try (var rows = statement.executeQuery("SELECT first_deletion_requested_at FROM users WHERE id=2")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1)).isNull();
            }
            statement.executeUpdate("""
                    INSERT INTO report_evidence_media_retention
                        (post_image_id, post_id, owner_user_id, storage_path, status, created_at, updated_at)
                    VALUES (1, 2, 3, 'synthetic/path', 'ACTIVE', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """);
            try (var rows = statement.executeQuery("SELECT id, attempt_count, version FROM report_evidence_media_retention")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isPositive();
                assertThat(rows.getInt(2)).isZero();
                assertThat(rows.getLong(3)).isZero();
            }
        }
    }

    @Test
    void liveRetentionUniquenessIsPerImageAndAllowsSharedStoragePaths() throws Exception {
        var initialResource = new ClassPathResource("db/migration/V192__create_report_evidence_media_retention.sql");
        String initialSql;
        try (var input = initialResource.getInputStream()) {
            initialSql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var migrationResource = new ClassPathResource(
                "db/migration/V200__scope_report_evidence_live_uniqueness_to_image.sql");
        String migrationSql;
        try (var input = migrationResource.getInputStream()) {
            migrationSql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        String normalizedMigration = migrationSql.replaceAll("\\s+", " ").trim();
        assertThat(normalizedMigration).contains("DROP INDEX uq_report_evidence_media_live_path")
                .contains("CREATE UNIQUE INDEX uq_report_evidence_media_live_image ON "
                        + "report_evidence_media_retention (CASE WHEN status <> 'RESOLVED_RESTORED' "
                        + "THEN post_image_id END)");

        // H2 cannot execute Oracle function-based indexes. Model the same CASE key with a generated column.
        String h2InitialSql = initialSql.replaceFirst(
                "(?s)CREATE UNIQUE INDEX uq_report_evidence_media_live_path.*?;", "");
        try (var connection = DriverManager.getConnection(
                "jdbc:h2:mem:oracle_evidence_live_index_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=Oracle", "sa", "");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE users (id NUMBER(19) PRIMARY KEY, deletion_requested_at TIMESTAMP)");
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(h2InitialSql.getBytes(StandardCharsets.UTF_8)));
            statement.execute("ALTER TABLE report_evidence_media_retention ADD COLUMN live_image_id NUMBER(19) "
                    + "GENERATED ALWAYS AS (CASE WHEN status <> 'RESOLVED_RESTORED' THEN post_image_id END)");
            statement.execute("CREATE UNIQUE INDEX uq_report_evidence_media_live_image ON report_evidence_media_retention (live_image_id)");

            insertRetentionRow(statement, 1, 10, "posts/shared/object.webp", "ACTIVE");
            insertRetentionRow(statement, 2, 11, "posts/shared/object.webp", "ACTIVE");
            assertThatThrownBy(() -> insertRetentionRow(statement, 3, 10, "posts/other/object.webp", "ACTIVE"))
                    .isInstanceOf(java.sql.SQLException.class);

            statement.executeUpdate("UPDATE report_evidence_media_retention SET status='RESOLVED_RESTORED' WHERE post_image_id=10");
            insertRetentionRow(statement, 4, 10, "posts/shared/object.webp", "ACTIVE");
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM report_evidence_media_retention")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(3);
            }
        }
    }

    private static void insertRetentionRow(java.sql.Statement statement, long id, long postImageId,
                                           String storagePath, String status) throws java.sql.SQLException {
        statement.executeUpdate("""
                INSERT INTO report_evidence_media_retention
                    (id, post_image_id, post_id, owner_user_id, storage_path, status, created_at, updated_at)
                VALUES (%d, %d, %d, 3, '%s', '%s', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """.formatted(id, postImageId, postImageId + 1000, storagePath, status));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "Oracle, db/migration/V195__fence_started_report_evidence_deletion.sql",
        "PostgreSQL, db/migration_postgresql/V201__fence_started_report_evidence_deletion.sql"
    })
    void startedDeletionFenceBackfillsClaimsAndFailures(String mode, String resource) throws Exception {
        try (var connection = DriverManager.getConnection(
                "jdbc:h2:mem:evidence_fence_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE report_evidence_media_retention (id INTEGER PRIMARY KEY, delete_claimed_at TIMESTAMP, updated_at TIMESTAMP NOT NULL, attempt_count INTEGER NOT NULL, deleted_at TIMESTAMP, status VARCHAR(32) NOT NULL, owner_user_id BIGINT NOT NULL)");
            statement.execute("INSERT INTO report_evidence_media_retention VALUES (1, TIMESTAMP '2026-01-01 01:00:00', TIMESTAMP '2026-01-02 01:00:00', 0, NULL, 'DELETE_PENDING', 1), (2, NULL, TIMESTAMP '2026-01-03 01:00:00', 1, NULL, 'ACTIVE', 2), (3, NULL, TIMESTAMP '2026-01-04 01:00:00', 0, NULL, 'ACTIVE', 3), (4, NULL, TIMESTAMP '2026-01-06 01:00:00', 0, TIMESTAMP '2026-01-05 01:00:00', 'DELETED', 4)");
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(resource));
            try (var rows = statement.executeQuery("SELECT delete_started_at FROM report_evidence_media_retention ORDER BY id")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 1, 1, 1, 0));
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 1, 3, 1, 0));
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1)).isNull();
                assertThat(rows.next()).isTrue();
                assertThat(rows.getTimestamp(1).toLocalDateTime()).isEqualTo(LocalDateTime.of(2026, 1, 5, 1, 0));
            }
        }
    }
}
