package com.example.common.config;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class AllowedOriginResolver {

    private static final Logger log = LoggerFactory.getLogger(AllowedOriginResolver.class);

    static final List<String> DEV_LOCAL_DEFAULT_ALLOWED_ORIGINS = List.of(
            "http://localhost",
            "http://localhost:5176",
            "http://localhost:5177",
            "http://localhost:8080",
            "http://host.docker.internal",
            "http://host.docker.internal:5176",
            "http://host.docker.internal:5177",
            "http://host.docker.internal:8080",
            "http://127.0.0.1",
            "http://127.0.0.1:5176",
            "http://127.0.0.1:5177",
            "http://127.0.0.1:8080",
            "http://[::1]");

    static final List<String> PROD_ALLOWED_ORIGINS = List.of(
            "https://www.begabaseball.xyz",
            "https://begabaseball.xyz");

    /** prod 에서 허용하는 와일드카드 형태: 맨 앞 "*." 하위 도메인, 그리고/또는 끝의 ":*" 포트. */
    private static final Pattern SCOPED_WILDCARD_ORIGIN = Pattern.compile(
            "https?://(?<subdomain>\\*\\.)?(?<host>[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*)(?::(?:\\d+|\\*))?");

    /** 누구나 하위 도메인을 만들 수 있는 접미사. 바로 아래에 "*." 를 붙일 수 없다. */
    private static final Set<String> SHARED_DOMAIN_SUFFIXES = Set.of(
            "co.kr", "or.kr", "pages.dev", "workers.dev", "vercel.app", "netlify.app", "github.io");

    private final Environment environment;
    private final String configuredAllowedOrigins;
    private final boolean allowPreviewOrigins;

    public AllowedOriginResolver(
            Environment environment,
            @Value("${app.allowed-origins:}") String configuredAllowedOrigins,
            @Value("${app.allow-preview-origins:false}") boolean allowPreviewOrigins) {
        this.environment = environment;
        this.configuredAllowedOrigins = configuredAllowedOrigins;
        this.allowPreviewOrigins = allowPreviewOrigins;
    }

    public List<String> resolve() {
        List<String> configuredOrigins = parseOrigins(configuredAllowedOrigins);
        log.info("AllowedOriginResolver: raw='{}', parsed={}, isProd={}, isDev={}",
                configuredAllowedOrigins, configuredOrigins, isProdProfile(), isDevOrLocalProfile());

        if (isProdProfile()) {
            LinkedHashSet<String> merged = new LinkedHashSet<>(PROD_ALLOWED_ORIGINS);
            List<String> scopedOrigins = filterBroadWildcardOrigins(configuredOrigins);
            if (allowPreviewOrigins) {
                merged.addAll(scopedOrigins);
            } else {
                merged.addAll(filterDisallowedPreviewOrigins(scopedOrigins));
            }
            List<String> result = List.copyOf(merged);
            log.info("AllowedOriginResolver: prod resolved origins={}", result);
            return result;
        }

        if (isDevOrLocalProfile()) {
            LinkedHashSet<String> merged = new LinkedHashSet<>(DEV_LOCAL_DEFAULT_ALLOWED_ORIGINS);
            merged.addAll(configuredOrigins);
            return List.copyOf(merged);
        }

        if (!configuredOrigins.isEmpty()) {
            return List.copyOf(new LinkedHashSet<>(configuredOrigins));
        }

        return DEV_LOCAL_DEFAULT_ALLOWED_ORIGINS;
    }

    private static List<String> filterBroadWildcardOrigins(List<String> origins) {
        return origins.stream()
                .filter(origin -> {
                    boolean allowed = !origin.contains("*") || isScopedWildcard(origin);
                    if (!allowed) {
                        log.warn("AllowedOriginResolver: ignoring broad wildcard origin in prod: '{}'", origin);
                    }
                    return allowed;
                })
                .toList();
    }

    private static boolean isScopedWildcard(String origin) {
        Matcher matcher = SCOPED_WILDCARD_ORIGIN.matcher(origin);
        if (!matcher.matches()) {
            return false;
        }
        if (matcher.group("subdomain") == null) {
            return true;
        }
        String host = matcher.group("host").toLowerCase(Locale.ROOT);
        return host.contains(".") && !SHARED_DOMAIN_SUFFIXES.contains(host);
    }

    private static List<String> filterDisallowedPreviewOrigins(List<String> origins) {
        return origins.stream()
                .filter(origin -> !origin.contains(".pages.dev"))
                .toList();
    }

    boolean isDevOrLocalProfile() {
        return Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "dev".equalsIgnoreCase(profile) || "local".equalsIgnoreCase(profile));
    }

    boolean isProdProfile() {
        return Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> "prod".equalsIgnoreCase(profile));
    }

    static List<String> parseOrigins(String rawOrigins) {
        return Arrays.stream(rawOrigins == null ? new String[0] : rawOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .filter(origin -> !origin.equals("*"))
                .toList();
    }
}
