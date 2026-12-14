package com.example.prediction;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.config.CacheConfig;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.ConflictBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.KstDates;

import lombok.AccessLevel;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

@Service
@RequiredArgsConstructor
@Slf4j
public class RankingPredictionService {

	private static final int RANKING_TEAM_COUNT = 10;
	private static final String RANKING_PREDICTION_CLOSED_CODE = "RANKING_PREDICTION_CLOSED";
	private static final String RANKING_PREDICTION_ALREADY_EXISTS_CODE = "RANKING_PREDICTION_ALREADY_EXISTS";
	private static final String RANKING_PREDICTION_NOT_FOUND_CODE = "RANKING_PREDICTION_NOT_FOUND";
	private static final String INVALID_RANKING_PREDICTION_CODE = "INVALID_RANKING_PREDICTION";
	private static final String RANKING_PREDICTION_CLOSED_MESSAGE = "현재는 순위 예측 기간이 아닙니다. (예측 가능 기간: 11월 1일 ~ 5월 31일)";
	private static final String DUPLICATE_CONSTRAINT_NAME = "uk_rank_pred_user_season";
	private static final Set<String> CANONICAL_TEAM_CODES = KboTeamCodePolicy.CANONICAL_CODES;

	private final RankingPredictionRepository rankingPredictionRepository;
	private final GameRepository gameRepository;
	private final com.example.homepage.HomePageTeamRepository homePageTeamRepository;
	private final UserRepository userRepository;
	private final CacheManager cacheManager;
	private final com.example.notification.service.NotificationService notificationService;
	/**
	 * KST 기준 "오늘"을 쿼리 파라미터로 바인딩할 때 쓰는 Clock. 운영은 시스템 시계, 테스트는 고정 Clock.
	 * Lombok 생성자 주입 대상이 아니므로 non-final 필드로 두고 테스트에서만 교체한다.
	 */
	@Setter(AccessLevel.PACKAGE)
	private Clock clock = Clock.systemUTC();

	// 순위 예측을 저장 (수정 불가, 1회만 가능)
	@Transactional(transactionManager = "transactionManager")
	public RankingPredictionResponseDto savePrediction(
			RankingPredictionRequestDto requestDto,
			String userIdString) {
		ensurePredictionPeriodOpen();

		int currentSeasonYear = SeasonUtils.getCurrentPredictionSeason();
		List<String> normalizedPredictionData = normalizePredictionData(requestDto, currentSeasonYear);

		boolean alreadyPredicted = rankingPredictionRepository
				.existsByUserIdAndSeasonYear(userIdString, currentSeasonYear);

		if (alreadyPredicted) {
			throw new ConflictBusinessException(
					RANKING_PREDICTION_ALREADY_EXISTS_CODE,
					"이미 " + currentSeasonYear + " 시즌 순위 예측을 완료하셨습니다.");
		}

		RankingPrediction newPrediction = new RankingPrediction(
				userIdString,
				currentSeasonYear,
				normalizedPredictionData);

		RankingPrediction saved;
		try {
			saved = rankingPredictionRepository.saveAndFlush(newPrediction);
		} catch (DataIntegrityViolationException ex) {
			if (isDuplicatePredictionConstraintViolation(ex)) {
				throw new ConflictBusinessException(
						RANKING_PREDICTION_ALREADY_EXISTS_CODE,
						"이미 " + currentSeasonYear + " 시즌 순위 예측을 완료하셨습니다.");
			}
			throw ex;
		}
		return Objects.requireNonNull(convertToResponseDto(saved));
	}

	@Transactional(readOnly = true, transactionManager = "transactionManager")
	public RankingPredictionResponseDto getPrediction(String userIdString, int seasonYear) {
		return rankingPredictionRepository.findByUserIdAndSeasonYear(userIdString, seasonYear)
				.map(this::convertToResponseDto)
				.orElseThrow(() -> new NotFoundBusinessException(
						RANKING_PREDICTION_NOT_FOUND_CODE,
						"저장된 시즌 순위 예측을 찾을 수 없습니다."));
	}

	@Transactional(readOnly = true, transactionManager = "transactionManager")
	public RankingPredictionResponseDto getPredictionByShareIdAndSeason(String shareId, int seasonYear) {
		UserEntity user = findUserByShareId(shareId);
		if (user == null) {
			return null;
		}
		return rankingPredictionRepository.findByUserIdAndSeasonYear(String.valueOf(user.getId()), seasonYear)
				.map(prediction -> convertToResponseDto(
						prediction,
						user.getUniqueId() == null ? null : user.getUniqueId().toString()))
				.orElse(null);
	}

