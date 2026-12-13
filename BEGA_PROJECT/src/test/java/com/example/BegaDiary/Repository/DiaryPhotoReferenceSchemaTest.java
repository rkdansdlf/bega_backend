package com.example.BegaDiary.Repository;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.EmbeddedDatabaseConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.format_sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY, connection = EmbeddedDatabaseConnection.H2)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DiaryPhotoReferenceSchemaTest {
    @Autowired BegaDiaryRepository diaries;
    @Autowired JdbcTemplate jdbc;

    @Test
    void migrationWithSingularPhotoColumnCanCheckReferences() {
        jdbc.execute("ALTER TABLE bega_diary_photo_urls RENAME COLUMN photo_urls TO photo_url");
        try {
            assertThat(diaries.countPossiblePhotoReferences("synthetic.webp")).isZero();
        } finally {
            jdbc.execute("ALTER TABLE bega_diary_photo_urls RENAME COLUMN photo_url TO photo_urls");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"photo_url", "photo_urls", "both"})
    void checksAllAvailableColumnsAndEscapesWildcardCharacters(String schema) {
        var dataSource = new SingleConnectionDataSource("jdbc:h2:mem:", "sa", "", true);
        try {
            var isolated = new JdbcTemplate(dataSource);
            String columns = "both".equals(schema)
                    ? "photo_url VARCHAR(2048), photo_urls VARCHAR(2048)"
                    : schema + " VARCHAR(2048)";
            isolated.execute("CREATE TABLE bega_diary_photo_urls (" + columns + ")");
            if (!"photo_urls".equals(schema)) {
                isolated.update("INSERT INTO bega_diary_photo_urls (photo_url) VALUES (?)", "diary/first_%.webp");
                isolated.update("INSERT INTO bega_diary_photo_urls (photo_url) VALUES (?)", "diary/firstXYZ.webp");
            }
            if (!"photo_url".equals(schema)) {
                isolated.update("INSERT INTO bega_diary_photo_urls (photo_urls) VALUES (?)", "diary/second.webp");
            }
            var lookup = new DiaryPhotoReferenceLookupImpl(isolated);

            assertThat(lookup.countPossiblePhotoReferences("first!_!%.webp")).isEqualTo("photo_urls".equals(schema) ? 0 : 1);
            assertThat(lookup.countPossiblePhotoReferences("second.webp")).isEqualTo("photo_url".equals(schema) ? 0 : 1);
            assertThat(lookup.countPossiblePhotoReferences("missing.webp")).isZero();
        } finally {
            dataSource.destroy();
        }
    }
}
