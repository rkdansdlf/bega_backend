package com.example.leaderboard.service;

import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.leaderboard.dto.ScoreResultDto;
import com.example.leaderboard.repository.LegacyPerfectDayDateRepository;
import com.example.leaderboard.repository.ScoreEventRepository;
import com.example.prediction.PredictionRepository;
import com.example.prediction.Prediction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 게임 결과 점수 처리 서비스
 * 종료된 게임의 예측 결과를 처리하고 점수를 부여합니다.
 *
 * 트랜잭션 정책:
 * - 점수/예측 결과 반영은 primary(transactionManager) 기준으로 처리
 * - 경기 조회(GameRepository)는 kboGameTransactionManager 경로의 read 전용 호출
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GameResultScoringService {

    private final GameRepository gameRepository;
    private final PredictionRepository predictionRepository;
    private final ScoreEventRepository scoreEventRepository;
    private final ScoringService scoringService;
    private final GameResultSettlementBaselineService settlementBaselineService;
    private final LegacyPerfectDayDateRepository legacyPerfectDayDateRepository;

    /**
     * 특정 게임의 모든 예측 결과 처리
     * 게임 종료 시 호출됩니다.
     *
     * @param gameId 게임 ID
     * @return 처리된 예측 수
     */
    @Transactional(transactionManager = "transactionManager")
    public int processGameResult(String gameId) {
        if (!settlementBaselineService.prepareForScoring()) {
            log.info("Skipping game result scoring while settlement baseline is being prepared.");
            return 0;
        }

        // 게임 조회
        GameEntity game = gameRepository.findByGameId(gameId)
                .orElseThrow(() -> new IllegalArgumentException("게임을 찾을 수 없습니다: " + gameId));

        return processGameResult(game, true);
    }

    /**
     * 특정 날짜의 종료된 모든 게임 처리
     * 스케줄러에서 호출됩니다.
     *
     * @param date 처리할 날짜
     * @return 처리된 게임 수
     */
    @Transactional(transactionManager = "transactionManager")
    public int processGamesForDate(LocalDate date) {
        if (!settlementBaselineService.prepareForScoring()) {
            log.info("Skipping game result scoring while settlement baseline is being prepared.");
            return 0;
        }

        List<GameEntity> eligibleGames = gameRepository.findByGameDate(date).stream()
                .filter(this::isScorableGame)
                .toList();
        List<GameEntity> finishedGames = eligibleGames.stream()
                .filter(SettlementGameReadiness::isReady)
                .toList();

        if (finishedGames.isEmpty()) {
            log.info("No finished games found for date {}.", date);
            return 0;
        }

        int totalProcessed = 0;
        for (GameEntity game : finishedGames) {
            try {
                int processed = processGameResult(game, false);
                totalProcessed += processed;
            } catch (Exception e) {
                log.error("Failed to process game {}: {}", game.getGameId(), e.getMessage());
            }
        }

        log.info("Processed {} finished games for date {}.", finishedGames.size(), date);
        checkPerfectDay(eligibleGames);
        return totalProcessed;
    }

    @Transactional(transactionManager = "transactionManager")
    public int processPendingGames() {
        if (!settlementBaselineService.prepareForScoring()) {
            log.info("Skipping pending game scan while settlement baseline is being prepared.");
            return 0;
        }

        List<String> pendingGameIds = settlementBaselineService.reserveNextPendingGameBatch();
        if (pendingGameIds.isEmpty()) {
            return 0;
        }

        Map<String, GameEntity> gamesById = new HashMap<>();
        for (GameEntity game : gameRepository.findByGameIdIn(pendingGameIds)) {
            gamesById.put(game.getGameId(), game);
        }

        int processed = 0;
        for (String gameId : pendingGameIds) {
            GameEntity game = gamesById.get(gameId);
            if (game == null) {
                log.warn("MANUAL_BASEBALL_DATA_REQUIRED: pending prediction references missing internal game {}", gameId);
                continue;
            }
            if (SettlementGameReadiness.isReady(game) && isScorableGame(game)) {
                processed += processGameResult(game, true);
            } else if (SettlementGameReadiness.requiresManualReview(game)) {
                log.warn("MANUAL_BASEBALL_DATA_REQUIRED: operator must verify game {} status and both scores.", game.getGameId());
            } else if (!isCanonicalGame(game)) {
                log.warn(
                        "MANUAL_BASEBALL_DATA_REQUIRED: pending prediction references non-canonical internal game {}",
                        game.getGameId());
            }
        }
        return processed;
    }

    private int processGameResult(GameEntity game, boolean runPerfectDayCheck) {
        if (!isScorableGame(game)) {
            log.info("Skipping non-scorable game {} for scoring.", game.getGameId());
            return 0;
        }

        if (!SettlementGameReadiness.isReady(game)) {
            if (SettlementGameReadiness.requiresManualReview(game)) {
                log.warn("MANUAL_BASEBALL_DATA_REQUIRED: operator must verify game {} status and both scores.", game.getGameId());
            }
            log.warn("Game {} is not finished yet. Skipping score processing.", game.getGameId());
            return 0;
        }

        String winner = game.getWinner(); // "home", "away", or "draw"
        if (winner == null || winner.isBlank()) {
            log.warn("Game {} has no winner information. Skipping score processing.", game.getGameId());
            return 0;
        }

        // 이변 여부 확인 (약팀이 이긴 경우)
        boolean isUpset = isUpsetGame(game);

        // 해당 게임의 모든 예측 조회
        List<Prediction> predictions = predictionRepository.findByGameId(game.getGameId());

        if (predictions.isEmpty()) {
            log.info("No predictions found for game {}.", game.getGameId());
            if (runPerfectDayCheck) {
                checkPerfectDayForGame(game);
            }
            return 0;
        }

        Set<Long> processedPredictionIds = loadProcessedPredictionIds(
                predictions.stream().map(Prediction::getId).toList());

        int processedCount = 0;
        for (Prediction prediction : predictions) {
            if (prediction.getScoreSettlementStatus() != Prediction.ScoreSettlementStatus.PENDING) {
                continue;
            }

            // 이미 점수가 처리되었는지 확인
            if (isAlreadyProcessed(prediction.getId(), processedPredictionIds)) {
                predictionRepository.markExistingSettlement(
                        prediction.getId(),
                        LocalDateTime.now(),
                        Prediction.ScoreSettlementStatus.PENDING,
                        Prediction.ScoreSettlementStatus.SETTLED);
                log.debug("Prediction {} already processed for user {}.", prediction.getId(), prediction.getUserId());
                continue;
            }

            boolean isCorrect = prediction.getVotedTeam().equalsIgnoreCase(winner);

            try {
                ScoreResultDto result = scoringService.processPredictionResult(
                        prediction.getUserId(),
                        prediction.getId(),
                        game.getGameId(),
                        isCorrect,
                        isCorrect && isUpset);

                if (Boolean.TRUE.equals(result.getCorrect())) {
                    log.info("User {} earned {} points for game {} (streak: {})",
                            prediction.getUserId(), result.getTotalEarned(), game.getGameId(), result.getCurrentStreak());
                }

                processedCount++;
            } catch (Exception e) {
                log.error("Failed to process prediction {} for user {}: {}",
                        prediction.getId(), prediction.getUserId(), e.getMessage());
            }
        }

        log.info("Processed {} predictions for game {}.", processedCount, game.getGameId());

        if (runPerfectDayCheck) {
            checkPerfectDayForGame(game);
        }

        return processedCount;
    }

    /**
     * 퍼펙트 데이 체크
     * 하루의 모든 경기를 맞힌 사용자에게 보너스 부여
     */
    private void checkPerfectDay(List<GameEntity> gamesForDate) {
        if (gamesForDate == null || gamesForDate.isEmpty()) {
            return;
        }

        gamesForDate = gamesForDate.stream()
                .filter(game -> !SettlementGameReadiness.isExcludedFromPerfectDay(game))
                .toList();
        if (gamesForDate.stream().anyMatch(game -> !SettlementGameReadiness.isReady(game))) {
            return;
        }

        int totalGames = gamesForDate.size();
        if (totalGames < 3) {
            return;
        }

        LocalDate gameDate = gamesForDate.get(0).getGameDate();
        if (gameDate == null || legacyPerfectDayDateRepository.existsById(gameDate)) {
            return;
        }

        List<String> gameIds = gamesForDate.stream()
                .map(GameEntity::getGameId)
                .toList();
        List<Prediction> predictions = predictionRepository.findByGameIdIn(gameIds);
        if (predictions.isEmpty()) {
            return;
        }

        Map<String, String> winnerByGameId = gamesForDate.stream()
                .filter(game -> game.getWinner() != null && !game.getWinner().isBlank())
                .collect(java.util.stream.Collectors.toMap(
                        GameEntity::getGameId,
                        GameEntity::getWinner,
                        (left, right) -> left));

        Set<Long> allUsers = new HashSet<>();
        Map<Long, Integer> userCorrectCount = new HashMap<>();
        Set<String> gameIdSet = new HashSet<>(gameIds);

        for (Prediction prediction : predictions) {
            if (!gameIdSet.contains(prediction.getGameId())) {
                continue;
            }
            String winner = winnerByGameId.get(prediction.getGameId());
            if (winner == null || winner.isBlank()) {
                continue;
            }
            allUsers.add(prediction.getUserId());

            if (prediction.getVotedTeam().equalsIgnoreCase(winner)) {
                userCorrectCount.merge(prediction.getUserId(), 1, Integer::sum);
            }
        }

        // 퍼펙트 데이 달성 사용자 확인
        for (Long userId : allUsers) {
            int correctCount = userCorrectCount.getOrDefault(userId, 0);
            if (correctCount == totalGames) {
                try {
                    scoringService.processPerfectDay(userId, gameDate, totalGames);
                } catch (Exception e) {
                    log.error("Failed to process perfect day for user {}: {}", userId, e.getMessage());
                }
            }
        }
    }

    private void checkPerfectDayForGame(GameEntity game) {
        if (game.getGameDate() == null) {
            return;
        }
        checkPerfectDay(gameRepository.findByGameDate(game.getGameDate()).stream()
                .filter(g -> !g.isDummyGame())
                .filter(this::isCanonicalGame)
                .toList());
    }

    /**
     * 이변 게임인지 확인
     * 간단한 로직: 원정팀이 이기면 이변으로 처리 (추후 개선 가능)
     */
    private boolean isUpsetGame(GameEntity game) {
        // 실제로는 양 팀의 순위나 최근 성적을 비교해야 함
        // 현재는 단순히 away 팀이 이기면 이변으로 처리
        return "away".equalsIgnoreCase(game.getWinner());
    }

    /**
     * 이미 점수가 처리되었는지 확인
     */
    private Set<Long> loadProcessedPredictionIds(List<Long> predictionIds) {
        if (predictionIds == null || predictionIds.isEmpty()) {
            return Collections.emptySet();
        }

        return new HashSet<>(scoreEventRepository.findProcessedPredictionIdsByPredictionIdIn(predictionIds));
    }

    private boolean isAlreadyProcessed(Long predictionId, Set<Long> processedPredictionIds) {
        return processedPredictionIds.contains(predictionId);
    }

    private boolean isCanonicalGame(GameEntity game) {
        if (game == null) {
            return false;
        }
        return KboTeamCodePolicy.isCanonicalTeamCode(game.getHomeTeam())
                && KboTeamCodePolicy.isCanonicalTeamCode(game.getAwayTeam());
    }

    private boolean isScorableGame(GameEntity game) {
        return !game.isDummyGame() && isCanonicalGame(game);
    }
}
