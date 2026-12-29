package com.example.leaderboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.UserScoreRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 점수 지급과 재계산이 겹쳐도 점수가 사라지지 않는지 실제 PostgreSQL 로 확인한다.
 * 버려도 되는 DB 에서만 실행할 것 (스키마를 create-drop 한다).
 */
@EnabledIfEnvironmentVariable(named = "PERIOD_SCORE_PG_URL", matches = ".+")
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PeriodScoreRecalculationService.class, ScoringService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PeriodScoreLockPostgresTest {

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("PERIOD_SCORE_PG_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("PERIOD_SCORE_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("PERIOD_SCORE_PG_PASSWORD"));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @Autowired
    private PeriodScoreRecalculationService recalculationService;

    @Autowired
    private ScoringService scoringService;

    @MockitoBean
    private AchievementService achievementService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserScoreRepository userScoreRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("재계산은 진행 중인 점수 지급의 커밋을 기다려 그 점수를 합산한다")
    void recalculationWaitsForInFlightScoring() throws Exception {
        Long userId = userRepository.save(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@locker")
                .name("locker")
                .email("locker@example.test")
                .role("ROLE_USER")
                .createdAt(LocalDateTime.now())
                .build()).getId();
        userScoreRepository.save(UserScore.createForUser(userId));

        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CompletableFuture<Integer> recalculation = transaction.execute(status -> {
            scoringService.processSeatViewReward(userId, 1L, "잠실야구장");
            CompletableFuture<Integer> running =
                    CompletableFuture.supplyAsync(() -> recalculationService.recalculate(Instant.now()));
            assertThatThrownBy(() -> running.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            return running;
        });

        assertThat(recalculation.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        UserScore score = userScoreRepository.findByUserId(userId).orElseThrow();
        assertThat(score.getWeeklyScore()).isEqualTo(100L);
        assertThat(score.getTotalScore()).isEqualTo(100L);
    }
}
