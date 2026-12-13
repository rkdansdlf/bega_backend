package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

class PhysicalMediaPurgeOperationMigrationTest {
    @ParameterizedTest
    @CsvSource({
        "PostgreSQL, db/migration_postgresql/V195__add_physical_media_reference_registry.sql, db/migration_postgresql/V206__create_physical_media_purge_operations.sql",
        "Oracle, db/migration/V189__add_physical_media_reference_registry.sql, db/migration/V199__create_physical_media_purge_operations.sql"
    })
    void preservesExactBindingsAndEnforcesReservationOwnership(String mode, String registry, String migration)
            throws Exception {
        try (var connection = DriverManager.getConnection(
                "jdbc:h2:mem:purge_ops_" + UUID.randomUUID().toString().replace("-", "") + ";MODE=" + mode, "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(registry));
            try (var s = connection.createStatement()) {
                String a = "a".repeat(64);
                String b = "b".repeat(64);
                String g1 = "00000000-0000-0000-0000-000000000001";
                String g2 = "00000000-0000-0000-0000-000000000002";
                String op1 = "10000000-0000-0000-0000-000000000001";
                String op2 = "10000000-0000-0000-0000-000000000002";
                s.executeUpdate("INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key) VALUES ('" + a + "', 'bucket', 'a'), ('" + b + "', 'bucket', 'b')");
                s.executeUpdate("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES ('POST_IMAGE', '1', '" + g1 + "', '" + a + "'), ('POST_IMAGE', '1', '" + g2 + "', '" + b + "')");
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(migration));
                s.executeUpdate("INSERT INTO physical_media_purge_ops (operation_id) VALUES ('" + op1 + "'), ('" + op2 + "')");
                s.executeUpdate("INSERT INTO physical_media_purge_sources VALUES ('" + op1 + "', 'POST_IMAGE', '1', '" + g1 + "', '" + a + "')");
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_sources VALUES ('" + op2 + "', 'POST_IMAGE', '1', '" + g1 + "', '" + a + "')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_sources VALUES ('" + op2 + "', 'POST_IMAGE', '1', '" + g2 + "', '" + a + "')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_sources VALUES ('missing', 'POST_IMAGE', '1', '" + g2 + "', '" + b + "')")).isInstanceOf(SQLException.class);
                s.executeUpdate("INSERT INTO physical_media_purge_sources VALUES ('" + op2 + "', 'POST_IMAGE', '1', '" + g2 + "', '" + b + "')");
                s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op1 + "', '" + a + "', 'RESERVED')");
                s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op2 + "', '" + a + "', 'RESERVED')");
                s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op1 + "', '" + b + "', 'SHARED')");
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op1 + "', '" + a + "', 'SHARED')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op2 + "', '" + b + "', 'INVALID')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_targets VALUES ('" + op2 + "', '" + "c".repeat(64) + "', 'SHARED')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_owners (object_hash, operation_id) VALUES ('" + b + "', '" + op1 + "')")).isInstanceOf(SQLException.class);
                s.executeUpdate("INSERT INTO physical_media_purge_owners (object_hash, operation_id) VALUES ('" + a + "', '" + op1 + "')");
                assertThatThrownBy(() -> s.executeUpdate("INSERT INTO physical_media_purge_owners (object_hash, operation_id) VALUES ('" + a + "', '" + op2 + "')")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("DELETE FROM physical_media_refs WHERE source_generation='" + g1 + "'")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("DELETE FROM physical_media_purge_ops WHERE operation_id='" + op1 + "'")).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> s.executeUpdate("DELETE FROM physical_media_purge_targets WHERE operation_id='" + op1 + "' AND object_hash='" + a + "'")).isInstanceOf(SQLException.class);
                try (var rows = s.executeQuery("SELECT COUNT(*) FROM physical_media_purge_sources")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(2);
                }
            }
        }
    }
}
