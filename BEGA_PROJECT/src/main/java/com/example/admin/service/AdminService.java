package com.example.admin.service;

import com.example.admin.dto.AdminMateDto;
import com.example.admin.dto.AdminNonCanonicalCleanupTrackerDto;
import com.example.admin.dto.AdminNonCanonicalCleanupTrackerUpsertRequest;
import com.example.admin.dto.AdminPostDto;
import com.example.admin.dto.AdminReportActionReq;
import com.example.admin.dto.AdminReportAppealDecisionReq;
import com.example.admin.dto.AdminReportAppealReq;
import com.example.admin.dto.AdminReportDto;
import com.example.admin.dto.AdminStatsDto;
import com.example.admin.dto.AdminUserDto;
import com.example.admin.entity.AuditLog;
import com.example.admin.repository.AdminNonCanonicalCleanupTrackerRepository;
import com.example.admin.repository.AuditLogRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.AccountDeletionContentService;
import com.example.auth.service.AccountDeletionFinalizationService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostAuthorCountProjection;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerReportRepo;
import com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository;
import com.example.cheerboard.service.CheerPostService;
import com.example.mate.entity.Party;
import com.example.mate.repository.PartyRepository;
import com.example.media.repository.MediaAssetRepository;
import com.example.prediction.GameInningScoreRequestDto;
import com.example.prediction.GameScoreSyncBatchResultDto;
import com.example.prediction.GameScoreSyncResultDto;
import com.example.prediction.GameStatusMismatchBatchResultDto;
import com.example.prediction.GameStatusRepairBatchResultDto;
import com.example.prediction.PredictionService;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 관리자 서비스
 */
@Service
@Slf4j
public class AdminService {

    private final UserRepository userRepository;
    private final CheerPostRepo cheerPostRepository;
    private final CheerReportRepo cheerReportRepo;
    private final MediaAssetRepository mediaAssetRepository;
    private final ReportEvidenceMediaRetentionRepository evidenceRetentionRepository;
    private final PartyRepository partyRepository;
    private final CacheManager cacheManager;
    private final AuditLogRepository auditLogRepository;
    private final AdminNonCanonicalCleanupTrackerRepository nonCanonicalCleanupTrackerRepository;
    private final PredictionService predictionService;
    private final CheerPostService cheerPostService;
    private final AdminUserDeletionPreparationService deletionPreparationService;
    private final AccountDeletionFinalizationService deletionFinalizationService;
    private final AccountDeletionContentService accountDeletionContentService;
    private final AdminMateDeletionGuard mateDeletionGuard;
    private final AdminReportService adminReportService;
    private final AdminCleanupTrackerService adminCleanupTrackerService;

    private static final int POST_COUNT_AUTHOR_BATCH_SIZE = 900;

    public AdminService(
            UserRepository userRepository,
            CheerPostRepo cheerPostRepository,
            CheerReportRepo cheerReportRepo,
            MediaAssetRepository mediaAssetRepository,
            ReportEvidenceMediaRetentionRepository evidenceRetentionRepository,
            PartyRepository partyRepository,
            CacheManager cacheManager,
            AuditLogRepository auditLogRepository,
            AdminNonCanonicalCleanupTrackerRepository nonCanonicalCleanupTrackerRepository,
            PredictionService predictionService,
            CheerPostService cheerPostService,
            AdminUserDeletionPreparationService deletionPreparationService,
            AccountDeletionFinalizationService deletionFinalizationService,
            AccountDeletionContentService accountDeletionContentService,
            AdminMateDeletionGuard mateDeletionGuard) {
        this(
                userRepository,
                cheerPostRepository,
                cheerReportRepo,
                mediaAssetRepository,
                evidenceRetentionRepository,
                partyRepository,
                cacheManager,
                auditLogRepository,
                nonCanonicalCleanupTrackerRepository,
                predictionService,
                cheerPostService,
                deletionPreparationService,
                deletionFinalizationService,
                accountDeletionContentService,
                mateDeletionGuard,
                null,
                null);
    }