	private RankingPredictionResponseDto convertToResponseDto(RankingPrediction prediction) {
		return convertToResponseDto(prediction, resolveShareId(prediction.getUserId()));
	}

	private RankingPredictionResponseDto convertToResponseDto(RankingPrediction prediction, String resolvedShareId) {
		List<RankingPredictionResponseDto.TeamRankingDetail> details = new ArrayList<>();
		RankingPredictionContextSnapshot context = getRankingContext(prediction.getSeasonYear());
		Map<String, Integer> currentRankMap = context.getCurrentRankMap();
		Map<String, Integer> lastRankMap = context.getLastRankMap();
		Map<String, String> teamNameMap = context.getTeamNameMap();
		List<String> predictionData = prediction.getPredictionData() == null ? List.of() : List.copyOf(prediction.getPredictionData());

		for (String teamId : predictionData) {
			details.add(new RankingPredictionResponseDto.TeamRankingDetail(
					teamId,
					teamNameMap.getOrDefault(teamId, teamId),
					currentRankMap.get(teamId),
					lastRankMap.get(teamId)));
		}

		return Objects.requireNonNull(new RankingPredictionResponseDto(
				prediction.getId(),
				resolvedShareId,
				prediction.getSeasonYear(),
				predictionData,
				details,
				prediction.getCreatedAt(),
				prediction.getExactMatchCount(),
				prediction.getSettledAt()));
	}

	private RankingPredictionContextSnapshot getRankingContext(int seasonYear) {
		Cache cache = cacheManager.getCache(CacheConfig.RANKING_PREDICTION_CONTEXT);
		String cacheKey = String.valueOf(seasonYear);
		RankingPredictionContextSnapshot cachedSnapshot = getCachedValue(
				cache,
				CacheConfig.RANKING_PREDICTION_CONTEXT,
				cacheKey,
				RankingPredictionContextSnapshot.class);
		if (cachedSnapshot != null) {
			return cachedSnapshot;
		}

		LocalDate todayKst = KstDates.today(clock);
		Map<String, Integer> currentRankMap = extractRankMap(gameRepository.findTeamRankingsBySeason(seasonYear, todayKst));
		Map<String, Integer> lastRankMap = extractRankMap(gameRepository.findTeamRankingsBySeason(seasonYear - 1, todayKst));
		// findAll() 대신 CANONICAL_TEAM_CODES에 해당하는 10개 팀만 조회 (불필요한 행 로드 방지)
		Map<String, String> teamNameMap = new HashMap<>();
		homePageTeamRepository.findAllById(CANONICAL_TEAM_CODES).forEach(t -> teamNameMap.put(t.getTeamId(), t.getTeamName()));

		RankingPredictionContextSnapshot snapshot = new RankingPredictionContextSnapshot(
				currentRankMap,
				lastRankMap,
				teamNameMap);
		safeCachePut(cache, CacheConfig.RANKING_PREDICTION_CONTEXT, cacheKey, snapshot);
		return snapshot;
	}

	private Map<String, Integer> extractRankMap(java.util.List<Object[]> rankings) {
		Map<String, Integer> rankMap = new HashMap<>();
		for (Object[] row : rankings) {
			if (row[0] != null && row[1] != null) {
				rankMap.put(String.valueOf(row[1]), ((Number) row[0]).intValue());
			}
		}
		return rankMap;
	}

	public int getCurrentSeason() {
		ensurePredictionPeriodOpen();
		return SeasonUtils.getCurrentPredictionSeason();
	}

	@Transactional(readOnly = true, transactionManager = "transactionManager")
	public RankingPredictionInitDto getInitData(String userIdString) {
		ensurePredictionPeriodOpen();
		int seasonYear = SeasonUtils.getCurrentPredictionSeason();
		RankingPredictionResponseDto saved = rankingPredictionRepository
				.findByUserIdAndSeasonYear(userIdString, seasonYear)
				.map(this::convertToResponseDto)
				.orElse(null);
		return new RankingPredictionInitDto(seasonYear, saved);
	}

