package com.example.prediction;

import com.example.common.config.CacheConfig;
import com.example.common.exception.NotFoundBusinessException;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.entity.GameInningScoreEntity;
import com.example.kbo.entity.GameMetadataEntity;
import com.example.kbo.entity.GameSummaryEntity;
import com.example.kbo.repository.GameDetailHeaderProjection;
import com.example.kbo.repository.GameInningScoreRepository;
import com.example.kbo.repository.GameMetadataRepository;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.GameSummaryRepository;
import com.example.kbo.util.GameStatusResolver;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Slf4j
public class GameSnapshotMaintenanceService {

    private static final String MATCH_NOT_FOUND_CODE = "MATCH_NOT_FOUND";
    private static final int MAX_INNING_SCORE_ROWS = 40;
    private static final long MAX_SNAPSHOT_SYNC_RANGE_DAYS = 31;

    private final GameRepository gameRepository;
    private final GameMetadataRepository gameMetadataRepository;
    private final GameInningScoreRepository gameInningScoreRepository;
    private final GameSummaryRepository gameSummaryRepository;
    private final BaseballDataIntegrityGuard baseballDataIntegrityGuard;
    private final CacheManager cacheManager;

    public GameSnapshotMaintenanceService(
            GameRepository gameRepository,
            GameMetadataRepository gameMetadataRepository,
            GameInningScoreRepository gameInningScoreRepository,
            GameSummaryRepository gameSummaryRepository,
            BaseballDataIntegrityGuard baseballDataIntegrityGuard,
            CacheManager cacheManager
    ) {
        this.gameRepository = gameRepository;
        this.gameMetadataRepository = gameMetadataRepository;
        this.gameInningScoreRepository = gameInningScoreRepository;
        this.gameSummaryRepository = gameSummaryRepository;
        this.baseballDataIntegrityGuard = baseballDataIntegrityGuard;
        this.cacheManager = cacheManager;
    }