    @Autowired
    public AdminService(
            UserRepository userRepository,
            CheerPostRepo cheerPostRepository,
            CheerReportRepo cheerReportRepo,
            MediaAssetRepository mediaAssetRepository,
            ReportEvidenceMediaRetentionRepository evidenceRetentionRepository,
            PartyRepository partyRepository,
            CacheManager cacheManager,
            AuditLogRepository auditLogRepository,
            AdminNonCanonicalCleanupTrackerRepository nonCanonicalCleanupTrackerRepository,
            PredictionService predictionService,
            CheerPostService cheerPostService,
            AdminUserDeletionPreparationService deletionPreparationService,
            AccountDeletionFinalizationService deletionFinalizationService,
            AccountDeletionContentService accountDeletionContentService,
            AdminMateDeletionGuard mateDeletionGuard,
            @Nullable AdminReportService adminReportService,
            @Nullable AdminCleanupTrackerService adminCleanupTrackerService) {
        this.userRepository = userRepository;
        this.cheerPostRepository = cheerPostRepository;
        this.cheerReportRepo = cheerReportRepo;
        this.mediaAssetRepository = mediaAssetRepository;
        this.evidenceRetentionRepository = evidenceRetentionRepository;
        this.partyRepository = partyRepository;
        this.cacheManager = cacheManager;
        this.auditLogRepository = auditLogRepository;
        this.nonCanonicalCleanupTrackerRepository = nonCanonicalCleanupTrackerRepository;
        this.predictionService = predictionService;
        this.cheerPostService = cheerPostService;
        this.deletionPreparationService = deletionPreparationService;
        this.deletionFinalizationService = deletionFinalizationService;
        this.accountDeletionContentService = accountDeletionContentService;
        this.mateDeletionGuard = mateDeletionGuard;
        this.adminReportService = adminReportService != null
                ? adminReportService
                : new AdminReportService(
                        userRepository,
                        cheerPostRepository,
                        cheerReportRepo,
                        mediaAssetRepository,
                        evidenceRetentionRepository,
                        auditLogRepository,
                        accountDeletionContentService);
        this.adminCleanupTrackerService = adminCleanupTrackerService != null
                ? adminCleanupTrackerService
                : new AdminCleanupTrackerService(nonCanonicalCleanupTrackerRepository);
    }

    /**
     * 대시보드 통계 조회
     */
    public AdminStatsDto getStats() {
        long totalUsers = userRepository.count();
        long totalPosts = cheerPostRepository.count();
        long totalMates = partyRepository.count();

        return Objects.requireNonNull(AdminStatsDto.builder()
                .totalUsers(totalUsers)
                .totalPosts(totalPosts)
                .totalMates(totalMates)
                .build());
    }

    /**
     * 유저 목록 조회 (검색 기능 포함) - ID 순
     */
    public List<AdminUserDto> getUsers(String search) {
        List<UserEntity> users;

        if (search != null && !search.trim().isEmpty()) {
            // 이메일 또는 이름으로 검색
            users = userRepository.findByEmailContainingOrNameContainingOrderByIdAsc(
                    search.trim(),
                    search.trim());
        } else {
            // 🔥 전체 조회 (ID 순)
            users = userRepository.findAllByOrderByIdAsc();
        }

        if (users.isEmpty()) {
            return new ArrayList<>();
        }

        List<Long> userIds = users.stream()
                .map(user -> Objects.requireNonNull(user.getId(), "User ID must not be null"))
                .collect(Collectors.toList());
        Map<Long, Long> postCounts = new HashMap<>();
        for (int start = 0; start < userIds.size(); start += POST_COUNT_AUTHOR_BATCH_SIZE) {
            int end = Math.min(start + POST_COUNT_AUTHOR_BATCH_SIZE, userIds.size());
            List<CheerPostAuthorCountProjection> counts = cheerPostRepository.findPostCountsByAuthorIds(
                    userIds.subList(start, end));
            counts.forEach(count -> postCounts.put(count.getAuthorId(), count.getPostCount()));
        }

        return Objects.requireNonNull(users.stream()
                .map(user -> convertToAdminUserDto(user, postCounts.getOrDefault(user.getId(), 0L)))
                .collect(Collectors.toList()));
    }

    /**
     * 게시글 목록 조회 (최신순)
     */
    public List<AdminPostDto> getPosts() {
        // 🔥 createdAt 기준 내림차순 정렬
        List<CheerPost> posts = cheerPostRepository.findAllByOrderByCreatedAtDesc();

        return Objects.requireNonNull(posts.stream()
                .map(this::convertToAdminPostDto)
                .collect(Collectors.toList()));
    }

    /**
     * CheerPost → AdminPostDto 변환
     */
    private AdminPostDto convertToAdminPostDto(CheerPost post) {
        // 🔥 HOT 판단 로직: 좋아요 10개 이상 또는 조회수 100 이상
        boolean isHot = post.getLikeCount() >= 10 || post.getViews() >= 100;

        return Objects.requireNonNull(AdminPostDto.builder()
                .id(post.getId())
                .team(post.getTeamId())
                .content(post.getContent())
                .author(post.getAuthor().getName())
                .createdAt(post.getCreatedAt())
                .likeCount(post.getLikeCount())
                .commentCount(post.getCommentCount())
                .views(post.getViews())
                .isHot(isHot)
                .build());
    }

