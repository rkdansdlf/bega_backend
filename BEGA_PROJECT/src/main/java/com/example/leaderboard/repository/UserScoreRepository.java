package com.example.leaderboard.repository;

import com.example.leaderboard.entity.UserScore;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface UserScoreRepository extends JpaRepository<UserScore, Long> {

    interface ScoreRankSnapshot {
        Long getTotalRank();

        Long getSeasonRank();

        Long getMonthlyRank();

        Long getWeeklyRank();
    }

    Optional<UserScore> findByUserId(Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT us FROM UserScore us WHERE us.userId = :userId")
    Optional<UserScore> findByUserIdForUpdate(@Param("userId") Long userId);

    /**
     * 기간 점수를 score_events 원장의 합계로 다시 쓴다. 여러 번 실행해도 결과가 같다.
     * total_score 와 experience_points 는 건드리지 않는다.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(
            value = """
                    UPDATE user_scores SET
                        weekly_score = (SELECT COALESCE(SUM(e.final_score), 0) FROM score_events e
                                        WHERE e.user_id = user_scores.user_id AND e.created_at >= :weekStart),
                        monthly_score = (SELECT COALESCE(SUM(e.final_score), 0) FROM score_events e
                                         WHERE e.user_id = user_scores.user_id AND e.created_at >= :monthStart),
                        season_score = (SELECT COALESCE(SUM(e.final_score), 0) FROM score_events e
                                        WHERE e.user_id = user_scores.user_id AND e.created_at >= :seasonStart)
                    """,
            nativeQuery = true)
    int recalculatePeriodScores(
            @Param("weekStart") LocalDateTime weekStart,
            @Param("monthStart") LocalDateTime monthStart,
            @Param("seasonStart") LocalDateTime seasonStart);

    // ============================================
    // LEADERBOARD QUERIES (TOTAL SCORE)
    // ============================================

    @Query(
            value = """
                    SELECT us
                    FROM UserScore us
                    JOIN UserEntity u ON u.id = us.userId
                    WHERE
                    """ + LeaderboardVisibilityQueries.VISIBLE_USER_PREDICATE,
            countQuery = """
                    SELECT COUNT(us)
                    FROM UserScore us
                    JOIN UserEntity u ON u.id = us.userId
                    WHERE
                    """ + LeaderboardVisibilityQueries.VISIBLE_USER_PREDICATE)
    Page<UserScore> findVisibleLeaderboard(
            @Param("viewerId") Long viewerId,
            Pageable pageable);

    // ============================================
    // HOT STREAKS
    // ============================================

    @Query("""
            SELECT us
            FROM UserScore us
            JOIN UserEntity u ON u.id = us.userId
            WHERE us.currentStreak >= :minStreak
              AND
            """ + LeaderboardVisibilityQueries.VISIBLE_USER_PREDICATE + """
            ORDER BY us.currentStreak DESC, us.userId ASC
            """)
    List<UserScore> findVisibleHotStreaks(
            @Param("minStreak") int minStreak,
            @Param("viewerId") Long viewerId,
            Pageable pageable);

    @Query("SELECT us FROM UserScore us WHERE us.currentStreak >= 3 ORDER BY us.currentStreak DESC")
    List<UserScore> findTopStreakers(Pageable pageable);

    // ============================================
    // RANKING QUERIES
    // ============================================

    @Query("SELECT COUNT(us) + 1 FROM UserScore us WHERE us.totalScore > :score")
    Long findTotalRankByScore(@Param("score") Long score);

    @Query("SELECT COUNT(us) + 1 FROM UserScore us WHERE us.seasonScore > :score")
    Long findSeasonRankByScore(@Param("score") Long score);

    @Query("SELECT COUNT(us) + 1 FROM UserScore us WHERE us.monthlyScore > :score")
    Long findMonthlyRankByScore(@Param("score") Long score);

    @Query("SELECT COUNT(us) + 1 FROM UserScore us WHERE us.weeklyScore > :score")
    Long findWeeklyRankByScore(@Param("score") Long score);

    @Query(value = """
            SELECT
                (SELECT COUNT(*) + 1 FROM user_scores us WHERE us.total_score > :totalScore) AS totalRank,
                (SELECT COUNT(*) + 1 FROM user_scores us WHERE us.season_score > :seasonScore) AS seasonRank,
                (SELECT COUNT(*) + 1 FROM user_scores us WHERE us.monthly_score > :monthlyScore) AS monthlyRank,
                (SELECT COUNT(*) + 1 FROM user_scores us WHERE us.weekly_score > :weeklyScore) AS weeklyRank
            FROM (SELECT 1 AS dummy) rank_source
            """, nativeQuery = true)
    ScoreRankSnapshot findRanksByScores(
            @Param("totalScore") Long totalScore,
            @Param("seasonScore") Long seasonScore,
            @Param("monthlyScore") Long monthlyScore,
            @Param("weeklyScore") Long weeklyScore);

    // ============================================
    // STATISTICS
    // ============================================

    @Query("SELECT COUNT(us) FROM UserScore us")
    Long countTotalUsers();

    @Query("SELECT us FROM UserScore us WHERE us.userLevel >= :level ORDER BY us.userLevel DESC, us.experiencePoints DESC")
    List<UserScore> findByLevelGreaterThanEqual(@Param("level") int level, Pageable pageable);

    @Query("SELECT AVG(us.totalScore) FROM UserScore us")
    Double findAverageScore();

    // ============================================
    // LEVEL DISTRIBUTION
    // ============================================

    @Query("SELECT CASE " +
            "  WHEN us.userLevel BETWEEN 1 AND 10 THEN 'ROOKIE' " +
            "  WHEN us.userLevel BETWEEN 11 AND 30 THEN 'MINOR_LEAGUER' " +
            "  WHEN us.userLevel BETWEEN 31 AND 60 THEN 'MAJOR_LEAGUER' " +
            "  ELSE 'HALL_OF_FAME' " +
            "END, COUNT(us) " +
            "FROM UserScore us " +
            "GROUP BY CASE " +
            "  WHEN us.userLevel BETWEEN 1 AND 10 THEN 'ROOKIE' " +
            "  WHEN us.userLevel BETWEEN 11 AND 30 THEN 'MINOR_LEAGUER' " +
            "  WHEN us.userLevel BETWEEN 31 AND 60 THEN 'MAJOR_LEAGUER' " +
            "  ELSE 'HALL_OF_FAME' " +
            "END")
    List<Object[]> countByRankTier();
}
