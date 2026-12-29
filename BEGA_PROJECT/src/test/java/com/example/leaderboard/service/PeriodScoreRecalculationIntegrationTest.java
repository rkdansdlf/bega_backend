package com.example.leaderboard.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.leaderboard.entity.ScoreEvent;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.ScoreEventRepository;
import com.example.leaderboard.repository.UserScoreRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@Import(PeriodScoreRecalculationService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:period_score;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false"
})
class PeriodScoreRecalculationIntegrationTest {

    @Autowired
    private PeriodScoreRecalculationService service;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserScoreRepository userScoreRepository;

    @Autowired
    private ScoreEventRepository scoreEventRepository;

    @Autowired
    private EntityManager entityManager;

    private Long userId;

    @BeforeEach
    void setUp() {
        userId = persistUser("scorer");
        persistStaleScore(userId);
    }

    @Test
    @DisplayName("주간 경계는 KST 월요일 00:00 이다")
    void weekStartsOnMondayMidnightKst() {
        event(userId, 100, "2026-12-13T23:59:59");
        event(userId, 200, "2026-12-14T00:00:00");

        recalculateAt("2026-12-16T12:00:00+09:00");

        assertScores(userId, 200, 300, 300);
    }

    @Test
    @DisplayName("UTC 로는 일요일이어도 KST 월요일 새벽이면 새 주다")
    void boundaryFollowsKstNotUtc() {
        event(userId, 100, "2026-12-13T12:00:00");

        recalculateAt("2026-12-13T15:00:05Z");

        assertScores(userId, 0, 100, 100);
    }

    @Test
    @DisplayName("해가 바뀌면 월간·시즌은 초기화되고 주간은 월요일까지 이어지며 누적값은 유지된다")
    void monthAndSeasonResetAtNewYear() {
        event(userId, 100, "2026-12-31T23:59:59");
        event(userId, 50, "2027-01-01T00:00:00");

        recalculateAt("2027-01-01T00:00:05+09:00");

        assertScores(userId, 150, 50, 50);
        UserScore score = userScoreRepository.findByUserId(userId).orElseThrow();
        assertThat(score.getTotalScore()).isEqualTo(9_999L);
        assertThat(score.getExperiencePoints()).isEqualTo(9_999L);
    }

    @Test
    @DisplayName("반복 실행해도 결과가 같고 이벤트가 없는 사용자는 0이 된다")
    void recalculationIsIdempotent() {
        Long idleUserId = persistUser("idle");
        persistStaleScore(idleUserId);
        event(userId, 100, "2026-12-15T10:00:00");

        recalculateAt("2026-12-16T12:00:00+09:00");
        recalculateAt("2026-12-16T12:00:00+09:00");

        assertScores(userId, 100, 100, 100);
        assertScores(idleUserId, 0, 0, 0);
    }

    private void recalculateAt(String instant) {
        service.recalculate(OffsetDateTime.parse(instant).toInstant());
    }

    private void assertScores(Long id, long weekly, long monthly, long season) {
        UserScore score = userScoreRepository.findByUserId(id).orElseThrow();
        assertThat(score.getWeeklyScore()).isEqualTo(weekly);
        assertThat(score.getMonthlyScore()).isEqualTo(monthly);
        assertThat(score.getSeasonScore()).isEqualTo(season);
    }

    private Long persistUser(String handle) {
        return userRepository.save(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@" + handle)
                .name(handle)
                .email(handle + "@example.test")
                .role("ROLE_USER")
                .createdAt(LocalDateTime.of(2026, 1, 1, 0, 0))
                .build()).getId();
    }

    private void persistStaleScore(Long id) {
        userScoreRepository.save(UserScore.builder()
                .userId(id)
                .totalScore(9_999L)
                .seasonScore(9_999L)
                .monthlyScore(9_999L)
                .weeklyScore(9_999L)
                .experiencePoints(9_999L)
                .build());
    }

    private void event(Long id, int points, String createdAt) {
        ScoreEvent event = scoreEventRepository.saveAndFlush(ScoreEvent.builder()
                .userId(id)
                .eventType(ScoreEvent.EventType.CORRECT_PREDICTION)
                .baseScore(points)
                .finalScore(points)
                .build());
        // created_at 은 auditing 이 채우고 updatable=false 라 SQL 로 고정한다.
        entityManager.createNativeQuery("UPDATE score_events SET created_at = :at WHERE id = :id")
                .setParameter("at", LocalDateTime.parse(createdAt))
                .setParameter("id", event.getId())
                .executeUpdate();
    }
}
