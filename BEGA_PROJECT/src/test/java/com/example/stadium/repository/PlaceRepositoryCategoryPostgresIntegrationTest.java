package com.example.stadium.repository;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "KBO_TEST_PLACE_POSTGRES", matches = "true")
class PlaceRepositoryCategoryPostgresIntegrationTest extends PlaceRepositoryCategoryIntegrationTest {

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", PlaceRepositoryCategoryPostgresIntegrationTest::disposableUrl);
        registry.add("spring.datasource.username", () -> requiredProperty("realtime.postgres.username"));
        registry.add("spring.datasource.password", () -> requiredProperty("realtime.postgres.password"));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static String disposableUrl() {
        String url = requiredProperty("realtime.postgres.url");
        if (!url.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/kbo_test")) {
            throw new IllegalStateException("Place integration test requires the local kbo_test database");
        }
        return url;
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for the disposable PostgreSQL test");
        }
        return value;
    }
}
