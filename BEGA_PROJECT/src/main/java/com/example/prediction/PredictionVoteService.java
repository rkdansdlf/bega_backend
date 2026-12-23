package com.example.prediction;

import com.example.common.config.CacheConfig;
import com.example.common.exception.ConflictBusinessException;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.entity.GameMetadataEntity;
import com.example.kbo.repository.GameMetadataRepository;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KboTeamCodePolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@Slf4j
public class PredictionVoteService {

    private static final Set<String> BLOCKED_VOTE_STATUSES = Set.of(
            "COMPLETED",
            "CANCELLED",
            "POSTPONED",
            "SUSPENDED",
            "DELAYED",
            "LIVE",
            "IN_PROGRESS",
            "INPROGRESS");
    private static final Pattern GAME_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final int MAX_VOTE_RETRY_ATTEMPTS = 2;

    private final PredictionRepository predictionRepository;
    private final GameRepository gameRepository;
    private final GameMetadataRepository gameMetadataRepository;
    private final VoteFinalResultRepository voteFinalResultRepository;
    private final com.example.auth.repository.UserRepository userRepository;
    private final CacheManager cacheManager;
    private final PlatformTransactionManager transactionManager;

    public PredictionVoteService(
            PredictionRepository predictionRepository,
            GameRepository gameRepository,
            GameMetadataRepository gameMetadataRepository,
            VoteFinalResultRepository voteFinalResultRepository,
            com.example.auth.repository.UserRepository userRepository,
            CacheManager cacheManager,
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
        this.predictionRepository = predictionRepository;
        this.gameRepository = gameRepository;
        this.gameMetadataRepository = gameMetadataRepository;
        this.voteFinalResultRepository = voteFinalResultRepository;
        this.userRepository = userRepository;
        this.cacheManager = cacheManager;
        this.transactionManager = transactionManager;
    }

    @CacheEvict(value = CacheConfig.PREDICTION_USER_STATS, key = "#userId")
    public void vote(Long userId, PredictionRequestDto request) {
        String gameId = normalizeGameId(request == null ? null : request.getGameId());
        String votedTeam = normalizeVotedTeam(request == null ? null : request.getVotedTeam());

        int attempt = 0;
        while (attempt <= MAX_VOTE_RETRY_ATTEMPTS) {
            attempt++;

            try {
                executeVoteAttempt(userId, gameId, votedTeam);
                return;
            } catch (DataIntegrityViolationException ex) {
                if (!isRetryableVoteConflict(ex)) {
                    throw ex;
                }

                log.warn(
                        "prediction.vote.conflict.retry userId={} gameId={} attempt={} maxAttempts={}",
                        userId,
                        gameId,
                        attempt,
                        MAX_VOTE_RETRY_ATTEMPTS
                );

                if (attempt > MAX_VOTE_RETRY_ATTEMPTS) {
                    log.error(
                            "prediction.vote.conflict.retry userId={} gameId={} result=failed-after-retries attempts={}",
                            userId,
                            gameId,
                            attempt
                    );
                    throw new ConflictBusinessException(
                            "PREDICTION_VOTE_CONFLICT",
                            "예측 처리 중 중복 요청이 충돌했습니다. 잠시 후 다시 시도해주세요.");
                }
            }
        }
    }

