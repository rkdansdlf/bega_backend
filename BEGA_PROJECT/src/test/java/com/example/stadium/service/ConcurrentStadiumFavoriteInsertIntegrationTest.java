package com.example.stadium.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.stadium.favorite.entity.UserStadiumFavorite;
import com.example.stadium.favorite.repository.UserStadiumFavoriteRepository;
import com.example.stadium.repository.PlaceRepository;
import com.example.stadium.repository.StadiumRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Import(StadiumService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:concurrent_stadium_favorite;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ConcurrentStadiumFavoriteInsertIntegrationTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Autowired
    private StadiumService stadiumService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserStadiumFavoriteRepository favoriteRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private StadiumRepository stadiumRepository;

    @MockitoBean
    private PlaceRepository placeRepository;

    private final ExecutorService executor = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void concurrentAddForSameUserIsIdempotent() throws Exception {
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@favorite" + UUID.randomUUID().toString().substring(0, 6))
                .name("Synthetic favorite user")
                .email(UUID.randomUUID() + "@synthetic.test")
                .role("ROLE_USER")
                .password(null)
                .build());
        CountDownLatch firstUserLockAcquired = new CountDownLatch(1);
        CountDownLatch releaseFirstTransaction = new CountDownLatch(1);
        CountDownLatch secondRequestStarted = new CountDownLatch(1);
        AtomicInteger secondSessionId = new AtomicInteger(-1);

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        Future<?> first = executor.submit(() -> transaction.execute(status -> {
            userRepository.findByIdForWrite(user.getId());
            firstUserLockAcquired.countDown();
            await(releaseFirstTransaction);
            stadiumService.addFavorite(user.getId(), "JAMSIL");
            return null;
        }));
        assertThat(firstUserLockAcquired.await(5, TimeUnit.SECONDS)).isTrue();

        Future<?> second = executor.submit(() -> transaction.execute(status -> {
            secondSessionId.set(jdbcTemplate.queryForObject("SELECT SESSION_ID()", Integer.class));
            secondRequestStarted.countDown();
            stadiumService.addFavorite(user.getId(), "JAMSIL");
            return null;
        }));
        try {
            assertThat(secondRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();
            awaitDatabaseLockWait(secondSessionId.get());
            assertThat(second.isDone()).isFalse();
        } finally {
            releaseFirstTransaction.countDown();
        }
        first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        second.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(favoriteRepository.findByUserId(user.getId()))
                .extracting(UserStadiumFavorite::getStadiumId)
                .containsExactly("JAMSIL");
    }

    @Test
    void removeFavoriteUsesPrimaryApplicationTransactionManager() {
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@remove" + UUID.randomUUID().toString().substring(0, 6))
                .name("Synthetic favorite removal user")
                .email(UUID.randomUUID() + "@synthetic.test")
                .role("ROLE_USER")
                .password(null)
                .build());
        favoriteRepository.saveAndFlush(new UserStadiumFavorite(user.getId(), "JAMSIL"));

        stadiumService.removeFavorite(user.getId(), "JAMSIL");

        assertThat(favoriteRepository.existsByUserIdAndStadiumId(user.getId(), "JAMSIL")).isFalse();
    }

    private void awaitDatabaseLockWait(int sessionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Integer blockedSessionCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM INFORMATION_SCHEMA.SESSIONS
                    WHERE SESSION_ID = ? AND BLOCKER_ID IS NOT NULL
                    """, Integer.class, sessionId);
            if (blockedSessionCount != null && blockedSessionCount > 0) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Contending favorite request never waited on a database lock");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out while coordinating concurrent favorite requests");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while coordinating concurrent favorite requests", exception);
        }
    }
}
