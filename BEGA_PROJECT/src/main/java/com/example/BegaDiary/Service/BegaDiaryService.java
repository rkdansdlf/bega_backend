package com.example.BegaDiary.Service;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Entity.BegaDiary.DiaryEmoji;
import com.example.BegaDiary.Entity.BegaDiary.DiaryType;
import com.example.BegaDiary.Entity.BegaDiary.DiaryWinning;
import com.example.BegaDiary.Entity.DiaryRequestDto;
import com.example.BegaDiary.Entity.DiaryResponseDto;
import com.example.BegaDiary.Entity.DiaryStatisticsDto;
import com.example.BegaDiary.Entity.SeatViewPhotoDto;
import com.example.BegaDiary.Exception.DiaryAlreadyExistsException;
import com.example.BegaDiary.Exception.GameNotFoundException;
import com.example.BegaDiary.Exception.ImageProcessingException;
import com.example.BegaDiary.Exception.WinningNameNotFoundException;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Utils.BaseballConstants;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.storage.service.ImageService;
import com.example.common.config.CacheConfig;
import com.example.kbo.dto.TicketInfo;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.service.TicketVerificationTokenStore;
import com.example.leaderboard.entity.Achievement;
import com.example.leaderboard.service.AchievementService;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.media.entity.MediaDomain;
import com.example.media.service.MediaLinkService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

@Service
@Transactional(readOnly = true)
@Slf4j
public class BegaDiaryService {
    private static final DiaryType DEFAULT_DIARY_TYPE = DiaryType.ATTENDED;
    private static final DiaryEmoji DEFAULT_SCHEDULED_MOOD = DiaryEmoji.HAPPY;

    private final BegaDiaryRepository diaryRepository;
    private final BegaGameService gameService;
    private final UserRepository userRepository;
    private final ImageService imageService;
    private final CheerPostRepo cheerPostRepository;
    private final PartyApplicationRepository partyApplicationRepository;
    private final TicketVerificationTokenStore ticketVerificationTokenStore;
    private final SeatViewService seatViewService;
    private final MediaLinkService mediaLinkService;
    private final AchievementService achievementService;
    private final BegaDiaryQueryService diaryQueryService;
    private final BegaDiaryStatisticsService diaryStatisticsService;

    @PersistenceContext
    private EntityManager entityManager;

    public BegaDiaryService(
            BegaDiaryRepository diaryRepository,
            BegaGameService gameService,
            UserRepository userRepository,
            ImageService imageService,
            CheerPostRepo cheerPostRepository,
            PartyApplicationRepository partyApplicationRepository,
            TicketVerificationTokenStore ticketVerificationTokenStore,
            SeatViewService seatViewService,
            MediaLinkService mediaLinkService,
            AchievementService achievementService) {
        this(
                diaryRepository,
                gameService,
                userRepository,
                imageService,
                cheerPostRepository,
                partyApplicationRepository,
                ticketVerificationTokenStore,
                seatViewService,
                mediaLinkService,
                achievementService,
                null,
                null);
    }

    @Autowired
    public BegaDiaryService(
            BegaDiaryRepository diaryRepository,
            BegaGameService gameService,
            UserRepository userRepository,
            ImageService imageService,
            CheerPostRepo cheerPostRepository,
            PartyApplicationRepository partyApplicationRepository,
            TicketVerificationTokenStore ticketVerificationTokenStore,
            SeatViewService seatViewService,
            MediaLinkService mediaLinkService,
            AchievementService achievementService,
            @Nullable BegaDiaryQueryService diaryQueryService,
            @Nullable BegaDiaryStatisticsService diaryStatisticsService) {
        this.diaryRepository = diaryRepository;
        this.gameService = gameService;
        this.userRepository = userRepository;
        this.imageService = imageService;
        this.cheerPostRepository = cheerPostRepository;
        this.partyApplicationRepository = partyApplicationRepository;
        this.ticketVerificationTokenStore = ticketVerificationTokenStore;
        this.seatViewService = seatViewService;
        this.mediaLinkService = mediaLinkService;
        this.achievementService = achievementService;
        this.diaryQueryService = diaryQueryService != null
                ? diaryQueryService
                : new BegaDiaryQueryService(diaryRepository, imageService);
        this.diaryStatisticsService = diaryStatisticsService != null
                ? diaryStatisticsService
                : new BegaDiaryStatisticsService(diaryRepository, cheerPostRepository, partyApplicationRepository);
    }

