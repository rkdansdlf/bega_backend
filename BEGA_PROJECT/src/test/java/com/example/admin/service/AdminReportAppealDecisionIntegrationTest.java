package com.example.admin.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.example.admin.dto.AdminReportActionReq;
import com.example.admin.dto.AdminReportAppealDecision;
import com.example.admin.dto.AdminReportAppealDecisionReq;
import com.example.admin.dto.AdminReportAppealReq;
import com.example.admin.entity.AuditLog;
import com.example.admin.repository.AdminNonCanonicalCleanupTrackerRepository;
import com.example.admin.repository.AuditLogRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.AccountDeletionContentService;
import com.example.auth.service.AccountContentAnonymizationRetryService;
import com.example.auth.service.ModerationHoldAlertService;
import com.example.auth.service.AccountDeletionFinalizationService;
import com.example.auth.service.ModerationHoldAlertService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostReport;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.domain.ReportReason;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerReportRepo;
import com.example.cheerboard.service.CheerPostService;
import com.example.cheerboard.storage.service.ImageService;
import com.example.common.exception.ConflictBusinessException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.media.entity.MediaDomain;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.service.AccountCheerAssetVerifier;
import com.example.media.service.MediaUploadService;
import com.example.mate.repository.PartyRepository;
import com.example.prediction.PredictionService;
import com.example.support.HibernateQueryCountSupport;
import com.example.support.HibernateStatisticsTestConfig;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@Import({AdminService.class, com.example.cheerboard.service.CheerInteractionService.class, AccountDeletionContentService.class, AccountCheerAssetVerifier.class, AccountContentAnonymizationRetryService.class, ModerationHoldAlertService.class, HibernateStatisticsTestConfig.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin_appeal_decision;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=30000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.show_sql=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdminReportAppealDecisionIntegrationTest {

    private static final long TIMEOUT_SECONDS = 10;

    @Autowired private AdminService adminService;
    @Autowired private com.example.cheerboard.service.CheerInteractionService interactionService;
    @Autowired private AccountContentAnonymizationRetryService contentRetryService;
    @Autowired private UserRepository userRepository;
    @Autowired private TeamRepository teamRepository;
    @Autowired private CheerPostRepo postRepository;
    @Autowired private CheerReportRepo reportRepository;
    @Autowired private MediaAssetRepository mediaAssetRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbcTemplate;

    @MockitoBean private PartyRepository partyRepository;
    @MockitoBean private CacheManager cacheManager;
    @MockitoBean private AuditLogRepository auditLogRepository;
    @MockitoBean private AdminNonCanonicalCleanupTrackerRepository cleanupTrackerRepository;
    @MockitoBean private PredictionService predictionService;
    @MockitoBean private CheerPostService cheerPostService;
    @MockitoBean private ImageService imageService;
    @MockitoBean private com.example.cheerboard.storage.config.StorageConfig storageConfig;
    @MockitoBean private AdminUserDeletionPreparationService deletionPreparationService;
    @MockitoBean private AccountDeletionFinalizationService deletionFinalizationService;
    @MockitoBean private AdminMateDeletionGuard mateDeletionGuard;
    @MockitoBean private MediaUploadService mediaUploadService;
    @MockitoBean private com.example.auth.service.BlockService blockService;
    @MockitoBean private com.example.auth.service.PublicVisibilityVerifier publicVisibilityVerifier;
    @MockitoBean private com.example.notification.service.NotificationService notificationService;
    @MockitoBean private com.example.cheerboard.service.PermissionValidator permissionValidator;

    @Test
    void adminReportListingFetchesPostAndReporterWithoutPerRowQueries() {
        Long softDeletedReportId = createReportListingFixtures(ReportReason.ADVERTISEMENT);
        Statistics statistics = HibernateQueryCountSupport.reset(entityManagerFactory);

        var result = adminService.getReports(null, "ADVERTISEMENT", null, null, 0, 4);

        assertThat(result.getContent()).hasSize(4);
        assertThat(result.getTotalElements()).isEqualTo(4);
        assertThat(result.getContent()).extracting(dto -> dto.getPostPreview()).containsExactlyInAnyOrder(
                "synthetic report post 0", "synthetic report post 1", "synthetic report post 2", null);
        assertThat(result.getContent()).extracting(dto -> dto.getReporterHandle())
                .hasSize(4)
                .allMatch(handle -> handle.startsWith("qreporter"));
        assertThat(statistics.getPrepareStatementCount())
                .as("admin report page and count query statements")
                .isLessThanOrEqualTo(2);

        var softDeletedDetail = adminService.getReport(softDeletedReportId);
        assertThat(softDeletedDetail.getId()).isEqualTo(softDeletedReportId);
        assertThat(softDeletedDetail.getPostId()).isNull();
        assertThat(softDeletedDetail.getPostPreview()).isNull();
    }

    @Test
    void adminReportPagesUseReportIdAsStableTieBreakerWhenCreatedAtMatches() {
        Long latestReportId = createReportListingFixtures(ReportReason.SPAM);

        LocalDate fixtureDate = LocalDate.of(2025, 1, 1);
        var firstPage = adminService.getReports(null, "SPAM", fixtureDate, fixtureDate, 0, 2);
        var secondPage = adminService.getReports(null, "SPAM", fixtureDate, fixtureDate, 1, 2);

        assertThat(firstPage.getTotalElements()).isEqualTo(4);
        assertThat(firstPage.getContent().get(0).getId()).isEqualTo(latestReportId);
        assertThat(firstPage.getContent().get(0).getId())
                .isGreaterThan(firstPage.getContent().get(1).getId());
        assertThat(firstPage.getContent().get(1).getId())
                .isGreaterThan(secondPage.getContent().get(0).getId());
        assertThat(secondPage.getContent().get(0).getId())
                .isGreaterThan(secondPage.getContent().get(1).getId());
    }

    @Test
    void accountContentAndOwnedMediaRemainUntilTheLastRelatedCaseIsClosed() {
        Fixture fixture = createFixture(true);
        AdminReportAppealDecisionReq accepted = new AdminReportAppealDecisionReq(AdminReportAppealDecision.ACCEPTED);

        adminService.decideReportAppeal(fixture.firstReportId(), accepted, null);

        assertThat(readPostContent(fixture.postId())).isEqualTo("synthetic moderation evidence");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("synthetic unrelated content");
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());

        transaction().execute(status -> {
            CheerPostReport otherCase = reportRepository.findByIdForWrite(fixture.otherReportId()).orElseThrow();
            otherCase.setStatus(CheerPostReport.ReportStatus.CLOSED);
            reportRepository.saveAndFlush(otherCase);
            return null;
        });

        adminService.decideReportAppeal(fixture.firstReportId(), accepted, null);

        assertThat(readPostContent(fixture.postId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        // A reported post keeps its media linked and is passed to cleanup as protected.
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService).deleteOwnedAssetsForAccount(fixture.ownerId(), java.util.Set.of(fixture.postId()));
    }

    @Test
    void resolvingTheLastOpenReportAnonymizesDeletedOwnerContentAndOwnedMedia() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });

        adminService.handleReport(
                fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic resolution", null),
                9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        // A reported post keeps its media linked and is passed to cleanup as protected.
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService).deleteOwnedAssetsForAccount(fixture.ownerId(), java.util.Set.of(fixture.postId()));
    }

    @Test
    void restoreRejectsPostAfterPurgeHasStarted() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ?, purge_started_at = ? WHERE id = ?",
                true, LocalDateTime.now(), fixture.postId());
        assertThatThrownBy(() -> adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.RESTORE, "synthetic", null), 9001L))
                .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT deleted FROM cheer_post WHERE id = ?", Boolean.class, fixture.postId()))
                .isTrue();
    }

    @Test
    void newReportSucceedsWhenEvidenceDeletionHasNotStarted() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE users SET enabled = ?, pending_deletion = ?, locked = ? WHERE id = ?",
                true, false, false, fixture.ownerId());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity reporter = userRepository.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID())
                .handle("r" + suffix).name("Synthetic").email(suffix + "@example.test")
                .role("ROLE_USER").enabled(true).build());

        transaction().execute(status -> interactionService.reportPost(fixture.unrelatedPostId(),
                new com.example.cheerboard.dto.ReportRequest(ReportReason.OTHER, "synthetic report"), reporter));

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cheer_post_reports WHERE post_id = ?",
                Integer.class, fixture.unrelatedPostId())).isEqualTo(1);
    }

    @Test
    void newReportWaitsForEvidenceClaimAndRejectsAfterCommit() throws Exception {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE users SET enabled = ?, pending_deletion = ?, locked = ? WHERE id = ?",
                true, false, false, fixture.ownerId());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity reporter = userRepository.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID())
                .handle("r" + suffix).name("Synthetic").email(suffix + "@example.test")
                .role("ROLE_USER").enabled(true).build());
        var ownerLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requestStarted = new CountDownLatch(1);
        var ownerSession = new AtomicLong();
        var reportSession = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var claim = workers.submit(() -> transaction().execute(status -> {
                ownerSession.set(currentSessionId());
                userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
                LocalDateTime now = LocalDateTime.now();
                jdbcTemplate.update("INSERT INTO report_evidence_media_retention (post_image_id, post_id, owner_user_id, storage_path, status, delete_started_at, attempt_count, created_at, updated_at, version) VALUES (?, ?, ?, ?, 'DELETE_PENDING', ?, 0, ?, ?, 0)",
                        Long.MAX_VALUE - fixture.postId(), fixture.postId(), fixture.ownerId(),
                        "synthetic/evidence/" + UUID.randomUUID(), now, now, now);
                ownerLocked.countDown();
                await(release);
                return null;
            }));
            assertThat(ownerLocked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            var report = workers.submit(() -> transaction().execute(status -> {
                reportSession.set(currentSessionId());
                requestStarted.countDown();
                return interactionService.reportPost(fixture.unrelatedPostId(),
                        new com.example.cheerboard.dto.ReportRequest(ReportReason.OTHER, "synthetic report"), reporter);
            }));
            assertThat(requestStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(reportSession.get(), ownerSession.get());
            release.countDown();
            claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThatThrownBy(() -> report.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ConflictBusinessException.class);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cheer_post_reports WHERE post_id = ?",
                    Integer.class, fixture.unrelatedPostId())).isZero();
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void appealWaitsForDeletionStartAndRejectsAfterClaimCommits() throws Exception {
        Fixture fixture = createFixture(false);
        var ownerLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requestStarted = new CountDownLatch(1);
        var ownerSession = new AtomicLong();
        var appealSession = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var claim = workers.submit(() -> transaction().execute(status -> {
                ownerSession.set(currentSessionId());
                userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
                LocalDateTime now = LocalDateTime.now();
                jdbcTemplate.update("INSERT INTO report_evidence_media_retention (post_image_id, post_id, owner_user_id, storage_path, status, delete_started_at, attempt_count, created_at, updated_at, version) VALUES (?, ?, ?, ?, 'DELETE_PENDING', ?, 0, ?, ?, 0)",
                        Long.MAX_VALUE - fixture.unrelatedPostId(), fixture.unrelatedPostId(), fixture.ownerId(),
                        "synthetic/evidence/" + UUID.randomUUID(), now, now, now);
                ownerLocked.countDown();
                await(release);
                return null;
            }));
            assertThat(ownerLocked.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            var appeal = workers.submit(() -> transaction().execute(status -> {
                appealSession.set(currentSessionId());
                requestStarted.countDown();
                return adminService.requestAppeal(fixture.firstReportId(), new AdminReportAppealReq("synthetic appeal"), null);
            }));
            assertThat(requestStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(appealSession.get(), ownerSession.get());
            release.countDown();
            claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertThatThrownBy(() -> appeal.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ConflictBusinessException.class);
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void newAppealIsRejectedAfterEvidenceDeletionStartsForAnotherPostOfOwner() {
        Fixture fixture = createFixture(false);
        LocalDateTime now = LocalDateTime.now();
        jdbcTemplate.update("INSERT INTO report_evidence_media_retention (post_image_id, post_id, owner_user_id, storage_path, status, delete_started_at, attempt_count, created_at, updated_at, version) VALUES (?, ?, ?, ?, 'DELETE_PENDING', ?, 0, ?, ?, 0)",
                Long.MAX_VALUE - fixture.unrelatedPostId(), fixture.unrelatedPostId(), fixture.ownerId(),
                "synthetic/evidence/" + UUID.randomUUID(), now, now, now);

        assertThatThrownBy(() -> adminService.requestAppeal(fixture.firstReportId(),
                new AdminReportAppealReq("synthetic appeal"), null))
                .isInstanceOf(ConflictBusinessException.class);
        CheerPostReport.AppealStatus appealStatus = transaction().execute(status ->
                reportRepository.findById(fixture.firstReportId()).orElseThrow().getAppealStatus());
        assertThat(appealStatus).isNotEqualTo(CheerPostReport.AppealStatus.REQUESTED);
    }

    @Test
    void newAppealIsRejectedWhileAnotherPostOfTheOwnerIsBeingPurged() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ?, purge_started_at = ? WHERE id = ?",
                true, LocalDateTime.now(), fixture.unrelatedPostId());
        assertThatThrownBy(() -> adminService.requestAppeal(fixture.firstReportId(),
                new AdminReportAppealReq("synthetic appeal"), null))
                .isInstanceOf(ConflictBusinessException.class);
        CheerPostReport.AppealStatus appealStatus = transaction().execute(status ->
                reportRepository.findById(fixture.firstReportId()).orElseThrow().getAppealStatus());
        assertThat(appealStatus).isEqualTo(CheerPostReport.AppealStatus.REVIEWING);
    }

    @Test
    void newAppealIsRejectedWhenAnOwnedAssetIsReservedByAnotherPostPurge() {
        Fixture fixture = createFixture(false);
        transaction().executeWithoutResult(status -> mediaAssetRepository.saveAndFlush(MediaAsset.builder()
                .ownerUserId(fixture.ownerId()).domain(MediaDomain.CHEER)
                .status(MediaAssetStatus.CHEER_PURGE_PENDING)
                .declaredContentType("image/png").declaredBytes(1L).declaredWidth(1).declaredHeight(1)
                .stagingObjectKey("synthetic/" + UUID.randomUUID())
                .uploadExpiresAt(LocalDateTime.now().plusHours(1)).build()));
        assertThatThrownBy(() -> adminService.requestAppeal(fixture.firstReportId(),
                new AdminReportAppealReq("synthetic appeal"), null))
                .isInstanceOf(ConflictBusinessException.class);
        CheerPostReport.AppealStatus appealStatus = transaction().execute(status ->
                reportRepository.findById(fixture.firstReportId()).orElseThrow().getAppealStatus());
        assertThat(appealStatus).isEqualTo(CheerPostReport.AppealStatus.REVIEWING);
    }

    @Test
    void closingReportCanReturnReporterAfterMediaClaimClearsPersistenceContext() {
        Fixture fixture = createFixture(false);
        transaction().executeWithoutResult(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
        });
        doAnswer(invocation -> {
            entityManager.flush();
            entityManager.clear();
            return 0;
        }).when(mediaUploadService).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());
        var result = adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic", null), null);
        // The stub must actually run, or the persistence-context clear this test exists for never happens.
        verify(mediaUploadService).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()),
                org.mockito.ArgumentMatchers.anySet());
        assertThat(result.getReporterHandle()).startsWith("r");
    }

    @Test
    void decidingAppealCanReturnReporterAfterMediaClaimClearsPersistenceContext() {
        Fixture fixture = createFixture(false);
        doAnswer(invocation -> {
            entityManager.flush();
            entityManager.clear();
            return 0;
        }).when(mediaUploadService).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());
        var result = adminService.decideReportAppeal(fixture.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.REJECTED), null);
        // The stub must actually run, or the persistence-context clear this test exists for never happens.
        verify(mediaUploadService).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()),
                org.mockito.ArgumentMatchers.anySet());
        assertThat(result.getReporterHandle()).startsWith("r");
    }

    @Test
    void unverifiedManagedImageHoldsAccountContentAndMediaWithoutAnyCleanup() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });
        // A managed cheer image with no owned, linked asset behind it: the verifier must hold the whole account.
        String path = "media/cheer/" + fixture.ownerId() + "/" + UUID.randomUUID() + ".webp";
        jdbcTemplate.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, is_thumbnail, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", fixture.unrelatedPostId(), path, "image/webp", 1L, false, java.time.Instant.now());

        adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic resolution", null), 9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("synthetic moderation evidence");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("synthetic unrelated content");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM post_images WHERE post_id = ?", Integer.class,
                fixture.unrelatedPostId())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNotNull();
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()),
                org.mockito.ArgumentMatchers.anySet());
    }

    @Test
    void ownedReadyAssetWithoutPostLinkStillHoldsAccountContentAndMedia() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });
        // The owner has a ready cheer asset for this path, but nothing links it to the post: still unverified.
        String path = "media/cheer/" + fixture.ownerId() + "/" + UUID.randomUUID() + ".webp";
        java.time.LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        jdbcTemplate.update("""
                INSERT INTO media_assets (owner_user_id, domain, status, object_key, declared_content_type,
                    declared_bytes, declared_width, declared_height, staging_object_key, upload_expires_at, created_at, updated_at)
                VALUES (?, 'CHEER', 'READY', ?, 'image/webp', 1, 1, 1, ?, ?, ?, ?)
                """, fixture.ownerId(), path, "staging/" + UUID.randomUUID(), now.plusHours(1), now, now);
        jdbcTemplate.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, is_thumbnail, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", fixture.unrelatedPostId(), path, "image/webp", 1L, false, java.time.Instant.now());

        adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic resolution", null), 9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("synthetic moderation evidence");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("synthetic unrelated content");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM post_images WHERE post_id = ?", Integer.class,
                fixture.unrelatedPostId())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNotNull();
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()),
                org.mockito.ArgumentMatchers.anySet());
    }

    @Test
    void ownedReadyAssetLinkedToThePostLetsTheAccountComplete() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });
        // Positive control: the same managed image, but its owned ready asset is linked to the post, so nothing holds.
        String path = "media/cheer/" + fixture.ownerId() + "/" + UUID.randomUUID() + ".webp";
        String stagingKey = "staging/" + UUID.randomUUID();
        java.time.LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        jdbcTemplate.update("""
                INSERT INTO media_assets (owner_user_id, domain, status, object_key, declared_content_type,
                    declared_bytes, declared_width, declared_height, staging_object_key, upload_expires_at, created_at, updated_at)
                VALUES (?, 'CHEER', 'READY', ?, 'image/webp', 1, 1, 1, ?, ?, ?, ?)
                """, fixture.ownerId(), path, stagingKey, now.plusHours(1), now, now);
        Long assetId = jdbcTemplate.queryForObject("SELECT id FROM media_assets WHERE staging_object_key = ?",
                Long.class, stagingKey);
        jdbcTemplate.update("INSERT INTO media_asset_links (asset_id, domain, entity_id, role, linked_at) "
                + "VALUES (?, 'CHEER', ?, 'CHEER_IMAGE', ?)", assetId, fixture.unrelatedPostId(), now);
        jdbcTemplate.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, is_thumbnail, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", fixture.unrelatedPostId(), path, "image/webp", 1L, false, java.time.Instant.now());

        adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic resolution", null), 9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNull();
        verify(mediaUploadService).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService).deleteOwnedAssetsForAccount(fixture.ownerId(), java.util.Set.of(fixture.postId()));
    }

    @Test
    void resolvingLastCaseDefersContentAnonymizationWithoutRollingBackDecision() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow();
            report.setStatus(CheerPostReport.ReportStatus.PENDING);
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ?, purge_started_at = ? WHERE id = ?",
                true, LocalDateTime.now(), fixture.unrelatedPostId());
        adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic", null), 9001L);
        assertThat(jdbcTemplate.queryForObject("SELECT content FROM cheer_post WHERE id = ?", String.class, fixture.unrelatedPostId()))
                .isEqualTo("synthetic unrelated content");
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNotNull();
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());

        jdbcTemplate.update("UPDATE users SET content_anonymization_retry_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), fixture.ownerId());
        contentRetryService.retry(fixture.ownerId());
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNotNull();
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());
        jdbcTemplate.update("DELETE FROM cheer_post WHERE id = ?", fixture.unrelatedPostId());
        jdbcTemplate.update("UPDATE users SET content_anonymization_retry_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), fixture.ownerId());
        contentRetryService.retry(fixture.ownerId());
        assertThat(jdbcTemplate.queryForObject("SELECT content_anonymization_retry_at FROM users WHERE id = ?",
                LocalDateTime.class, fixture.ownerId())).isNull();
        assertThat(readPostContent(fixture.postId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        verify(mediaUploadService).deleteOwnedAssetsForAccount(fixture.ownerId(), java.util.Set.of(fixture.postId()));
    }

    @Test
    void restoreCanWinBeforePurgeStarts() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ? WHERE id = ?", true, fixture.postId());
        adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.RESTORE, "synthetic", null), 9001L);
        assertThat(jdbcTemplate.queryForObject("SELECT deleted FROM cheer_post WHERE id = ?", Boolean.class, fixture.postId()))
                .isFalse();
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        Integer claimed = transaction().execute(status -> postRepository.claimPurge(
                fixture.postId(), "synthetic-claim", now, now.plusMinutes(15)));
        assertThat(claimed).isZero();
    }

    @Test
    void purgeClaimIsRefusedWhileAppealIsReviewingAndAllowedOnceClosed() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE users SET pending_deletion = ? WHERE id = ?", false, fixture.ownerId());
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ? WHERE id = ?", true, fixture.postId());
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        Integer refused = transaction().execute(status -> postRepository.claimPurge(
                fixture.postId(), "reviewing-claim", now, now.plusMinutes(15)));
        assertThat(refused).as("open appeal must block purge").isZero();

        jdbcTemplate.update("UPDATE cheer_post_reports SET appeal_status = ? WHERE id = ?", "NONE", fixture.firstReportId());
        // Report history itself keeps a reported post protected: closing the appeal does not reopen an immediate purge.
        Integer stillProtected = transaction().execute(status -> postRepository.claimPurge(
                fixture.postId(), "closed-claim", now, now.plusMinutes(15)));
        assertThat(stillProtected).as("report history keeps a reported post protected after the appeal closes").isZero();
    }

    @Test
    void restoreIsRejectedWhileAnotherPostOfTheAuthorIsBeingPurged() {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ? WHERE id = ?", true, fixture.postId());
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ?, purge_started_at = ? WHERE id = ?",
                true, LocalDateTime.now(java.time.ZoneOffset.UTC), fixture.unrelatedPostId());
        assertThatThrownBy(() -> adminService.handleReport(fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.RESTORE, "synthetic", null), 9001L))
                .isInstanceOfSatisfying(ConflictBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("POST_PURGE_IN_PROGRESS"));
        assertThat(jdbcTemplate.queryForObject("SELECT deleted FROM cheer_post WHERE id = ?", Boolean.class, fixture.postId()))
                .isTrue();
    }

    @Test
    void concurrentRestoreWaitsForPurgeClaimThenRejects() throws Exception {
        Fixture fixture = createFixture(false);
        jdbcTemplate.update("UPDATE users SET pending_deletion = ? WHERE id = ?", false, fixture.ownerId());
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ? WHERE id = ?", true, fixture.postId());
        // Report history prevents purging the reported post; claim the author's other post instead.
        jdbcTemplate.update("UPDATE cheer_post SET deleted = ? WHERE id = ?", true, fixture.unrelatedPostId());
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch restoreStarted = new CountDownLatch(1);
        AtomicLong claimSessionId = new AtomicLong();
        AtomicLong restoreSessionId = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var claim = workers.submit(() -> transaction().execute(status -> {
                LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
                claimSessionId.set(currentSessionId());
                userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
                int count = postRepository.claimPurge(fixture.unrelatedPostId(), "concurrent-claim", now, now.plusMinutes(15));
                claimed.countDown();
                await(release);
                return count;
            }));
            assertThat(claimed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            var restore = workers.submit(() -> transaction().execute(status -> {
                restoreSessionId.set(currentSessionId());
                restoreStarted.countDown();
                return adminService.handleReport(fixture.firstReportId(),
                        new AdminReportActionReq(CheerPostReport.AdminAction.RESTORE, "synthetic", null), 9001L);
            }));
            assertThat(restoreStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(restoreSessionId.get(), claimSessionId.get());
            release.countDown();
            assertThat(claim.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(1);
            assertThatThrownBy(() -> restore.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.example.common.exception.ConflictBusinessException.class);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void resolvedReportStillRetainsContentWhileItsAppealIsOpen() {
        Fixture fixture = createFixture(false);

        adminService.handleReport(
                fixture.firstReportId(),
                new AdminReportActionReq(CheerPostReport.AdminAction.WARNING, "synthetic resolution", null),
                9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("synthetic moderation evidence");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("synthetic unrelated content");
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());

        adminService.decideReportAppeal(
                fixture.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.REJECTED),
                9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        assertThat(readPostContent(fixture.unrelatedPostId())).isEqualTo("게시글이 비식별 처리되었습니다.");
        // A reported post keeps its media linked and is passed to cleanup as protected.
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService).unlinkEntityMedia(MediaDomain.CHEER, fixture.unrelatedPostId());
        verify(mediaUploadService).deleteOwnedAssetsForAccount(fixture.ownerId(), java.util.Set.of(fixture.postId()));
    }

    @Test
    void appealDecisionDoesNotAnonymizeContentForAnActiveAccount() {
        Fixture fixture = createFixture(false);
        transaction().execute(status -> {
            UserEntity owner = userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
            owner.setEnabled(true);
            owner.setPendingDeletion(false);
            owner.setLocked(false);
            userRepository.saveAndFlush(owner);
            return null;
        });

        adminService.decideReportAppeal(
                fixture.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.ACCEPTED),
                9001L);

        assertThat(readPostContent(fixture.postId())).isEqualTo("synthetic moderation evidence");
        verify(mediaUploadService, never()).unlinkEntityMedia(MediaDomain.CHEER, fixture.postId());
        verify(mediaUploadService, never()).deleteOwnedAssetsForAccount(org.mockito.ArgumentMatchers.eq(fixture.ownerId()), org.mockito.ArgumentMatchers.anySet());
    }

    @Test
    void decisionsRequireAnAppealAndCannotReverseATerminalDecision() {
        Fixture missingAppeal = createFixture(false);
        transaction().execute(status -> {
            CheerPostReport report = reportRepository.findByIdForWrite(missingAppeal.firstReportId()).orElseThrow();
            report.setAppealStatus(CheerPostReport.AppealStatus.NONE);
            reportRepository.saveAndFlush(report);
            return null;
        });

        assertThatThrownBy(() -> adminService.decideReportAppeal(
                missingAppeal.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.REVIEWING),
                9001L))
                .isInstanceOf(ConflictBusinessException.class);

        Fixture terminalAppeal = createFixture(false);
        adminService.decideReportAppeal(
                terminalAppeal.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.ACCEPTED),
                9001L);

        assertThatThrownBy(() -> adminService.decideReportAppeal(
                terminalAppeal.firstReportId(),
                new AdminReportAppealDecisionReq(AdminReportAppealDecision.REJECTED),
                9001L))
                .isInstanceOf(ConflictBusinessException.class);

        CheerPostReport.AppealStatus persistedStatus = transaction().execute(status ->
                reportRepository.findById(terminalAppeal.firstReportId()).orElseThrow().getAppealStatus());
        assertThat(persistedStatus).isEqualTo(CheerPostReport.AppealStatus.ACCEPTED);
        verify(mediaUploadService, times(1))
                .deleteOwnedAssetsForAccount(terminalAppeal.ownerId(), java.util.Set.of(terminalAppeal.postId()));
    }

    @Test
    void appealDecisionWaitsForOwnerLockBeforeTakingReportLock() throws Exception {
        Fixture fixture = createFixture(false);
        CountDownLatch ownerLockHeld = new CountDownLatch(1);
        CountDownLatch releaseOwnerLock = new CountDownLatch(1);
        CountDownLatch decisionTransactionStarted = new CountDownLatch(1);
        AtomicLong ownerSessionId = new AtomicLong();
        AtomicLong decisionSessionId = new AtomicLong();
        ExecutorService workers = Executors.newFixedThreadPool(3);

        try {
            Future<Void> ownerLock = workers.submit(() -> transaction().execute(status -> {
                ownerSessionId.set(currentSessionId());
                userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
                ownerLockHeld.countDown();
                await(releaseOwnerLock);
                return null;
            }));
            assertThat(ownerLockHeld.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

            Future<?> decision = workers.submit(() -> transaction().execute(status -> {
                decisionSessionId.set(currentSessionId());
                decisionTransactionStarted.countDown();
                return adminService.decideReportAppeal(
                        fixture.firstReportId(),
                        new AdminReportAppealDecisionReq(AdminReportAppealDecision.REVIEWING),
                        null);
            }));
            assertThat(decisionTransactionStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(decisionSessionId.get(), ownerSessionId.get());

            long acquiredReportId = workers.submit(() -> transaction().execute(status ->
                    reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow().getId()))
                    .get(3, TimeUnit.SECONDS);
            assertThat(acquiredReportId).isEqualTo(fixture.firstReportId());

            releaseOwnerLock.countDown();
            ownerLock.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            decision.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            releaseOwnerLock.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void appealRequestWaitsForOwnerLockBeforeTakingReportLock() throws Exception {
        Fixture fixture = createFixture(false);
        CountDownLatch ownerLockHeld = new CountDownLatch(1);
        CountDownLatch releaseOwnerLock = new CountDownLatch(1);
        CountDownLatch requestTransactionStarted = new CountDownLatch(1);
        AtomicLong ownerSessionId = new AtomicLong();
        AtomicLong requestSessionId = new AtomicLong();
        ExecutorService workers = Executors.newFixedThreadPool(3);

        try {
            Future<Void> ownerLock = workers.submit(() -> transaction().execute(status -> {
                ownerSessionId.set(currentSessionId());
                userRepository.findByIdForWrite(fixture.ownerId()).orElseThrow();
                ownerLockHeld.countDown();
                await(releaseOwnerLock);
                return null;
            }));
            assertThat(ownerLockHeld.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

            Future<?> request = workers.submit(() -> transaction().execute(status -> {
                requestSessionId.set(currentSessionId());
                requestTransactionStarted.countDown();
                return adminService.requestAppeal(
                        fixture.firstReportId(), new AdminReportAppealReq("synthetic appeal retry"), null);
            }));
            assertThat(requestTransactionStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(requestSessionId.get(), ownerSessionId.get());

            long acquiredReportId = workers.submit(() -> transaction().execute(status ->
                    reportRepository.findByIdForWrite(fixture.firstReportId()).orElseThrow().getId()))
                    .get(3, TimeUnit.SECONDS);
            assertThat(acquiredReportId).isEqualTo(fixture.firstReportId());

            releaseOwnerLock.countDown();
            ownerLock.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            request.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            CheerPostReport.AppealStatus currentStatus = transaction().execute(status ->
                    reportRepository.findById(fixture.firstReportId()).orElseThrow().getAppealStatus());
            assertThat(currentStatus).isEqualTo(CheerPostReport.AppealStatus.REQUESTED);
        } finally {
            releaseOwnerLock.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        }
    }

    private Fixture createFixture(boolean addOtherOpenCase) {
        return transaction().execute(status -> {
            String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            TeamEntity team = teamRepository.saveAndFlush(TeamEntity.builder()
                    .teamId("AR" + suffix)
                    .teamName("Appeal Test Team")
                    .teamShortName("AR")
                    .city("Synthetic")
                    .build());
            UserEntity owner = userRepository.saveAndFlush(UserEntity.builder()
                    .uniqueId(UUID.randomUUID())
                    .handle("d" + suffix)
                    .name("탈퇴한 사용자")
                    .email("pending-" + suffix + "@example.test")
                    .role("ROLE_USER")
                    .enabled(false)
                    .pendingDeletion(true)
                    .locked(true)
                    .build());
            owner.setEmail("deleted-" + owner.getId() + "@deleted.invalid");
            userRepository.saveAndFlush(owner);

            UserEntity reporter = userRepository.saveAndFlush(UserEntity.builder()
                    .uniqueId(UUID.randomUUID())
                    .handle("r" + suffix)
                    .name("Synthetic Reporter")
                    .email("reporter-" + suffix + "@example.test")
                    .role("ROLE_USER")
                    .build());
            CheerPost post = postRepository.saveAndFlush(CheerPost.builder()
                    .author(owner)
                    .team(team)
                    .postType(PostType.NORMAL)
                    .content("synthetic moderation evidence")
                    .sourceUrl("https://synthetic.invalid/source")
                    .sourceTitle("Synthetic Source")
                    .build());
        CheerPost unrelatedPost = postRepository.saveAndFlush(CheerPost.builder()
                .author(owner)
                .team(team)
                .postType(PostType.NORMAL)
                .content("synthetic unrelated content")
                .build());
            CheerPostReport appeal = reportRepository.saveAndFlush(CheerPostReport.builder()
                    .post(post)
                    .reporter(reporter)
                    .reason(ReportReason.SPAM)
                    .status(CheerPostReport.ReportStatus.RESOLVED)
                    .appealStatus(CheerPostReport.AppealStatus.REVIEWING)
                    .appealReason("synthetic appeal")
                    .build());
            Long otherReportId = null;
            if (addOtherOpenCase) {
                CheerPostReport other = reportRepository.saveAndFlush(CheerPostReport.builder()
                        .post(post)
                        .reporter(reporter)
                        .reason(ReportReason.OTHER)
                        .status(CheerPostReport.ReportStatus.PENDING)
                        .build());
                otherReportId = other.getId();
            }
            entityManager.flush();
            return new Fixture(owner.getId(), post.getId(), unrelatedPost.getId(), appeal.getId(), otherReportId);
        });
    }

    private Long createReportListingFixtures(ReportReason reason) {
        return transaction().execute(status -> {
            String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            TeamEntity team = teamRepository.saveAndFlush(TeamEntity.builder()
                    .teamId("RQ" + suffix)
                    .teamName("Report Query Team")
                    .teamShortName("RQT")
                    .city("Synthetic")
                    .build());
            UserEntity owner = userRepository.saveAndFlush(UserEntity.builder()
                    .uniqueId(UUID.randomUUID())
                    .handle("o" + suffix)
                    .name("Synthetic Post Owner")
                    .email("report-owner-" + suffix + "@example.test")
                    .role("ROLE_USER")
                    .build());

            Long softDeletedReportId = null;
            for (int index = 0; index < 4; index++) {
                UserEntity reporter = userRepository.saveAndFlush(UserEntity.builder()
                        .uniqueId(UUID.randomUUID())
                        .handle("qreporter" + index + suffix.substring(0, 5))
                        .name("Synthetic Reporter " + index)
                        .email("reporter-" + index + "-" + suffix + "@example.test")
                        .role("ROLE_USER")
                        .build());
                CheerPost post = postRepository.saveAndFlush(CheerPost.builder()
                        .author(owner)
                        .team(team)
                        .postType(PostType.NORMAL)
                        .content("synthetic report post " + index)
                        .deleted(index == 3)
                        .build());
                CheerPostReport report = reportRepository.saveAndFlush(CheerPostReport.builder()
                        .post(post)
                        .reporter(reporter)
                        .reason(reason)
                        .status(CheerPostReport.ReportStatus.PENDING)
                        .build());
                jdbcTemplate.update(
                        "UPDATE cheer_post_reports SET createdat = ? WHERE id = ?",
                        LocalDateTime.of(2025, 1, 1, 0, 0),
                        report.getId());
                if (index == 3) {
                    softDeletedReportId = report.getId();
                }
            }
            return softDeletedReportId;
        });
    }

    private String readPostContent(Long postId) {
        return transaction().execute(status -> postRepository.findById(postId).orElseThrow().getContent());
    }

    private long currentSessionId() {
        return ((Number) entityManager.createNativeQuery("SELECT SESSION_ID()")
                .getSingleResult()).longValue();
    }

    private void awaitBlockedBy(long blockedSessionId, long expectedBlockerSessionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        Long blockerSessionId = null;
        while (System.nanoTime() < deadline) {
            blockerSessionId = jdbcTemplate.query(
                    "SELECT BLOCKER_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ?",
                    resultSet -> {
                        if (!resultSet.next()) {
                            return null;
                        }
                        Number blocker = (Number) resultSet.getObject("BLOCKER_ID");
                        return blocker == null ? null : blocker.longValue();
                    },
                    blockedSessionId);
            if (blockerSessionId != null && blockerSessionId == expectedBlockerSessionId) {
                return;
            }
            Thread.sleep(10);
        }
        assertThat(blockerSessionId).isEqualTo(expectedBlockerSessionId);
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out while coordinating synthetic moderation transactions");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while coordinating moderation transactions", exception);
        }
    }

    private record Fixture(Long ownerId, Long postId, Long unrelatedPostId, Long firstReportId, Long otherReportId) {
    }
}