    /**
     * 메이트 목록 조회 (최신순)
     */
    public List<AdminMateDto> getMates() {
        List<Party> parties = partyRepository.findAllByOrderByCreatedAtDesc();

        return Objects.requireNonNull(parties.stream()
                .map(this::convertToAdminMateDto)
                .collect(Collectors.toList()));
    }

    /**
     * Party → AdminMateDto 변환
     */
    private AdminMateDto convertToAdminMateDto(Party party) {
        return Objects.requireNonNull(AdminMateDto.builder()
                .id(party.getId())
                .teamId(party.getTeamId())
                .title(party.getDescription().length() > 30
                        ? party.getDescription().substring(0, 30) + "..."
                        : party.getDescription()) // 설명을 제목처럼 사용
                .stadium(party.getStadium())
                .gameDate(party.getGameDate())
                .currentMembers(party.getCurrentParticipants())
                .maxMembers(party.getMaxParticipants())
                .status(party.getStatus().name().toLowerCase()) // PENDING → pending
                .createdAt(party.getCreatedAt())
                .hostName(party.getHostName())
                .homeTeam(party.getHomeTeam())
                .awayTeam(party.getAwayTeam())
                .section(party.getSection())
                .build());
    }

    /**
     * 사용자 삭제를 비활성화 + due marker 기록 후 공통 finalizer에 위임한다.
     * finalizer는 별도 트랜잭션이므로 실패해도 scheduler가 due marker를 재시도할 수 있다.
     * 게시물 purge 대기로 보류되면 DEFERRED를 돌려주어 호출자가 완료가 아님을 알 수 있게 한다.
     */
    public AccountDeletionFinalizationService.Outcome deleteUser(Long userId, Long adminId) {
        Long requiredUserId = Objects.requireNonNull(userId, "userId must not be null");
        deletionPreparationService.disableForDeletion(requiredUserId, adminId);
        return deletionFinalizationService.finalizeImmediatelyAfterAdminDeletion(requiredUserId, adminId);
    }

    /**
     * 응원 게시글 삭제
     *
     * @param postId  삭제할 게시글 ID
     * @param adminId 삭제를 수행하는 관리자 ID (감사 로그용, nullable)
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePost(Long postId, Long adminId) {
        Long id = Objects.requireNonNull(postId, "postId must not be null");
        Consumer<CheerPost> auditAction = post -> {
            if (adminId == null) {
                return;
            }
            AuditLog auditLog = AuditLog.builder()
                    .adminId(adminId)
                    .targetUserId(post.getAuthor().getId())
                    .action(AuditLog.AuditAction.DELETE_POST)
                    .oldValue(post.getContent())
                    .newValue(null)
                    .description("게시글 삭제 (ID: " + id + ")")
                    .build();
            auditLogRepository.save(Objects.requireNonNull(auditLog));
        };
        cheerPostService.deletePostByAdmin(id, auditAction);
        if (adminId != null) {
            log.info("Post {} soft-deleted by admin {}.", id, adminId);
        }
    }

    /**
     * 메이트 모임 삭제
     *
     * @param mateId  삭제할 메이트 모임 ID
     * @param adminId 삭제를 수행하는 관리자 ID (감사 로그용, nullable)
     */
    @Transactional
    public void deleteMate(Long mateId, Long adminId) {
        Long id = Objects.requireNonNull(mateId, "mateId must not be null");

        Party party = partyRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("메이트 모임을 찾을 수 없습니다."));

        mateDeletionGuard.ensureNoLinkedRecords(id);

        String partyDesc = party.getDescription();
        Long hostId = party.getHostId();

        partyRepository.delete(party);

