package com.example.common.config;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Regression guard for the L2 (Redis) cache read path.
 *
 * <p>The first request misses every cache and writes the Redis entry. The local Caffeine (L1) layer is then
 * cleared, so the second request must be served from Redis and deserialize it. Before the serializer fix this
 * path threw {@code MismatchedInputException} and returned a 500.
 *
 * <p>Needs a {@code redis-server} binary on PATH, the same requirement as the OAuth2 state Redis test. Locally
 * the class is skipped when the binary is missing. In CI a missing binary fails the build.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(RedisCacheRoundTripIntegrationTest.RealRedisConnectionConfig.class)
@TestPropertySource(properties = {
        "spring.profiles.active=test",
        "spring.jwt.secret=test-jwt-secret-64-characters-long-for-hs512-signature-tests-key-1234567890",
        "spring.jwt.refresh-expiration=86400000",
        "spring.datasource.url=jdbc:h2:mem:redis_cache_roundtrip;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "spring.jpa.open-in-view=false",
        "jobrunr.background-job-server.enabled=false",
        "jobrunr.dashboard.enabled=false",
        "storage.type=oci",
        "oci.s3.endpoint=http://localhost:4566",
        "oci.s3.access-key=test-access-key",
        "oci.s3.secret-key=test-secret-key",
        "oci.s3.bucket=test-bucket",
        "oci.s3.region=ap-seoul-1",
        "app.allowed-origins=https://www.begabaseball.xyz"
})
class RedisCacheRoundTripIntegrationTest {

    private static final String SCHEDULE_DATE = "2026-04-01";

    private static Process redisProcess;
    private static Path redisDirectory;
    private static int redisPort;

    @Autowired private MockMvc mockMvc;
    @Autowired private TeamRepository teamRepository;
    @Autowired @Qualifier("caffeineCacheManager") private CacheManager caffeineCacheManager;

    @BeforeAll
    static void startRedis() throws Exception {
        boolean available = redisServerAvailable();
        if (!available && System.getenv("CI") != null) {
            fail("redis-server is required in CI for the Redis cache round-trip test");
        }
        assumeTrue(available, "redis-server is required for this integration test");

        redisPort = findFreePort();
        redisDirectory = Files.createTempDirectory("redis-cache-roundtrip");
        redisProcess = new ProcessBuilder(
                "redis-server",
                "--bind", "127.0.0.1",
                "--port", Integer.toString(redisPort),
                "--protected-mode", "yes",
                "--save", "",
                "--appendonly", "no",
                "--dir", redisDirectory.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        awaitRedis(redisPort, redisProcess);
    }

    @AfterAll
    static void stopRedis() {
        if (redisProcess != null) {
            redisProcess.destroyForcibly();
        }
    }

    /**
     * The shared {@code TestRedisConfiguration} registers a Mockito {@code RedisConnectionFactory} in every
     * {@code @SpringBootTest} context, and that mock returns a null connection. This {@code @Primary} factory
     * points the production cache beans at the redis-server started for this class.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class RealRedisConnectionConfig {
        @Bean
        @Primary
        RedisConnectionFactory realRedisConnectionFactory() {
            LettuceConnectionFactory factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration("127.0.0.1", redisPort));
            factory.afterPropertiesSet();
            return factory;
        }
    }

    @Test
    void teamsEndpointServesRedisHitAfterLocalCacheIsCleared() throws Exception {
        seedActiveTeam();

        mockMvc.perform(get("/api/teams")).andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
        clearLocalCaches();
        mockMvc.perform(get("/api/teams")).andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
    }

    @Test
    void scheduleEndpointServesRedisHitAfterLocalCacheIsCleared() throws Exception {
        String path = "/api/kbo/schedule?date=" + SCHEDULE_DATE;

        mockMvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
        clearLocalCaches();
        mockMvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
    }

    private void seedActiveTeam() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        teamRepository.saveAndFlush(TeamEntity.builder()
                .teamId("RC" + suffix)
                .teamName("Redis Cache Team " + suffix)
                .teamShortName("RC" + suffix)
                .city("Synthetic")
                .build());
    }

    private void clearLocalCaches() {
        caffeineCacheManager.getCacheNames().forEach(name -> {
            var cache = caffeineCacheManager.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        });
    }

    private static boolean redisServerAvailable() {
        try {
            Process probe = new ProcessBuilder("redis-server", "--version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return probe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && probe.exitValue() == 0;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void awaitRedis(int port, Process process) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("redis-server exited during startup");
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException notReadyYet) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("redis-server did not accept connections on port " + port);
    }
}