    @Transactional(readOnly = true, transactionManager = "transactionManager")
    public PredictionResponseDto getVoteStatus(String gameId) {
        String normalizedGameId = normalizeGameId(gameId);
        PredictionResponseDto cachedResponse = getCachedVoteStatus(normalizedGameId);
        if (cachedResponse != null) {
            return cachedResponse;
        }

        Optional<VoteFinalResult> finalResult = voteFinalResultRepository.findById(normalizedGameId);

        if (finalResult.isPresent()) {
            VoteFinalResult result = finalResult.get();
            int finalVotesA = result.getFinalVotesA();
            int finalVotesB = result.getFinalVotesB();
            int totalVotes = finalVotesA + finalVotesB;

            // 저장된 투표수 기반으로 퍼센트 실시간 계산
            int homePercentage = totalVotes > 0 ? (int) Math.round((finalVotesA * 100.0) / totalVotes) : 0;
            int awayPercentage = totalVotes > 0 ? (int) Math.round((finalVotesB * 100.0) / totalVotes) : 0;

            PredictionResponseDto response = Objects.requireNonNull(PredictionResponseDto.builder()
                    .gameId(normalizedGameId)
                    .homeVotes((long) finalVotesA)
                    .awayVotes((long) finalVotesB)
                    .totalVotes((long) totalVotes)
                    .homePercentage(homePercentage)
                    .awayPercentage(awayPercentage)
                    .build());
            cacheVoteStatus(normalizedGameId, response);
            return response;
        }

        PredictionVoteCountsProjection voteCounts = predictionRepository.findVoteCountsByGameId(normalizedGameId);
        Long homeVotes = voteCounts != null && voteCounts.getHomeVotes() != null ? voteCounts.getHomeVotes() : 0L;
        Long awayVotes = voteCounts != null && voteCounts.getAwayVotes() != null ? voteCounts.getAwayVotes() : 0L;
        Long totalVotes = homeVotes + awayVotes;

        int homePercentage = totalVotes > 0 ? (int) Math.round((homeVotes * 100.0) / totalVotes) : 0;
        int awayPercentage = totalVotes > 0 ? (int) Math.round((awayVotes * 100.0) / totalVotes) : 0;

        PredictionResponseDto response = Objects.requireNonNull(PredictionResponseDto.builder()
                .gameId(normalizedGameId)
                .homeVotes(homeVotes)
                .awayVotes(awayVotes)
                .totalVotes(totalVotes)
                .homePercentage(homePercentage)
                .awayPercentage(awayPercentage)
                .build());
        cacheVoteStatus(normalizedGameId, response);
        return response;
    }

    boolean isCanonicalGame(GameEntity game) {
        if (game == null) {
            return false;
        }
        return KboTeamCodePolicy.isCanonicalTeamCode(game.getHomeTeam())
                && KboTeamCodePolicy.isCanonicalTeamCode(game.getAwayTeam());
    }

    @Transactional(transactionManager = "transactionManager")
    public void cancelVote(Long userId, String gameId) {
        String normalizedGameId = normalizeGameId(gameId);

        GameEntity game = gameRepository.findByGameId(normalizedGameId)
                .orElseThrow(() -> new IllegalArgumentException("경기 정보를 찾을 수 없습니다."));

        validateVoteOpen(game);

        Prediction prediction = predictionRepository
                .findByGameIdAndUserIdForWrite(normalizedGameId, userId)
                .orElseThrow(() -> new IllegalStateException("투표 내역이 없습니다."));

        // 포인트 반환 없음 (No Refund Policy)

        predictionRepository.delete(prediction);
        evictVoteStatusCacheAfterCommit(normalizedGameId);
    }