    @Cacheable(value = CacheConfig.GAME_DETAIL, key = "#gameId")
    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public GameDetailDto getGameDetail(String gameId) {
        baseballDataIntegrityGuard.requireValidGame("prediction.game_detail", gameId);
        GameDetailHeaderProjection detailHeader = gameRepository.findGameDetailHeaderByGameId(gameId)
                .orElseThrow(() -> new NotFoundBusinessException(
                        MATCH_NOT_FOUND_CODE,
                        "경기 정보를 찾을 수 없습니다."));

        List<GameInningScoreEntity> rawInningScores = gameInningScoreRepository
                .findAllByGameIdOrderByInningAscTeamSideAsc(gameId);
        List<GameInningScoreEntity> inningScores = filterMeaningfulInningScores(
                gameId,
                rawInningScores,
                detailHeader.getHomeScore(),
                detailHeader.getAwayScore(),
                "game_detail"
        );

        List<GameSummaryEntity> summaries = gameSummaryRepository
                .findAllByGameIdOrderBySummaryTypeAscIdAsc(gameId);
        baseballDataIntegrityGuard.ensurePredictionGameSummaryRecords(
                "prediction.game_detail.summary",
                gameId,
                detailHeader.getGameDate(),
                detailHeader.getGameStatus(),
                detailHeader.getHomeScore(),
                detailHeader.getAwayScore(),
                summaries);

        return Objects.requireNonNull(GameDetailDto.from(detailHeader, inningScores, summaries));
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public int upsertInningScores(String gameId, List<GameInningScoreRequestDto> scores) {
        GameEntity game = gameRepository.findByGameId(gameId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 경기입니다: " + gameId));
        validateInningScoreRequests(scores);

        gameInningScoreRepository.deleteAllByGameId(gameId);

        List<GameInningScoreEntity> entities = scores.stream()
                .map(dto -> GameInningScoreEntity.builder()
                        .gameId(gameId)
                        .inning(dto.getInning())
                        .teamSide(dto.getTeamSide())
                        .teamCode(dto.getTeamCode())
                        .runs(dto.getRuns())
                        .isExtra(GameInningScoreSupport.normalizeIsExtraFlag(dto.getInning(), dto.getIsExtra()))
                        .createdAt(LocalDateTime.now())
                        .updatedAt(LocalDateTime.now())
                        .build())
                .collect(Collectors.toList());

        gameInningScoreRepository.saveAll(entities);
        synchronizeGameScoreSnapshot(game, scores);
        evictPredictionGameCachesAfterCommit(game);
        log.info("Upserted {} inning score records for gameId={}", entities.size(), gameId);
        return entities.size();
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameScoreSyncResultDto syncGameSnapshot(String gameId) {
        GameEntity game = gameRepository.findByGameId(gameId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 경기입니다: " + gameId));
        List<GameInningScoreEntity> rawInningScores = gameInningScoreRepository
                .findAllByGameIdOrderByInningAscTeamSideAsc(gameId);
        List<GameInningScoreEntity> inningScores = filterMeaningfulInningScores(
                gameId,
                rawInningScores,
                game.getHomeScore(),
                game.getAwayScore(),
                "sync_snapshot"
        );

        boolean usedInningScores = !inningScores.isEmpty();
        Integer homeScore;
        if (usedInningScores) {
            homeScore = inningScores.stream()
                    .filter(score -> "home".equalsIgnoreCase(score.getTeamSide()))
                    .mapToInt(score -> score.getRuns() == null ? 0 : score.getRuns())
                    .sum();
        } else {
            homeScore = game.getHomeScore();
        }

        Integer awayScore;
        if (usedInningScores) {
            awayScore = inningScores.stream()
                    .filter(score -> "away".equalsIgnoreCase(score.getTeamSide()))
                    .mapToInt(score -> score.getRuns() == null ? 0 : score.getRuns())
                    .sum();
        } else {
            awayScore = game.getAwayScore();
        }

        boolean canSync = homeScore != null && awayScore != null;
        if (canSync) {
            applyGameScoreSnapshot(game, homeScore, awayScore);
            gameRepository.saveAndFlush(game);
        }
        evictPredictionGameCachesAfterCommit(game);

        return new GameScoreSyncResultDto(
                game.getGameId(),
                game.getHomeScore(),
                game.getAwayScore(),
                game.getGameStatus(),
                inningScores.size(),
                canSync,
                usedInningScores,
                game.getWinningTeam(),
                game.getWinningScore()
        );
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameScoreSyncBatchResultDto syncGameSnapshotsByDateRange(LocalDate startDate, LocalDate endDate) {
        validateSnapshotDateRange(startDate, endDate);

        List<GameEntity> games = gameRepository.findAllByDateRange(startDate, endDate);
        List<GameScoreSyncResultDto> results = games.stream()
                .map(GameEntity::getGameId)
                .map(this::syncGameSnapshot)
                .collect(Collectors.toList());

        int syncedGames = (int) results.stream().filter(GameScoreSyncResultDto::synced).count();
        int skippedGames = results.size() - syncedGames;

        return new GameScoreSyncBatchResultDto(
                startDate,
                endDate,
                results.size(),
                syncedGames,
                skippedGames,
                results
        );
    }

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public GameStatusMismatchBatchResultDto findGameStatusMismatchesByDateRange(LocalDate startDate, LocalDate endDate) {
        validateSnapshotDateRange(startDate, endDate);

        List<GameEntity> games = gameRepository.findAllByDateRange(startDate, endDate);
        List<GameStatusMismatchDto> mismatches = new ArrayList<>();
        List<NonCanonicalGameDto> nonCanonicalGames = new ArrayList<>();

        for (GameEntity game : games) {
            if (!isCanonicalGame(game)) {
                NonCanonicalGameDto nonCanonicalGame = buildNonCanonicalGame(game);
                if (nonCanonicalGame != null) {
                    nonCanonicalGames.add(nonCanonicalGame);
                }
                continue;
            }

            GameStatusMismatchDto mismatch = buildStatusMismatch(game);
            if (mismatch != null) {
                mismatches.add(mismatch);
            }
        }

        return new GameStatusMismatchBatchResultDto(
                startDate,
                endDate,
                games.size(),
                mismatches.size(),
                mismatches,
                nonCanonicalGames.size(),
                nonCanonicalGames
        );
    }

    @Transactional(transactionManager = "kboGameTransactionManager")
    public GameStatusRepairBatchResultDto repairGameStatusMismatchesByDateRange(
            LocalDate startDate,
            LocalDate endDate,
            boolean dryRun
    ) {
        GameStatusMismatchBatchResultDto mismatchBatch = findGameStatusMismatchesByDateRange(startDate, endDate);
        List<GameScoreSyncResultDto> repairedGames = dryRun
                ? List.of()
                : mismatchBatch.mismatches().stream()
                .map(GameStatusMismatchDto::gameId)
                .map(this::syncGameSnapshot)
                .collect(Collectors.toList());

        return new GameStatusRepairBatchResultDto(
                mismatchBatch.startDate(),
                mismatchBatch.endDate(),
                dryRun,
                mismatchBatch.totalGames(),
                mismatchBatch.mismatchCount(),
                repairedGames.size(),
                mismatchBatch.mismatches(),
                repairedGames,
                mismatchBatch.nonCanonicalCount(),
                mismatchBatch.nonCanonicalGames()
        );
    }

    private NonCanonicalGameDto buildNonCanonicalGame(GameEntity game) {
        if (game == null || game.getGameId() == null) {
            return null;
        }

        List<String> reasons = new ArrayList<>();
        if (!KboTeamCodePolicy.isCanonicalTeamCode(game.getHomeTeam())) {
            reasons.add("non_canonical_home_team");
        }
        if (!KboTeamCodePolicy.isCanonicalTeamCode(game.getAwayTeam())) {
            reasons.add("non_canonical_away_team");
        }

        return new NonCanonicalGameDto(
                game.getGameId(),
                game.getGameDate(),
                resolveGameStartTime(game),
                game.getGameStatus(),
                game.getHomeTeam(),
                game.getAwayTeam(),
                game.getHomeScore(),
                game.getAwayScore(),
                reasons
        );
    }

    private GameStatusMismatchDto buildStatusMismatch(GameEntity game) {
        if (game == null || game.getGameId() == null) {
            return null;
        }

        LocalTime startTime = resolveGameStartTime(game);
        List<GameInningScoreEntity> rawInningScores = gameInningScoreRepository
                .findAllByGameIdOrderByInningAscTeamSideAsc(game.getGameId());
        List<GameInningScoreEntity> inningScores = filterMeaningfulInningScores(
                game.getGameId(),
                rawInningScores,
                game.getHomeScore(),
                game.getAwayScore(),
                "status_mismatch"
        );
        boolean hasKnownScore = game.getHomeScore() != null && game.getAwayScore() != null;
        boolean hasInningScores = !inningScores.isEmpty();
        String normalizedRawStatus = GameStatusResolver.resolveEffectiveStatus(
                game.getGameStatus(),
                game.getGameDate(),
                startTime,
                game.getHomeScore(),
                game.getAwayScore(),
                false
        );
        String effectiveStatus = GameStatusResolver.resolveEffectiveStatus(
                game.getGameStatus(),
                game.getGameDate(),
                startTime,
                game.getHomeScore(),
                game.getAwayScore(),
                hasKnownScore || hasInningScores
        );

        if (Objects.equals(normalizedRawStatus, effectiveStatus)) {
            return null;
        }

        List<String> reasons = new ArrayList<>();
        if (hasKnownScore) {
            reasons.add("score_present");
        }
        if (hasInningScores) {
            reasons.add("inning_scores_present");
        }

        return new GameStatusMismatchDto(
                game.getGameId(),
                game.getGameDate(),
                startTime,
                game.getGameStatus(),
                normalizedRawStatus,
                effectiveStatus,
                game.getHomeScore(),
                game.getAwayScore(),
                inningScores.size(),
                hasKnownScore,
                hasInningScores,
                reasons
        );
    }

    private void validateSnapshotDateRange(LocalDate startDate, LocalDate endDate) {
        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException("조회 날짜가 올바르지 않습니다.");
        }
        if (startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("시작일은 종료일보다 이전이어야 합니다.");
        }
        if (ChronoUnit.DAYS.between(startDate, endDate) >= MAX_SNAPSHOT_SYNC_RANGE_DAYS) {
            throw new IllegalArgumentException("한 번에 최대 31일까지만 동기화할 수 있습니다.");
        }
    }

    private void synchronizeGameScoreSnapshot(GameEntity game, List<GameInningScoreRequestDto> scores) {
        if (game == null || scores == null || scores.isEmpty()) {
            return;
        }

        int homeScore = scores.stream()
                .filter(score -> score != null && score.getRuns() != null)
                .filter(score -> "home".equalsIgnoreCase(score.getTeamSide()))
                .mapToInt(GameInningScoreRequestDto::getRuns)
                .sum();
        int awayScore = scores.stream()
                .filter(score -> score != null && score.getRuns() != null)
                .filter(score -> "away".equalsIgnoreCase(score.getTeamSide()))
                .mapToInt(GameInningScoreRequestDto::getRuns)
                .sum();

        applyGameScoreSnapshot(game, homeScore, awayScore);
        gameRepository.saveAndFlush(game);
    }

    private void applyGameScoreSnapshot(GameEntity game, int homeScore, int awayScore) {
        game.setHomeScore(homeScore);
        game.setAwayScore(awayScore);

        String effectiveStatus = GameStatusResolver.resolveSnapshotStatus(
                game.getGameDate(),
                resolveGameStartTime(game),
                homeScore,
                awayScore
        );
        game.setGameStatus(effectiveStatus);

        if ("COMPLETED".equals(effectiveStatus)) {
            game.setWinningTeam(homeScore > awayScore ? game.getHomeTeam() : game.getAwayTeam());
            game.setWinningScore(Math.max(homeScore, awayScore));
            return;
        }

        game.setWinningTeam(null);
        game.setWinningScore(null);
    }

    private LocalTime resolveGameStartTime(GameEntity game) {
        if (game == null || game.getGameId() == null) {
            return null;
        }

        return gameMetadataRepository.findByGameId(game.getGameId())
                .map(GameMetadataEntity::getStartTime)
                .orElse(null);
    }

    private List<GameInningScoreEntity> filterMeaningfulInningScores(
            String gameId,
            List<GameInningScoreEntity> inningScores,
            Integer homeScore,
            Integer awayScore,
            String context
    ) {
        List<GameInningScoreEntity> meaningfulScores = GameInningScoreSupport.normalizeMeaningful(
                inningScores,
                homeScore,
                awayScore
        );
        int rawCount = inningScores == null ? 0 : inningScores.size();
        int filteredCount = Math.max(0, rawCount - meaningfulScores.size());

        if (filteredCount > 0) {
            log.warn(
                    "prediction.inning_scores.filtered context={} gameId={} rawCount={} meaningfulCount={} filteredCount={}",
                    context,
                    gameId,
                    rawCount,
                    meaningfulScores.size(),
                    filteredCount
            );
        }

        return meaningfulScores;
    }

    private void validateInningScoreRequests(List<GameInningScoreRequestDto> scores) {
        if (scores == null || scores.isEmpty()) {
            throw new IllegalArgumentException("이닝 스코어는 최소 1개 이상이어야 합니다.");
        }

        if (scores.size() > MAX_INNING_SCORE_ROWS) {
            throw new IllegalArgumentException("이닝 스코어는 최대 " + MAX_INNING_SCORE_ROWS + "개까지 저장할 수 있습니다.");
        }

        Set<String> inningScoreKeys = new HashSet<>();
        for (GameInningScoreRequestDto score : scores) {
            if (score == null) {
                throw new IllegalArgumentException("이닝 스코어 항목은 비어 있을 수 없습니다.");
            }
            if (score.getRuns() == null) {
                throw new IllegalArgumentException("득점 정보가 없는 이닝은 저장할 수 없습니다.");
            }

            String key = score.getInning() + ":" + score.getTeamSide();
            if (!inningScoreKeys.add(key)) {
                throw new IllegalArgumentException("같은 이닝·공수 스코어를 중복 저장할 수 없습니다.");
            }
        }
    }

    private boolean isCanonicalGame(GameEntity game) {
        if (game == null) {
            return false;
        }
        return KboTeamCodePolicy.isCanonicalTeamCode(game.getHomeTeam())
                && KboTeamCodePolicy.isCanonicalTeamCode(game.getAwayTeam());
    }

    private void evictPredictionGameCachesAfterCommit(GameEntity game) {
        if (game == null) {
            return;
        }

        Runnable evictCaches = () -> evictPredictionGameCaches(game);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictCaches.run();
                }
            });
            return;
        }

        evictCaches.run();
    }

