package com.example.leaderboard.service;

import com.example.common.config.CacheConfig;
import com.example.leaderboard.repository.UserScoreRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Session;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

/**
 * 주간·월간·시즌 점수 재계산.
 *
 * 기간 경계는 KST 기준이다: 주간은 월요일 00:00, 월간은 1일 00:00, 시즌은 1월 1일 00:00.
 * 점수는 경기일이 아니라 정산 시각(score_events.created_at)으로 귀속된다.
 */
@Service
@Slf4j
public class PeriodScoreRecalculationService {

    static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final UserScoreRepository userScoreRepository;

    @PersistenceContext
    private EntityManager entityManager;

    public PeriodScoreRecalculationService(UserScoreRepository userScoreRepository) {
        this.userScoreRepository = userScoreRepository;
    }

    @Transactional(transactionManager = "transactionManager")
    @Caching(evict = {
        @CacheEvict(value = CacheConfig.USER_RANK, allEntries = true),
        @CacheEvict(value = CacheConfig.USER_STATS, allEntries = true)
    })
    public int recalculate(Instant now) {
        // score_events.created_at 은 JVM 기본 시간대(Asia/Seoul)의 벽시계 시각이다.
        LocalDate today = LocalDate.ofInstant(now, SEOUL_ZONE);
        LocalDateTime weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay();
        LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();
        LocalDateTime seasonStart = today.withDayOfYear(1).atStartOfDay();

        lockUserScores();
        int updated = userScoreRepository.recalculatePeriodScores(weekStart, monthStart, seasonStart);
        log.info("Recalculated period scores for {} users (week>={}, month>={}, season>={})",
                updated, weekStart, monthStart, seasonStart);
        return updated;
    }

    /**
     * 진행 중인 점수 지급 트랜잭션이 끝날 때까지 기다리고, 커밋 전까지 새 지급을 막는다.
     * ScoringService 의 SELECT ... FOR UPDATE 와 충돌하며 일반 조회는 막지 않는다.
     * 뒤이은 UPDATE 는 새 스냅샷을 쓰므로 방금 커밋된 이벤트도 합산한다.
     */
    private void lockUserScores() {
        entityManager.unwrap(Session.class).doWork(connection -> {
            // H2(local·test) 는 테이블 잠금 문법을 지원하지 않는다.
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                return;
            }
            try (Statement statement = connection.createStatement()) {
                statement.execute("LOCK TABLE user_scores IN EXCLUSIVE MODE");
            }
        });
    }
}
