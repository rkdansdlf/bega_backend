package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class PhysicalMediaRegistryMigrationTest {
    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V205__add_media_source_generations.sql",
        "Oracle, db/migration/V198__add_media_source_generations.sql"
    })
    void sourceGenerationMigrationLeavesExistingRowsUnverified(String mode, String migration) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:source_generation_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE post_images (id BIGINT PRIMARY KEY)");
                statement.execute("CREATE TABLE seat_view_photo (id BIGINT PRIMARY KEY)");
                statement.executeUpdate("INSERT INTO post_images (id) VALUES (1)");
                statement.executeUpdate("INSERT INTO seat_view_photo (id) VALUES (1)");
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(migration));
                for (String table : new String[] {"post_images", "seat_view_photo"}) {
                    try (var rows = statement.executeQuery("SELECT source_generation FROM " + table + " WHERE id=1")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isNull();
                    }
                    statement.executeUpdate("INSERT INTO " + table + " (id, source_generation) VALUES (2, '00000000-0000-0000-0000-000000000001')");
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V195__add_physical_media_reference_registry.sql, db/migration_postgresql/V200__retain_retired_physical_media_references.sql, db/migration_postgresql/V202__preserve_physical_media_recheck_deadline.sql, db/migration_postgresql/V204__add_physical_media_purge_fence.sql",
        "Oracle, db/migration/V189__add_physical_media_reference_registry.sql, db/migration/V193__retain_retired_physical_media_references.sql, db/migration/V196__preserve_physical_media_recheck_deadline.sql, db/migration/V197__add_physical_media_purge_fence.sql"
    })
    void fenceMigrationDefaultsExistingAndNewRowsToUnknown(String mode, String initial, String retirement,
            String recheck, String migration) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:physical_fence_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(initial));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(retirement));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(recheck));
            try (var statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + "a".repeat(64) + "', 'bucket', 'old')");
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(migration));
                statement.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + "b".repeat(64) + "', 'bucket', 'new')");
                try (var rows = statement.executeQuery("SELECT COUNT(*) FROM physical_media_objects WHERE purge_fence_state = 'UNKNOWN'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(2);
                }
                statement.executeUpdate("UPDATE physical_media_objects SET purge_fence_state='CLEAR' WHERE object_key='old'");
                statement.executeUpdate("UPDATE physical_media_objects SET purge_fence_state='FENCED' WHERE object_key='new'");
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET purge_fence_state='BAD'"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET purge_fence_state=NULL"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET purge_fence_state=''"))
                        .isInstanceOf(SQLException.class);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V195__add_physical_media_reference_registry.sql, db/migration_postgresql/V202__preserve_physical_media_recheck_deadline.sql",
        "Oracle, db/migration/V189__add_physical_media_reference_registry.sql, db/migration/V196__preserve_physical_media_recheck_deadline.sql"
    })
    void recheckDeadlineSurvivesClaimAndRejectsInvalidDeadlines(String mode, String initial, String migration) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:physical_recheck_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(initial));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(migration));
            try (var statement = connection.createStatement()) {
                String yes = mode.equals("Oracle") ? "1" : "TRUE";
                statement.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + "b".repeat(64) + "', 'bucket', 'key')");
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_PENDING', audit_generation=1, deletion_requested=" + yes + ", claim_generation=1, first_absent_at=TIMESTAMP '2026-01-01 00:00:00', first_absence_generation=1, retry_at=TIMESTAMP '2026-01-01 00:01:00'");
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_CLAIMED', claim_generation=2, claim_token='token', lease_until=TIMESTAMP '2026-01-01 00:05:00'");
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET retry_at=TIMESTAMP '2026-01-01 00:00:00'"))
                        .isInstanceOf(SQLException.class);
                try (var rows = statement.executeQuery("SELECT retry_at FROM physical_media_objects")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getTimestamp(1).toLocalDateTime()).isEqualTo(java.time.LocalDateTime.of(2026, 1, 1, 0, 1));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V195__add_physical_media_reference_registry.sql, db/migration_postgresql/V200__retain_retired_physical_media_references.sql",
        "Oracle, db/migration/V189__add_physical_media_reference_registry.sql, db/migration/V193__retain_retired_physical_media_references.sql"
    })
    void existingReferencesRemainActiveAfterRetirementMigration(String mode, String initial, String migration) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:physical_retirement_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(initial));
            try (var statement = connection.createStatement()) {
                String hash = "a".repeat(64);
                statement.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + hash + "', 'bucket', 'key')");
                statement.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '00000000-0000-0000-0000-000000000001', '" + hash + "')");
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(migration));
                try (var rows = statement.executeQuery("SELECT retired FROM physical_media_refs WHERE source_id='1'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getBoolean(1)).isFalse();
                }
                statement.executeUpdate("UPDATE physical_media_refs SET retired=" + (mode.equals("Oracle") ? "1" : "TRUE") + " WHERE source_id='1'");
                try (var rows = statement.executeQuery("SELECT retired FROM physical_media_refs WHERE source_id='1'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getBoolean(1)).isTrue();
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V197__create_physical_media_lock_stripes.sql",
        "Oracle, db/migration/V191__create_physical_media_lock_stripes.sql"
    })
    void lockStripeMigrationCreatesEveryRequiredRow(String mode, String resource) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:physical_stripes_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(resource));
            try (var statement = connection.createStatement()) {
                try (var rows = statement.executeQuery("SELECT COUNT(*), MIN(stripe_id), MAX(stripe_id) FROM physical_media_lock_stripes")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(64);
                    assertThat(rows.getInt(2)).isZero();
                    assertThat(rows.getInt(3)).isEqualTo(63);
                }
                assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO physical_media_lock_stripes (stripe_id) VALUES (64)"))
                        .isInstanceOf(SQLException.class);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V195__add_physical_media_reference_registry.sql",
        "Oracle, db/migration/V189__add_physical_media_reference_registry.sql"
    })
    void schemaStartsOnHoldAndRejectsInvalidClaimsAndOrphanReferences(String mode, String resource) throws Exception {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:physical_registry_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(resource));
            try (var statement = connection.createStatement()) {
                String hash = "a".repeat(64);
                String trueLiteral = mode.equals("Oracle") ? "1" : "TRUE";
                statement.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + hash + "', 'bucket', 'bucket/key')");
                try (var rows = statement.executeQuery("SELECT state, audit_generation FROM physical_media_objects WHERE object_hash='" + hash + "'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("HOLD_UNVERIFIED");
                    assertThat(rows.getLong(2)).isZero();
                }
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='ACTIVE' WHERE object_hash='" + hash + "'"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_CLAIMED', audit_generation=1 WHERE object_hash='" + hash + "'"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_PENDING', audit_generation=1 WHERE object_hash='" + hash + "'"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='DELETED', audit_generation=1, deletion_requested=" + trueLiteral + " WHERE object_hash='" + hash + "'"))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '00000000-0000-0000-0000-000000000001', 'missing')"))
                        .isInstanceOf(SQLException.class);
                statement.executeUpdate("UPDATE physical_media_objects SET state='ACTIVE', audit_generation=1 WHERE object_hash='" + hash + "'");
                statement.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '00000000-0000-0000-0000-000000000001', '" + hash + "')");
                assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '00000000-0000-0000-0000-000000000001', '" + hash + "')"))
                        .isInstanceOf(SQLException.class);
                statement.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '00000000-0000-0000-0000-000000000002', '" + hash + "')");
                try (var rows = statement.executeQuery("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind='POST_IMAGE' AND source_id='1'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(2);
                }
                statement.executeUpdate("DELETE FROM physical_media_refs WHERE source_kind='POST_IMAGE' AND source_id='1'");
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_PENDING', deletion_requested=" + trueLiteral);
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_CLAIMED', claim_token='same', claim_generation=1, lease_until=TIMESTAMP '2026-01-01 00:10:00'");
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_PENDING', claim_token=NULL, lease_until=NULL, first_absent_at=TIMESTAMP '2026-01-01 00:00:00', first_absence_generation=1, retry_at=TIMESTAMP '2026-01-01 00:01:00'");
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_CLAIMED', claim_token='same', lease_until=TIMESTAMP '2026-01-01 00:10:00', retry_at=NULL"))
                        .isInstanceOf(SQLException.class);
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETE_CLAIMED', claim_token='same', claim_generation=2, lease_until=TIMESTAMP '2026-01-01 00:10:00', retry_at=NULL");
                assertThatThrownBy(() -> statement.executeUpdate("UPDATE physical_media_objects SET state='DELETED', claim_token=NULL, lease_until=NULL, second_absent_at=TIMESTAMP '2026-01-01 00:00:00'"))
                        .isInstanceOf(SQLException.class);
                statement.executeUpdate("UPDATE physical_media_objects SET state='DELETED', claim_token=NULL, lease_until=NULL, second_absent_at=TIMESTAMP '2026-01-01 00:02:00'");
            }
        }
    }
}