	// 시즌 종료 후 확정 순위와 비교해 예측을 정산 (시즌 정산 스케줄러 전용, 재실행해도 안전)
	@Transactional(transactionManager = "transactionManager")
	public int settleSeason(int seasonYear) {
		List<RankingPrediction> unsettledPredictions =
				rankingPredictionRepository.findBySeasonYearAndSettledAtIsNull(seasonYear);
		if (unsettledPredictions.isEmpty()) {
			return 0;
		}

		Map<String, Integer> finalRankMap = extractRankMap(
				gameRepository.findTeamRankingsBySeason(seasonYear, KstDates.today(clock)));
		if (finalRankMap.size() < RANKING_TEAM_COUNT) {
			log.warn("MANUAL_BASEBALL_DATA_REQUIRED: {} 시즌 최종 순위 데이터가 불완전하여 정산을 건너뜁니다 (확보된 팀 수={})",
					seasonYear, finalRankMap.size());
			return 0;
		}

		LocalDateTime settledAt = LocalDateTime.now();
		for (RankingPrediction prediction : unsettledPredictions) {
			int exactMatchCount = 0;
			List<String> predictionData = prediction.getPredictionData();
			for (int i = 0; i < predictionData.size(); i++) {
				Integer finalRank = finalRankMap.get(predictionData.get(i));
				if (finalRank != null && finalRank == i + 1) {
					exactMatchCount++;
				}
			}
			prediction.markSettled(exactMatchCount, settledAt);
			notifySettlement(prediction, seasonYear, exactMatchCount);
		}
		rankingPredictionRepository.saveAll(unsettledPredictions);

		log.info("{} 시즌 순위 예측 정산 완료: {}건", seasonYear, unsettledPredictions.size());
		return unsettledPredictions.size();
	}

	// 정산 완료 알림 발송. 유저 1명 실패가 나머지 배치 정산을 막지 않도록 개별적으로 흡수
	private void notifySettlement(RankingPrediction prediction, int seasonYear, int exactMatchCount) {
		try {
			notificationService.createNotification(
					Long.valueOf(prediction.getUserId()),
					com.example.notification.entity.Notification.NotificationType.RANKING_PREDICTION_SETTLED,
					seasonYear + " 시즌 순위 예측 결과",
					"예측한 10개 팀 중 " + exactMatchCount + "개 순위를 정확히 맞췄어요!",
					prediction.getId());
		} catch (Exception e) {
			log.warn("순위 예측 정산 알림 발송 실패: predictionId={}, userId={}, reason={}",
					prediction.getId(), prediction.getUserId(), e.getMessage());
		}
	}

	private UserEntity findUserByShareId(String shareId) {
		if (shareId == null || shareId.isBlank()) {
			throw new IllegalArgumentException("공유 식별자가 필요합니다.");
		}

		final UUID uniqueId;
		try {
			uniqueId = UUID.fromString(shareId.trim());
		} catch (IllegalArgumentException ex) {
			throw new IllegalArgumentException("공유 식별자 형식이 올바르지 않습니다.");
		}

		return userRepository.findByUniqueId(uniqueId).orElse(null);
	}

	private String resolveShareId(String userIdString) {
		if (userIdString == null || userIdString.isBlank()) {
			return null;
		}

		Cache cache = cacheManager.getCache(CacheConfig.RANKING_SHARE_IDS);
		String cachedShareId = getCachedValue(cache, CacheConfig.RANKING_SHARE_IDS, userIdString, String.class);
		if (cachedShareId != null) {
			return cachedShareId;
		}

		final Long userId;
		try {
			userId = Long.valueOf(userIdString);
		} catch (NumberFormatException ex) {
			return null;
		}

		String shareId = userRepository.findById(userId)
				.map(UserEntity::getUniqueId)
				.map(UUID::toString)
				.orElse(null);
		if (shareId != null) {
			safeCachePut(cache, CacheConfig.RANKING_SHARE_IDS, userIdString, shareId);
		}
		return shareId;
	}

	private <T> T getCachedValue(Cache cache, String cacheName, Object key, Class<T> expectedType) {
		if (cache == null || key == null) {
			return null;
		}
		try {
			Cache.ValueWrapper wrapper = cache.get(key);
			Object value = wrapper == null ? null : wrapper.get();
			if (expectedType.isInstance(value)) {
				return expectedType.cast(value);
			}
			if (value != null) {
				log.warn("캐시 payload 타입이 올바르지 않아 무효화합니다: cache={}, key={}, actualType={}",
						cacheName, key, value.getClass().getName());
				safeEvict(cache, cacheName, key);
			}
			return null;
		} catch (RuntimeException e) {
			log.warn("캐시 조회 실패. 캐시를 비우고 DB fallback으로 전환합니다: cache={}, key={}, reason={}",
					cacheName, key, summarizeCacheFailure(e));
			safeEvict(cache, cacheName, key);
			return null;
		}
	}