    // 전체 다이어리 조회
    public List<DiaryResponseDto> getAllDiaries(Long userId) {
        return diaryQueryService.getAllDiaries(userId);
    }

    /**
     * Raw lookup is reserved for trusted internal/admin maintenance paths.
     * User-facing flows must use getOwnedDiaryEntity(id, userId) so missing and
     * non-owned records share the same not-found response.
     */
    @Deprecated(forRemoval = false)
    public BegaDiary getDiaryEntityById(Long id) {
        return diaryQueryService.getDiaryEntityById(id);
    }

    public BegaDiary getOwnedDiaryEntity(Long id, Long userId) {
        return diaryQueryService.getOwnedDiaryEntity(id, userId);
    }

    // 특정 다이어리 조회
    public DiaryResponseDto getDiaryById(Long id, Long userId) {
        return diaryQueryService.getDiaryById(id, userId);
    }

    /** 다이어리 저장 결과와 그 저장으로 새로 달성한 직관 업적. */
    public record SavedDiaryResult(BegaDiary diary, List<Achievement> unlockedAchievements) {
    }

    /**
     * 다이어리 저장과 직관 업적 부여를 하나의 트랜잭션으로 수행한다.
     * 업적 부여가 실패하면 다이어리 저장도 롤백되므로, 클라이언트가 재시도해도
     * "실패했는데 이미 저장돼 있는" 상태(DiaryAlreadyExistsException)가 생기지 않는다.
     */
    @CacheEvict(value = CacheConfig.DIARY_STATS, key = "#userId")
    @Transactional
    public SavedDiaryResult saveWithAttendanceAchievements(Long userId, DiaryRequestDto requestDto) {
        BegaDiary savedDiary = save(userId, requestDto);
        int totalAttendances = diaryRepository.countByUserIdAndType(userId, DiaryType.ATTENDED);
        List<Achievement> unlocked = achievementService.checkAttendanceAchievements(userId, totalAttendances);
        return new SavedDiaryResult(savedDiary, unlocked);
    }