        // 감사 로그 기록
        if (adminId != null) {
            AuditLog auditLog = AuditLog.builder()
                    .adminId(adminId)
                    .targetUserId(hostId)
                    .action(AuditLog.AuditAction.DELETE_MATE)
                    .oldValue(partyDesc)
                    .newValue(null)
                    .description("메이트 모임 삭제 (ID: " + mateId + ")")
                    .build();
            auditLogRepository.save(Objects.requireNonNull(auditLog));
            log.info("Mate {} deleted by admin {}. Description: {}", mateId, adminId, partyDesc);
        }
    }

    @Transactional(readOnly = true)
    public Page<AdminReportDto> getReports(
            String status,
            String reason,
            LocalDate fromDate,
            LocalDate toDate,
            int page,
            int size) {
        return adminReportService.getReports(status, reason, fromDate, toDate, page, size);
    }

    @Transactional(readOnly = true)
    public AdminReportDto getReport(Long reportId) {
        return adminReportService.getReport(reportId);
    }

    @Transactional
    public AdminReportDto handleReport(Long reportId, AdminReportActionReq req, Long adminId) {
        return adminReportService.handleReport(reportId, req, adminId);
    }

    @Transactional
    public AdminReportDto requestAppeal(Long reportId, AdminReportAppealReq req, Long userId) {
        return adminReportService.requestAppeal(reportId, req, userId);
    }

    @Transactional
    public AdminReportDto decideReportAppeal(
            Long reportId,
            AdminReportAppealDecisionReq req,
            Long adminId) {
        return adminReportService.decideReportAppeal(reportId, req, adminId);
    }

    /**
     * UserEntity → AdminUserDto 변환
     */
    private AdminUserDto convertToAdminUserDto(UserEntity user, long postCount) {
        Long userId = Objects.requireNonNull(user.getId(), "User ID must not be null");
        String email = Objects.requireNonNull(user.getEmail(), "User email must not be null");
        String name = Objects.requireNonNull(user.getName(), "User name must not be null");

        return Objects.requireNonNull(AdminUserDto.builder()
                .id(userId)
                .email(email)
                .name(name)
                .favoriteTeam(user.getFavoriteTeam() != null ? user.getFavoriteTeam().getTeamId() : null)
                .createdAt(user.getCreatedAt())
                .postCount(postCount)
                .role(user.getRole())
                .build());
    }

    /**
     * 캐시 통계 조회 (관리자 전용)
     */
    public Map<String, Object> getCacheStats() {
        Map<String, Object> result = new LinkedHashMap<>();

        var cacheNames = cacheManager.getCacheNames();
        for (String cacheName : cacheNames) {
            if (cacheName == null) {
                continue;
            }
            org.springframework.cache.Cache cache = cacheManager.getCache(Objects.requireNonNull(cacheName));
            if (cache != null) {
                Object nativeCache = cache.getNativeCache();
                if (nativeCache instanceof Cache<?, ?> caffeineCache) {
                    CacheStats stats = caffeineCache.stats();
                    Map<String, Object> cacheInfo = new LinkedHashMap<>();
                    cacheInfo.put("size", caffeineCache.estimatedSize());
                    cacheInfo.put("hitCount", stats.hitCount());
                    cacheInfo.put("missCount", stats.missCount());
                    cacheInfo.put("hitRate", String.format("%.2f%%", stats.hitRate() * 100));
                    cacheInfo.put("evictionCount", stats.evictionCount());
                    result.put(Objects.requireNonNull(cacheName), cacheInfo);
                }
            }
        }

        return result;
    }

    public int upsertInningScores(String gameId, List<GameInningScoreRequestDto> scores) {
        return predictionService.upsertInningScores(gameId, scores);
    }

    public GameScoreSyncResultDto syncGameSnapshot(String gameId) {
        return predictionService.syncGameSnapshot(gameId);
    }

    public GameScoreSyncBatchResultDto syncGameSnapshotsByDateRange(LocalDate startDate, LocalDate endDate) {
        return predictionService.syncGameSnapshotsByDateRange(startDate, endDate);
    }

    public GameStatusMismatchBatchResultDto findGameStatusMismatchesByDateRange(LocalDate startDate, LocalDate endDate) {
        return predictionService.findGameStatusMismatchesByDateRange(startDate, endDate);
    }

    public GameStatusRepairBatchResultDto repairGameStatusMismatchesByDateRange(
            LocalDate startDate,
            LocalDate endDate,
            boolean dryRun
    ) {
        return predictionService.repairGameStatusMismatchesByDateRange(startDate, endDate, dryRun);
    }

    @Transactional(readOnly = true)
    public List<AdminNonCanonicalCleanupTrackerDto> getNonCanonicalCleanupTrackers() {
        return adminCleanupTrackerService.getNonCanonicalCleanupTrackers();
    }

    @Transactional
    public AdminNonCanonicalCleanupTrackerDto upsertNonCanonicalCleanupTracker(
            LocalDate startDate,
            LocalDate endDate,
            AdminNonCanonicalCleanupTrackerUpsertRequest request,
            Long adminId
    ) {
        return adminCleanupTrackerService.upsertNonCanonicalCleanupTracker(startDate, endDate, request, adminId);
    }

    @Transactional
    public void deleteNonCanonicalCleanupTracker(LocalDate startDate, LocalDate endDate) {
        adminCleanupTrackerService.deleteNonCanonicalCleanupTracker(startDate, endDate);
    }
}