    private void evictPredictionGameCaches(GameEntity game) {
        if (game == null) {
            return;
        }

        Cache gameDetailCache = cacheManager.getCache(CacheConfig.GAME_DETAIL);
        safeEvictCacheEntry(gameDetailCache, game.getGameId(), CacheConfig.GAME_DETAIL);

        if (game.getGameDate() != null) {
            Cache matchDayCache = cacheManager.getCache(CacheConfig.PREDICTION_MATCH_DAY);
            safeEvictCacheEntry(matchDayCache, game.getGameDate().toString(), CacheConfig.PREDICTION_MATCH_DAY);
        }

        Cache recentCompletedGamesCache = cacheManager.getCache(CacheConfig.RECENT_COMPLETED_GAMES);
        safeEvictCacheEntry(recentCompletedGamesCache, "all", CacheConfig.RECENT_COMPLETED_GAMES);
    }

    private String summarizeCacheFailure(RuntimeException e) {
        if (e == null) {
            return "unknown";
        }
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return e.getClass().getSimpleName() + ": " + message;
    }

    private void safeEvictCacheEntry(Cache cache, Object key, String cacheName) {
        if (cache == null || key == null) {
            return;
        }
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            log.warn("캐시 엔트리 무효화 실패: cache={}, key={}, reason={}",
                    cacheName, key, summarizeCacheFailure(e));
        }
    }
}