	private void safeCachePut(Cache cache, String cacheName, Object key, Object value) {
		if (cache == null || key == null || value == null) {
			return;
		}
		try {
			cache.put(key, value);
		} catch (RuntimeException e) {
			log.warn("캐시 저장 실패. 응답은 계속 진행합니다: cache={}, key={}, reason={}",
					cacheName, key, summarizeCacheFailure(e));
			safeEvict(cache, cacheName, key);
		}
	}

	private void safeEvict(Cache cache, String cacheName, Object key) {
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

	private void ensurePredictionPeriodOpen() {
		if (!SeasonUtils.isPredictionPeriod()) {
			throw new ConflictBusinessException(
					RANKING_PREDICTION_CLOSED_CODE,
					RANKING_PREDICTION_CLOSED_MESSAGE);
		}
	}

	private List<String> normalizePredictionData(RankingPredictionRequestDto requestDto, int currentSeasonYear) {
		if (requestDto == null) {
			throw new BadRequestBusinessException(
					INVALID_RANKING_PREDICTION_CODE,
					"순위 예측 요청이 올바르지 않습니다.");
		}

		Integer seasonYear = requestDto.getSeasonYear();
		if (seasonYear == null || seasonYear != currentSeasonYear) {
			throw new BadRequestBusinessException(
					INVALID_RANKING_PREDICTION_CODE,
					"현재는 " + currentSeasonYear + " 시즌만 예측 가능합니다.");
		}

		List<String> teamIdsInOrder = requestDto.getTeamIdsInOrder();
		if (teamIdsInOrder == null || teamIdsInOrder.size() != RANKING_TEAM_COUNT) {
			throw new BadRequestBusinessException(
					INVALID_RANKING_PREDICTION_CODE,
					"중복 없이 " + RANKING_TEAM_COUNT + "개 팀을 모두 선택해야 합니다.");
		}

		List<String> normalized = new ArrayList<>(teamIdsInOrder.size());
		Set<String> uniqueTeamCodes = new HashSet<>();
		for (String teamId : teamIdsInOrder) {
			String canonicalTeamId = normalizeCanonicalTeamId(teamId);
			if (canonicalTeamId == null || !CANONICAL_TEAM_CODES.contains(canonicalTeamId)) {
				throw new BadRequestBusinessException(
						INVALID_RANKING_PREDICTION_CODE,
						"지원하지 않는 팀 코드가 포함되어 있습니다.");
			}
			if (!uniqueTeamCodes.add(canonicalTeamId)) {
				throw new BadRequestBusinessException(
						INVALID_RANKING_PREDICTION_CODE,
						"중복 없이 " + RANKING_TEAM_COUNT + "개 팀을 모두 선택해야 합니다.");
			}
			normalized.add(canonicalTeamId);
		}

		if (normalized.size() != RANKING_TEAM_COUNT || uniqueTeamCodes.size() != RANKING_TEAM_COUNT) {
			throw new BadRequestBusinessException(
					INVALID_RANKING_PREDICTION_CODE,
					"중복 없이 " + RANKING_TEAM_COUNT + "개 팀을 모두 선택해야 합니다.");
		}

		return List.copyOf(normalized);
	}

	private String normalizeCanonicalTeamId(String teamId) {
		if (teamId == null) {
			return null;
		}

		String normalized = teamId.trim().toUpperCase(Locale.ROOT);
		return normalized.isBlank() ? null : normalized;
	}

	private boolean isDuplicatePredictionConstraintViolation(DataIntegrityViolationException ex) {
		String message = ex.getMostSpecificCause() != null ? ex.getMostSpecificCause().getMessage() : ex.getMessage();
		if (message == null) {
			return false;
		}

		String normalizedMessage = message.toLowerCase(Locale.ROOT);
		return normalizedMessage.contains(DUPLICATE_CONSTRAINT_NAME)
				|| normalizedMessage.contains("ranking_predictions")
						&& normalizedMessage.contains("user_id")
						&& normalizedMessage.contains("season_year");
	}

}
