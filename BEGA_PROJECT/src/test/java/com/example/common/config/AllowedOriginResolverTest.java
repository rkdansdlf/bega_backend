package com.example.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;

@DisplayName("AllowedOriginResolver tests")
class AllowedOriginResolverTest {

    @Test
    @DisplayName("prod profile should keep canonical origins when no extras are configured")
    void resolvesCanonicalProdOriginsWithoutConfiguredExtras() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "",
                false);

        assertThat(resolver.resolve())
                .containsExactly("https://www.begabaseball.xyz", "https://begabaseball.xyz");
    }

    @Test
    @DisplayName("prod profile should filter pages.dev origins unless preview access is enabled")
    void resolvesCanonicalAndConfiguredProdOrigins() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "https://www.begabaseball.xyz,https://*.frontend-dfl.pages.dev,https://preview.example",
                false);

        assertThat(resolver.resolve())
                .containsExactly(
                        "https://www.begabaseball.xyz",
                        "https://begabaseball.xyz",
                        "https://preview.example");
    }

    @Test
    @DisplayName("prod profile should keep pages.dev origins when preview access is enabled")
    void resolvesConfiguredPreviewOriginsWhenEnabled() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "https://www.begabaseball.xyz,https://*.frontend-dfl.pages.dev,https://preview.example",
                true);

        assertThat(resolver.resolve())
                .containsExactly(
                        "https://www.begabaseball.xyz",
                        "https://begabaseball.xyz",
                        "https://*.frontend-dfl.pages.dev",
                        "https://preview.example");
    }

    @Test
    @DisplayName("local profile should keep loopback and host.docker.internal defaults")
    void resolvesLoopbackDefaultsForLocalProfile() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("local");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "",
                false);

        List<String> origins = resolver.resolve();

        assertThat(origins)
                .contains("http://localhost:5176")
                .contains("http://127.0.0.1:5176")
                .contains("http://host.docker.internal:5177");
        assertThat(origins)
                .doesNotContain("https://begabaseball.xyz")
                .doesNotContain("https://*.frontend-dfl.pages.dev");
    }

    @Test
    @DisplayName("prod profile should drop wildcard patterns that are not bound to an owned domain")
    void dropsBroadWildcardPatternsInProd() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "https://*,http://*,*://begabaseball.xyz,https://*begabaseball.xyz,https://begabaseball.*,"
                        + "https://*.xyz,https://*.co.kr,https://*.pages.dev,https://*.vercel.app,https://*:443",
                true);

        assertThat(resolver.resolve())
                .containsExactly("https://www.begabaseball.xyz", "https://begabaseball.xyz");
    }

    @Test
    @DisplayName("prod profile should keep subdomain and port wildcards bound to a concrete domain")
    void keepsScopedWildcardPatternsInProd() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                "https://*.begabaseball.xyz,https://*.frontend-dfl.pages.dev,http://localhost:*",
                true);

        assertThat(resolver.resolve())
                .contains(
                        "https://*.begabaseball.xyz",
                        "https://*.frontend-dfl.pages.dev",
                        "http://localhost:*");
    }

    @Test
    @DisplayName("prod profile should not allow localhost when APP_ALLOWED_ORIGINS is unset")
    void applicationDefaultAddsNoLocalOriginsInProd() throws IOException {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("src/main/resources/application.yml"))
                .forEach(environment.getPropertySources()::addLast);
        AllowedOriginResolver resolver = new AllowedOriginResolver(
                environment,
                environment.getProperty("app.allowed-origins"),
                false);

        assertThat(resolver.resolve())
                .containsExactly("https://www.begabaseball.xyz", "https://begabaseball.xyz");
    }
}