    private void executeVoteAttempt(Long userId, String gameId, String votedTeam) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactionTemplate.executeWithoutResult(status -> executeVoteAttemptInTransaction(userId, gameId, votedTeam));
    }

    private void executeVoteAttemptInTransaction(Long userId, String gameId, String votedTeam) {
        GameEntity game = gameRepository.findByGameId(gameId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 경기입니다."));

        if (!isCanonicalGame(game)) {
            throw new IllegalArgumentException("예측 대상이 아닌 경기입니다.");
        }

        validateVoteOpen(game);

        Optional<Prediction> existing = predictionRepository
                .findByGameIdAndUserIdForWrite(gameId, userId);

        if (existing.isPresent()) {
            Prediction prediction = existing.get();

            if (prediction.getVotedTeam().equals(votedTeam)) {
                evictVoteStatusCacheAfterCommit(gameId);
                return;
            }

            prediction.updateVotedTeam(votedTeam);
            evictVoteStatusCacheAfterCommit(gameId);
            return;
        }

        com.example.auth.entity.UserEntity user = userRepository.findByIdForWrite(userId)
                .orElseThrow(() -> new IllegalStateException("사용자를 찾을 수 없습니다."));

        if (user.getCheerPoints() == null || user.getCheerPoints() < 1) {
            throw new IllegalArgumentException(
                    "응원 포인트가 부족합니다. (현재: " + (user.getCheerPoints() == null ? 0 : user.getCheerPoints()) + ")");
        }

        user.deductCheerPoints(1);

        predictionRepository.saveAndFlush(Prediction.builder()
                .gameId(gameId)
                .userId(userId)
                .votedTeam(votedTeam)
                .build());
        evictVoteStatusCacheAfterCommit(gameId);
    }

    @Transactional(transactionManager = "transactionManager")
    public void saveFinalVoteResult(String gameId) {
        GameEntity game = gameRepository.findByGameId(gameId)
                .orElseThrow(() -> new IllegalArgumentException("존재하지 않는 경기입니다."));

        if (!game.isFinished()) {
            throw new IllegalStateException("종료되지 않은 경기는 최종 결과를 저장할 수 없습니다.");
        }

        PredictionResponseDto currentStatus = getVoteStatus(gameId);

        // Raw Vote Counts 저장 (Long -> int 변환 필요)
        int homeVotes = currentStatus.getHomeVotes().intValue();
        int awayVotes = currentStatus.getAwayVotes().intValue();

        // 승자 판별은 퍼센트 기준이 아닌 득표수 기준으로 해도 됨 (동일 결과)
        String finalWinner = "DRAW";
        if (homeVotes > awayVotes) {
            finalWinner = "HOME";
        } else if (awayVotes > homeVotes) {
            finalWinner = "AWAY";
        }

        VoteFinalResult finalResult = VoteFinalResult.builder()
                .gameId(gameId)
                .finalVotesA(homeVotes)
                .finalVotesB(awayVotes)
                .finalWinner(finalWinner)
                .build();

        voteFinalResultRepository.save(finalResult);
        evictVoteStatusCacheAfterCommit(gameId);
    }

    private PredictionResponseDto getCachedVoteStatus(String gameId) {
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_VOTE_STATUS);
        if (cache == null) {
            return null;
        }
        try {
            Cache.ValueWrapper wrapper = cache.get(gameId);
            Object value = wrapper == null ? null : wrapper.get();
            if (value instanceof PredictionVoteStatusCacheEntry entry) {
                return entry.toResponseDto();
            }
            if (value != null) {
                log.warn("예측 투표 상태 캐시 payload 타입이 올바르지 않아 무효화합니다: gameId={}, actualType={}",
                        gameId, value.getClass().getName());
                safeEvictCacheEntry(cache, gameId, CacheConfig.PREDICTION_VOTE_STATUS);
            }
            return null;
        } catch (RuntimeException e) {
            log.warn("예측 투표 상태 캐시 조회 실패. 캐시를 비우고 DB fallback으로 전환합니다: gameId={}, reason={}",
                    gameId, summarizeCacheFailure(e));
            safeEvictCacheEntry(cache, gameId, CacheConfig.PREDICTION_VOTE_STATUS);
            return null;
        }
    }

    private void cacheVoteStatus(String gameId, PredictionResponseDto response) {
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_VOTE_STATUS);
        if (cache != null && response != null) {
            try {
                cache.put(gameId, PredictionVoteStatusCacheEntry.from(response));
            } catch (RuntimeException e) {
                log.warn("예측 투표 상태 캐시 저장 실패. 응답은 계속 진행합니다: gameId={}, reason={}",
                        gameId, summarizeCacheFailure(e));
                safeEvictCacheEntry(cache, gameId, CacheConfig.PREDICTION_VOTE_STATUS);
            }
        }
    }

    private void evictVoteStatusCacheAfterCommit(String gameId) {
        String normalizedGameId = normalizeGameId(gameId);
        Cache cache = cacheManager.getCache(CacheConfig.PREDICTION_VOTE_STATUS);
        if (cache == null) {
            return;
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cache.evict(normalizedGameId);
                    // Re-warm cache immediately to prevent thundering herd on popular games
                    try {
                        PredictionVoteCountsProjection voteCounts =
                                predictionRepository.findVoteCountsByGameId(normalizedGameId);
                        Long homeVotes = voteCounts != null && voteCounts.getHomeVotes() != null
                                ? voteCounts.getHomeVotes() : 0L;
                        Long awayVotes = voteCounts != null && voteCounts.getAwayVotes() != null
                                ? voteCounts.getAwayVotes() : 0L;
                        Long totalVotes = homeVotes + awayVotes;
                        int homePercentage = totalVotes > 0
                                ? (int) Math.round((homeVotes * 100.0) / totalVotes) : 0;
                        int awayPercentage = totalVotes > 0
                                ? (int) Math.round((awayVotes * 100.0) / totalVotes) : 0;
                        PredictionResponseDto warmed = PredictionResponseDto.builder()
                                .gameId(normalizedGameId)
                                .homeVotes(homeVotes)
                                .awayVotes(awayVotes)
                                .totalVotes(totalVotes)
                                .homePercentage(homePercentage)
                                .awayPercentage(awayPercentage)
                                .build();
                        cacheVoteStatus(normalizedGameId, warmed);
                    } catch (Exception e) {
                        log.debug("투표 현황 캐시 워밍 실패. 다음 요청 시 DB에서 조회됩니다: gameId={}",
                                normalizedGameId);
                    }
                }
            });
            return;
        }

        cache.evict(normalizedGameId);
    }

    private String summarizeCacheFailure(RuntimeException exception) {
        Throwable rootCause = exception;
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }

        String message = rootCause.getMessage();
        if (message == null || message.isBlank()) {
            message = rootCause.getClass().getSimpleName();
        }

        String normalized = message.replaceAll("\\s+", " ").trim();
        if (normalized.length() > 220) {
            return normalized.substring(0, 220) + "...";
        }
        return normalized;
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

    private void validateVoteOpen(GameEntity game) {
        // 1. 경기 상태 체크 (차단 상태면 투표 불가)
        String status = game.getGameStatus();
        if (status != null) {
            String normalizedStatus = status.trim().toUpperCase();
            if (BLOCKED_VOTE_STATUSES.contains(normalizedStatus)) {
                throw new IllegalArgumentException("이미 진행 중이거나 종료된 경기(상태: " + status + ")는 투표할 수 없습니다.");
            }
        }

        // 2. 시간 기반 체크 (경기 시작 시간 이후 투표 불가)
        Optional<GameMetadataEntity> metadataOpt = gameMetadataRepository.findByGameId(game.getGameId());
        LocalDate gameDate = game.getGameDate();

        if (gameDate == null) {
            // 날짜 정보가 없으면 보수적으로 차단 (데이터 이상)
            throw new IllegalArgumentException("경기 날짜 정보가 없어 투표를 진행할 수 없습니다.");
        }

        if (metadataOpt.isEmpty() || metadataOpt.get().getStartTime() == null) {
            throw new IllegalArgumentException("경기 시작 시간 정보가 없어 투표할 수 없습니다.");
        }

        LocalDateTime startDateTime = LocalDateTime.of(gameDate, metadataOpt.get().getStartTime());
        if (!LocalDateTime.now().isBefore(startDateTime)) {
            throw new IllegalArgumentException("이미 시작된 경기는 투표할 수 없습니다.");
        }
    }

    private String normalizeGameId(String gameId) {
        String normalized = gameId == null ? "" : gameId.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("게임 ID가 필요합니다.");
        }
        if (!GAME_ID_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException("게임 ID 형식이 올바르지 않습니다.");
        }
        return normalized;
    }

    private String normalizeVotedTeam(String votedTeam) {
        String normalized = votedTeam == null ? "" : votedTeam.trim().toLowerCase();
        if (!normalized.equals("home") && !normalized.equals("away")) {
            throw new IllegalArgumentException("투표 팀은 home 또는 away만 가능합니다.");
        }
        return normalized;
    }

    private boolean isRetryableVoteConflict(DataIntegrityViolationException ex) {
        String message = ex.getMostSpecificCause() != null ? ex.getMostSpecificCause().getMessage() : ex.getMessage();
        String normalizedMessage = message == null ? "" : message.toLowerCase();

        return normalizedMessage.contains("uq_predictions_user_game")
                || normalizedMessage.contains("uk_predictions_user_game")
                || normalizedMessage.contains("predictions_user_id_game_id")
                || normalizedMessage.contains("duplicate key");
    }
}