    // 다이어리 저장
    @CacheEvict(value = CacheConfig.DIARY_STATS, key = "#userId")
    @Transactional
    public BegaDiary save(Long userId, DiaryRequestDto requestDto) {
        if (userId == null) {
            throw new IllegalArgumentException("User ID cannot be null");
        }
        // 1. 날짜 파싱
        LocalDate diaryDate = LocalDate.parse(requestDto.getDate());

        UserEntity user = this.userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));

        // 2. 중복 체크
        if (diaryRepository.existsByUserAndDiaryDate(user, diaryDate)) {
            throw new DiaryAlreadyExistsException(
                    diaryDate + "에 이미 다이어리가 작성되어 있습니다.");
        }

        // 3. Enum 변환
        DiaryType diaryType = resolveDiaryType(requestDto.getType(), DEFAULT_DIARY_TYPE);
        DiaryEmoji mood = resolveMood(requestDto.getEmojiName(), diaryType);
        DiaryWinning winning = resolveWinning(diaryType, requestDto.getWinningName());

        // 4. 빌더로 엔티티 생성
        if (requestDto.getGameId() == null) {
            throw new GameNotFoundException();
        }

        GameEntity game = gameService.getGameById(requestDto.getGameId());
        if (game == null) {
            throw new GameNotFoundException();
        }

        String team = buildTeamLabel(game);

        List<String> normalizedPhotoPaths = diaryType == DiaryType.ATTENDED
                ? normalizeDiaryPhotoPathsForCreate(requestDto.getPhotos(), userId)
                : List.of();
        mediaLinkService.resolveReadyAssets(userId, MediaDomain.DIARY, normalizedPhotoPaths);

        BegaDiary diary = BegaDiary.builder()
                .diaryDate(diaryDate)
                .memo(requestDto.getMemo())
                .mood(mood)
                .type(diaryType)
                .winning(winning)
                .photoUrls(normalizedPhotoPaths)
                .game(game)
                .team(team)
                .stadium(game.getStadium())
                .user(user)
                .section(diaryType == DiaryType.ATTENDED ? requestDto.getSection() : null)
                .block(diaryType == DiaryType.ATTENDED ? requestDto.getBlock() : null)
                .seatRow(diaryType == DiaryType.ATTENDED ? requestDto.getSeatRow() : null)
                .seatNumber(diaryType == DiaryType.ATTENDED ? requestDto.getSeatNumber() : null)
                .build();

        if (diaryType == DiaryType.ATTENDED) {
            applyTicketVerification(diary, game, diaryDate, requestDto.getTicketVerificationToken());
        }

        // 5. DB 저장
        BegaDiary savedDiary = Objects.requireNonNull(diaryRepository.save(Objects.requireNonNull(diary)));
        mediaLinkService.syncDiaryLinks(savedDiary.getId(), userId, normalizedPhotoPaths);
        return savedDiary;
    }

    @Async
    @Transactional
    public CompletableFuture<List<String>> addImages(Long diaryId, Long userId, List<MultipartFile> images) {
        if (diaryId == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Diary ID cannot be null"));
        }
        if (images == null || images.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }

        try {
            diaryQueryService.requireOwnedDiary(diaryId, userId);

            // 이미지 업로드
            List<String> uploadedPaths = imageService.uploadDiaryImages(userId, diaryId, images)
                    .block();

            if (uploadedPaths == null || uploadedPaths.isEmpty()) {
                return CompletableFuture.completedFuture(List.of());
            }

            BegaDiary diary = diaryQueryService.requireOwnedDiaryForUpdate(diaryId, userId);
            entityManager.refresh(diary, LockModeType.PESSIMISTIC_WRITE);

            // DB 업데이트 (기존 이미지 + 새 이미지)
            List<String> allPaths = new ArrayList<>();
            if (diary.getPhotoUrls() != null) {
                allPaths.addAll(normalizeDiaryPhotoPathsForUpdate(diary.getPhotoUrls(), userId, diaryId));
            }
            allPaths.addAll(uploadedPaths);
            diary.updateDiary(
                    diary.getMemo(),
                    diary.getMood(),
                    diary.getType(),
                    allPaths,
                    diary.getGame(),
                    diary.getTeam(),
                    diary.getStadium(),
                    diary.getWinning(),
                    diary.getSection(),
                    diary.getBlock(),
                    diary.getSeatRow(),
                    diary.getSeatNumber());

            mediaLinkService.syncDiaryLinks(diaryId, userId, allPaths);
            diaryRepository.save(diary);
            log.info("✅ [Async] 다이어리 이미지 업로드 및 DB 업데이트 성공: diaryId={}, 총 경로 수={}", diaryId, allPaths.size());
            return CompletableFuture.completedFuture(Objects.requireNonNull(uploadedPaths));

        } catch (Exception e) {
            log.error("❌ [Async] 다이어리 이미지 추가 중 치명적 오류 발생: diaryId={}, error={}", diaryId, e.getMessage(), e);
            return CompletableFuture.failedFuture(new ImageProcessingException(e.getMessage()));
        }
    }

    // 다이어리 수정
    @CacheEvict(value = CacheConfig.DIARY_STATS, key = "#userId")
    @Transactional
    public BegaDiary update(Long id, Long userId, DiaryRequestDto requestDto) {
        if (id == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        BegaDiary diary = diaryQueryService.requireOwnedDiaryForUpdate(id, userId);

        DiaryType diaryType = resolveDiaryType(requestDto.getType(), diary.getType());
        DiaryEmoji mood = resolveMood(requestDto.getEmojiName(), diaryType);
        DiaryWinning winning = resolveWinning(diaryType, requestDto.getWinningName());
        GameEntity game = diary.getGame();
        if (requestDto.getGameId() != null) {
            game = gameService.getGameById(requestDto.getGameId());
            if (game == null) {
                throw new GameNotFoundException();
            }
        }

        String updatedTeam = game != null ? buildTeamLabel(game) : diary.getTeam();
        String updatedStadium = game != null ? game.getStadium() : diary.getStadium();
        boolean identityChanged = hasTicketIdentityChanged(diary, game, updatedStadium);

        List<String> normalizedPhotoPaths = diaryType == DiaryType.ATTENDED
                ? normalizeDiaryPhotoPathsForUpdate(requestDto.getPhotos(), userId, diary.getId())
                : List.of();
        List<String> removedUnmanagedPaths = diary.getPhotoUrls() == null ? List.of() : diary.getPhotoUrls().stream()
                .filter(StringUtils::hasText)
                .filter(path -> normalizedPhotoPaths.stream().noneMatch(desired -> path.equals(desired)
                        || imageService.sameDiaryStorageObject(path, desired)))
                .filter(path -> !MediaDomain.DIARY.isManagedPath(path))
                .toList();
        if (!removedUnmanagedPaths.isEmpty()) {
            imageService.deleteDiaryImages(removedUnmanagedPaths, userId, diary.getId()).block();
        }
        mediaLinkService.resolveReadyAssets(userId, MediaDomain.DIARY, normalizedPhotoPaths);

        diary.updateDiary(
                requestDto.getMemo(),
                mood,
                diaryType,
                normalizedPhotoPaths,
                game,
                updatedTeam,
                updatedStadium,
                winning,
                diaryType == DiaryType.ATTENDED ? requestDto.getSection() : null,
                diaryType == DiaryType.ATTENDED ? requestDto.getBlock() : null,
                diaryType == DiaryType.ATTENDED ? requestDto.getSeatRow() : null,
                diaryType == DiaryType.ATTENDED ? requestDto.getSeatNumber() : null);

        if (diaryType == DiaryType.ATTENDED && StringUtils.hasText(requestDto.getTicketVerificationToken())) {
            applyTicketVerification(diary, game, diary.getDiaryDate(), requestDto.getTicketVerificationToken());
        } else if (diaryType == DiaryType.SCHEDULED || identityChanged) {
            diary.clearTicketVerification();
        }

        if (diaryType == DiaryType.ATTENDED) {
            seatViewService.processDiaryRewardIfEligible(diary);
        }
        mediaLinkService.syncDiaryLinks(diary.getId(), userId, normalizedPhotoPaths);

        return Objects.requireNonNull(diary);
    }

    // 다이어리 삭제
    @CacheEvict(value = CacheConfig.DIARY_STATS, key = "#userId")
    @Transactional
    public void delete(Long id, Long userId) {
        if (id == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        BegaDiary diary = diaryQueryService.requireOwnedDiaryForUpdate(id, userId);

        if (diary.getPhotoUrls() != null && !diary.getPhotoUrls().isEmpty()) {
            imageService.deleteDiaryImages(diary.getPhotoUrls(), userId, diary.getId()).block();
        }

        seatViewService.deleteByDiaryId(id);
        mediaLinkService.unlinkEntity(MediaDomain.DIARY, id);
        this.diaryRepository.delete(diary);
    }

    @Cacheable(value = CacheConfig.DIARY_STATS, key = "#userId", sync = true)
    public DiaryStatisticsDto getStatistics(Long userId) {
        return diaryStatisticsService.getStatistics(userId);
    }

    // 좌석 시야 사진 목록 조회 (공개 API용)
    public List<SeatViewPhotoDto> getSeatViewPhotos(String stadium, String section, int limit) {
        return seatViewService.getPublicSeatViews(stadium, section, limit);
    }

    private List<String> normalizeDiaryPhotoPathsForCreate(List<String> photoPaths, Long userId) {
        if (photoPaths == null || photoPaths.isEmpty()) {
            return List.of();
        }
        return imageService.normalizeDiaryStoragePathsForWrite(photoPaths, userId, null, false);
    }

    private List<String> normalizeDiaryPhotoPathsForUpdate(List<String> photoPaths, Long userId, Long diaryId) {
        if (photoPaths == null || photoPaths.isEmpty()) {
            return List.of();
        }
        return imageService.normalizeDiaryStoragePathsForWrite(photoPaths, userId, diaryId, true);
    }

    private DiaryType resolveDiaryType(String typeName, DiaryType fallback) {
        if (!StringUtils.hasText(typeName)) {
            return fallback;
        }
        try {
            return DiaryType.valueOf(typeName.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid diary type: " + typeName, e);
        }
    }

    private DiaryEmoji resolveMood(String emojiName, DiaryType diaryType) {
        if (diaryType == DiaryType.SCHEDULED && !StringUtils.hasText(emojiName)) {
            return DEFAULT_SCHEDULED_MOOD;
        }
        return DiaryEmoji.fromKoreanName(emojiName);
    }

    private DiaryWinning resolveWinning(DiaryType diaryType, String winningName) {
        if (diaryType == DiaryType.SCHEDULED) {
            return null;
        }
        if (!StringUtils.hasText(winningName)) {
            throw new WinningNameNotFoundException();
        }
        try {
            return DiaryWinning.valueOf(winningName.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new WinningNameNotFoundException();
        }
    }

    private String buildTeamLabel(GameEntity game) {
        String homeTeamKorean = BaseballConstants.getTeamKoreanName(game.getHomeTeam());
        String awayTeamKorean = BaseballConstants.getTeamKoreanName(game.getAwayTeam());
        return homeTeamKorean + " vs " + awayTeamKorean;
    }

    private void applyTicketVerification(
            BegaDiary diary,
            GameEntity game,
            LocalDate diaryDate,
            String ticketVerificationToken) {
        if (!StringUtils.hasText(ticketVerificationToken)) {
            return;
        }

        TicketInfo ticketInfo = ticketVerificationTokenStore.peekToken(ticketVerificationToken);
        if (ticketInfo == null) {
            throw new IllegalArgumentException("유효한 티켓 인증 토큰이 없습니다.");
        }

        boolean gameMatches = Objects.equals(ticketInfo.getGameId(), game != null ? game.getId() : null);
        boolean dateMatches = Objects.equals(ticketInfo.getDate(), diaryDate != null ? diaryDate.toString() : null);
        boolean stadiumMatches = !StringUtils.hasText(ticketInfo.getStadium())
                || Objects.equals(ticketInfo.getStadium(), game != null ? game.getStadium() : diary.getStadium());

        if (!gameMatches || !dateMatches || !stadiumMatches) {
            throw new IllegalArgumentException("티켓 인증 정보가 선택한 경기와 일치하지 않습니다.");
        }

        TicketInfo consumed = ticketVerificationTokenStore.consumeToken(ticketVerificationToken);
        if (consumed == null) {
            throw new IllegalArgumentException("이미 사용했거나 만료된 티켓 인증 토큰입니다.");
        }

        diary.markTicketVerified(LocalDateTime.now());
    }

    private boolean hasTicketIdentityChanged(BegaDiary existingDiary, GameEntity nextGame, String nextStadium) {
        Long existingGameId = existingDiary.getGame() != null ? existingDiary.getGame().getId() : null;
        Long nextGameId = nextGame != null ? nextGame.getId() : null;
        if (!Objects.equals(existingGameId, nextGameId)) {
            return true;
        }
        return !Objects.equals(existingDiary.getStadium(), nextStadium);
    }
}
