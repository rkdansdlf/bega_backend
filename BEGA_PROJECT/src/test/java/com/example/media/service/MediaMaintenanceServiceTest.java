package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.service.ImageService;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.common.image.ImageUtil;
import com.example.media.dto.MediaBackfillDomainReport;
import com.example.media.dto.MediaBackfillReport;
import com.example.media.dto.MediaCleanupReport;
import com.example.media.dto.MediaCleanupTargetReport;
import com.example.media.dto.MediaSmokeDomainReport;
import com.example.media.dto.MediaSmokeReport;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaCleanupTarget;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.service.port.ChatMediaReference;
import com.example.media.service.port.ChatMediaReferenceBatch;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.media.service.port.ChatMediaReferenceQuery;
import com.example.profile.storage.service.ProfileImageService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class MediaMaintenanceServiceTest {

    @InjectMocks
    private MediaMaintenanceService mediaMaintenanceService;

    @Mock
    private MediaAssetRepository mediaAssetRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private BegaDiaryRepository begaDiaryRepository;

    @Mock
    private ChatMediaReferenceQuery chatMediaReferenceQuery;

    @Mock
    private StorageStrategy storageStrategy;

    @Mock
    private StorageConfig storageConfig;

    @Mock
    private ProfileImageService profileImageService;

    @Mock
    private ImageService imageService;

    @Mock
    private ChatMediaReferenceMaintenance chatMediaReferenceMaintenance;

    @Mock
    private MediaLinkService mediaLinkService;

    @Mock
    private MediaObjectKeyGuard mediaObjectKeyGuard;

    @Mock
    private MediaUploadService mediaUploadService;

    @Mock
    private MediaFinalizeClaimService finalizeClaimService;

    @Mock
    private MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService;

    @Mock
    private MediaBackfillReferenceCommitService backfillReferenceCommitService;

    @Mock
    private ImageUtil imageUtil;

    private AtomicLong mediaAssetIdSequence;

    @BeforeEach
    void setUp() {
        lenient().doAnswer(inv -> {
            Long messageId = inv.getArgument(0);
            Long ownerId = inv.getArgument(1);
            String oldPath = inv.getArgument(2);
            String newPath = inv.getArgument(3);
            boolean managed = inv.getArgument(4);
            if (managed) mediaLinkService.syncChatLink(messageId, ownerId, newPath);
            else mediaLinkService.unlinkEntity(MediaDomain.CHAT, messageId);
            if (!java.util.Objects.equals(oldPath, newPath)) chatMediaReferenceMaintenance.updateImageReference(messageId, newPath);
            return null;
        }).when(backfillReferenceCommitService).commitChat(any(), any(), any(), any(), any(Boolean.class));
        lenient().when(backfillReferenceCommitService.loadDiarySnapshots(any(org.springframework.data.domain.Pageable.class)))
                .thenAnswer(invocation -> begaDiaryRepository.findAllBy(invocation.getArgument(0)).map(diary ->
                        new MediaBackfillReferenceCommitService.DiarySnapshot(diary.getId(), diary.getUser().getId(),
                                diary.getPhotoUrls() == null ? List.of() : List.copyOf(diary.getPhotoUrls()))));
        mediaAssetIdSequence = new AtomicLong(70L);
        lenient().when(userRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(Page.empty());
        lenient().when(begaDiaryRepository.findAllBy(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(Page.empty());
        lenient().when(chatMediaReferenceQuery.loadBatch(any(Integer.class), any(Integer.class)))
                .thenReturn(ChatMediaReferenceBatch.empty());
        lenient().when(mediaAssetRepository.findByDomainAndStatusOrderByIdDesc(any(), any(), any()))
                .thenReturn(List.of());
        lenient().when(mediaAssetRepository.findByDomainAndStatusAndDerivedFromIsNullOrderByIdDesc(any(), any(), any()))
                .thenReturn(List.of());
        lenient().when(mediaAssetRepository.saveAndFlush(any(MediaAsset.class)))
                .thenAnswer(invocation -> assignMediaAssetId(invocation.getArgument(0)));
        lenient().when(mediaAssetRepository.save(any(MediaAsset.class)))
                .thenAnswer(invocation -> assignMediaAssetId(invocation.getArgument(0)));
        lenient().when(profileImageService.normalizeProfileStoragePath(null)).thenReturn(null);
    }

    @Test
    @DisplayName("profile backfill dry-run은 signed URL을 canonical key로 정규화하고 feed key를 제안한다")
    void backfillExistingData_profileDryRunNormalizesManagedKey() {
        UserEntity user = UserEntity.builder()
                .id(7L)
                .profileImageUrl("https://cdn.example.com/media/profile/7/11.webp?sig=abc")
                .build();
        MediaAsset primaryAsset = MediaAsset.builder()
                .id(11L)
                .ownerUserId(7L)
                .domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY)
                .objectKey("media/profile/7/11.webp")
                .build();
        MediaAsset feedAsset = MediaAsset.builder()
                .id(12L)
                .ownerUserId(7L)
                .domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY)
                .objectKey("media/profile-feed/7/11.webp")
                .derivedFrom(primaryAsset)
                .build();

        when(userRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(user)));
        when(profileImageService.normalizeProfileStoragePath("https://cdn.example.com/media/profile/7/11.webp?sig=abc"))
                .thenReturn("media/profile/7/11.webp");
        when(mediaObjectKeyGuard.evaluateProfileReadKey("media/profile/7/11.webp", 7L, false))
                .thenReturn(decision(true, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MATCH));
        when(mediaObjectKeyGuard.evaluateProfileReadKey("media/profile-feed/7/11.webp", 7L, true))
                .thenReturn(decision(true, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MATCH));
        when(mediaLinkService.resolveReadyAssets(7L, MediaDomain.PROFILE, List.of("media/profile/7/11.webp")))
                .thenReturn(Map.of("media/profile/7/11.webp", primaryAsset));
        when(mediaAssetRepository.findByDerivedFrom_Id(11L)).thenReturn(Optional.of(feedAsset));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(false, 100, List.of(MediaDomain.PROFILE), false);
        MediaBackfillDomainReport profileReport = report.domains().stream()
                .filter(domain -> "PROFILE".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(report.requestedDomains()).containsExactly("PROFILE");
        assertThat(profileReport.scannedCount()).isEqualTo(1);
        assertThat(profileReport.normalizedCount()).isEqualTo(1);
        assertThat(profileReport.updatedCount()).isZero();
        assertThat(profileReport.clearedCount()).isZero();
        assertThat(profileReport.linkSyncedCount()).isEqualTo(1);
        assertThat(profileReport.legacyPathRetainedCount()).isZero();
        assertThat(profileReport.manualReviewCount()).isZero();
        assertThat(profileReport.sampleNormalizedTargets()).containsExactly(
                "userId=7:media/profile/7/11.webp,media/profile-feed/7/11.webp");
        assertThat(profileReport.sampleManualReviewTargets()).isEmpty();
        verify(userRepository, never()).updateProfileImageUrlsById(any(), any(), any());
        verify(mediaLinkService, never()).syncProfileLinks(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void profileBackfillCountsWhitespaceOnlyStoredValues(boolean apply) {
        UserEntity user = UserEntity.builder().id(7L).profileImageUrl("   ").build();
        when(userRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(user)));

        var report = mediaMaintenanceService.backfillExistingData(apply, 100, List.of(MediaDomain.PROFILE), false)
                .domains().getFirst();

        assertThat(report.normalizedCount()).isEqualTo(1);
        assertThat(report.updatedCount()).isEqualTo(apply ? 1 : 0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void chatBackfillCountsWhitespaceOnlyStoredValue(boolean apply) {
        when(chatMediaReferenceQuery.loadBatch(0, 100))
                .thenReturn(new ChatMediaReferenceBatch(List.of(new ChatMediaReference(101L, 24L, "   ")), false));

        var report = mediaMaintenanceService.backfillExistingData(apply, 100, List.of(MediaDomain.CHAT), false)
                .domains().getFirst();

        assertThat(report.normalizedCount()).isEqualTo(1);
        assertThat(report.updatedCount()).isEqualTo(apply ? 1 : 0);
    }

    @Test
    @DisplayName("profile backfill dry-run은 external URL, cross-owner legacy, missing legacy object를 audit report로 분류한다")
    void backfillExistingData_profileDryRunAuditsLegacyProblemsWithoutMutation() {
        UserEntity externalUser = UserEntity.builder()
                .id(7L)
                .profileImageUrl("https://k.kakaocdn.net/dn/profile_110x110.png")
                .build();
        UserEntity crossOwnerUser = UserEntity.builder()
                .id(8L)
                .profileImageUrl("profiles/99/avatar.webp")
                .build();
        UserEntity missingObjectUser = UserEntity.builder()
                .id(9L)
                .profileImageUrl("profiles/9/missing.webp")
                .build();

        when(userRepository.findAll(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(externalUser, crossOwnerUser, missingObjectUser)));
        when(profileImageService.normalizeProfileStoragePath("https://k.kakaocdn.net/dn/profile_110x110.png"))
                .thenReturn("https://k.kakaocdn.net/dn/profile_110x110.png");
        when(profileImageService.normalizeProfileStoragePath("profiles/99/avatar.webp"))
                .thenReturn("profiles/99/avatar.webp");
        when(profileImageService.normalizeProfileStoragePath("profiles/9/missing.webp"))
                .thenReturn("profiles/9/missing.webp");
        when(mediaObjectKeyGuard.evaluateProfileWriteKey("profiles/99/avatar.webp", 8L))
                .thenReturn(decision(false, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MISMATCH));
        when(mediaObjectKeyGuard.evaluateProfileWriteKey("profiles/9/missing.webp", 9L))
                .thenReturn(decision(true, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MATCH));
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageStrategy.exists("profile-bucket", "profiles/9/missing.webp")).thenReturn(Mono.just(false));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(false, 100, List.of(MediaDomain.PROFILE), false);
        MediaBackfillDomainReport profileReport = report.domains().stream()
                .filter(domain -> "PROFILE".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(report.hasFailures()).isTrue();
        assertThat(profileReport.manualReviewCount()).isEqualTo(2);
        assertThat(profileReport.auditCounts())
                .containsEntry("EXTERNAL_PROFILE_URL_RETAINED", 1)
                .containsEntry("LEGACY_OWNER_MISMATCH", 1)
                .containsEntry("LEGACY_OWNER_MATCH", 1)
                .containsEntry("LEGACY_OBJECT_MISSING", 1);
        assertThat(profileReport.auditSamples())
                .extracting("type")
                .contains("EXTERNAL_PROFILE_URL_RETAINED", "LEGACY_OWNER_MISMATCH", "LEGACY_OBJECT_MISSING");
        verify(userRepository, never()).updateProfileImageUrlsById(any(), any(), any());
        verify(storageStrategy, never()).uploadBytes(any(), any(), any(), any());
        verify(mediaLinkService, never()).syncProfileLinks(any(), any());
    }

    @Test
    @DisplayName("cleanup maintenance는 요청된 target만 실행한다")
    void runCleanup_runsRequestedTargets() {
        when(mediaUploadService.cleanupExpiredPendingAssets())
                .thenReturn(new MediaCleanupTargetReport(MediaCleanupTarget.PENDING, 2, 2, 0));

        MediaCleanupReport report = mediaMaintenanceService.runCleanup(List.of(MediaCleanupTarget.PENDING));

        assertThat(report.requestedTargets()).containsExactly("PENDING");
        assertThat(report.targets()).containsExactly(new MediaCleanupTargetReport(MediaCleanupTarget.PENDING, 2, 2, 0));
        assertThat(report.hasFailures()).isFalse();
        verify(mediaUploadService).cleanupExpiredPendingAssets();
        verify(mediaUploadService, never()).cleanupUnlinkedReadyAssets();
    }

    @Test
    @DisplayName("diary backfill apply는 canonical key를 저장하고 media link를 동기화한다")
    void backfillExistingData_diaryApplyNormalizesAndSyncsLinks() {
        UserEntity user = UserEntity.builder()
                .id(5L)
                .build();
        BegaDiary diary = BegaDiary.builder()
                .user(user)
                .photoUrls(new java.util.ArrayList<>(List.of("https://cdn.example.com/media/diary/5/21.webp?sig=abc")))
                .build();
        ReflectionTestUtils.setField(diary, "id", 101L);

        when(begaDiaryRepository.findAllBy(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(diary)));
        when(imageService.normalizeDiaryStoragePaths(List.of("https://cdn.example.com/media/diary/5/21.webp?sig=abc")))
                .thenReturn(List.of("media/diary/5/21.webp"));
        when(mediaLinkService.resolveReadyAssets(5L, MediaDomain.DIARY, List.of("media/diary/5/21.webp")))
                .thenReturn(Map.of(
                        "media/diary/5/21.webp",
                        MediaAsset.builder()
                                .id(21L)
                                .ownerUserId(5L)
                                .domain(MediaDomain.DIARY)
                                .status(MediaAssetStatus.READY)
                                .objectKey("media/diary/5/21.webp")
                                .build()));
        when(mediaAssetRepository.findByObjectKey("media/diary/5/21.webp"))
                .thenReturn(Optional.of(MediaAsset.builder()
                        .id(21L)
                        .ownerUserId(5L)
                        .domain(MediaDomain.DIARY)
                        .status(MediaAssetStatus.READY)
                        .objectKey("media/diary/5/21.webp")
                        .build()));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(true, 100, List.of(MediaDomain.DIARY), false);
        MediaBackfillDomainReport diaryReport = report.domains().stream()
                .filter(domain -> "DIARY".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(report.requestedDomains()).containsExactly("DIARY");
        assertThat(diaryReport.scannedCount()).isEqualTo(1);
        assertThat(diaryReport.normalizedCount()).isEqualTo(1);
        assertThat(diaryReport.updatedCount()).isEqualTo(1);
        assertThat(diaryReport.clearedCount()).isZero();
        assertThat(diaryReport.linkSyncedCount()).isEqualTo(1);
        assertThat(diaryReport.sampleNormalizedTargets()).containsExactly("diaryId=101:media/diary/5/21.webp");
        verify(backfillReferenceCommitService).commitDiary(101L, 5L,
                List.of("https://cdn.example.com/media/diary/5/21.webp?sig=abc"),
                List.of("media/diary/5/21.webp"), true);
    }

    @Test
    @DisplayName("diary backfill dry-run은 cross-owner와 wrong diary legacy key를 audit report로 분류한다")
    void backfillExistingData_diaryDryRunAuditsLegacyOwnerAndDiaryMismatchWithoutMutation() {
        UserEntity user = UserEntity.builder()
                .id(5L)
                .build();
        BegaDiary diary = BegaDiary.builder()
                .user(user)
                .photoUrls(new java.util.ArrayList<>(List.of(
                        "diary/8/101/cross-owner.webp",
                        "diary/5/102/wrong-diary.webp")))
                .build();
        ReflectionTestUtils.setField(diary, "id", 101L);

        when(begaDiaryRepository.findAllBy(any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(diary)));
        when(imageService.normalizeDiaryStoragePaths(List.of(
                        "diary/8/101/cross-owner.webp",
                        "diary/5/102/wrong-diary.webp")))
                .thenReturn(List.of(
                        "diary/8/101/cross-owner.webp",
                        "diary/5/102/wrong-diary.webp"));
        when(mediaObjectKeyGuard.evaluateDiaryReadKey("diary/8/101/cross-owner.webp", 5L, 101L))
                .thenReturn(decision(false, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MISMATCH));
        when(mediaObjectKeyGuard.evaluateDiaryReadKey("diary/5/102/wrong-diary.webp", 5L, 101L))
                .thenReturn(decision(false, MediaObjectKeyGuard.DecisionReason.LEGACY_DIARY_ID_MISMATCH));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(false, 100, List.of(MediaDomain.DIARY), false);
        MediaBackfillDomainReport diaryReport = report.domains().stream()
                .filter(domain -> "DIARY".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(report.hasFailures()).isTrue();
        assertThat(diaryReport.manualReviewCount()).isEqualTo(2);
        assertThat(diaryReport.auditCounts())
                .containsEntry("LEGACY_OWNER_MISMATCH", 1)
                .containsEntry("LEGACY_DIARY_ID_MISMATCH", 1);
        assertThat(diaryReport.auditSamples())
                .extracting("type")
                .contains("LEGACY_OWNER_MISMATCH", "LEGACY_DIARY_ID_MISMATCH");
        verify(begaDiaryRepository, never()).save(any());
        verify(storageStrategy, never()).uploadBytes(any(), any(), any(), any());
        verify(mediaLinkService, never()).syncDiaryLinks(any(), any(), any());
    }

    @Test
    @DisplayName("media smoke는 프로필 feed derivative 누락을 실패로 집계한다")
    void runSmoke_reportsMissingProfileFeedDerivative() {
        MediaAsset primaryAsset = MediaAsset.builder()
                .id(31L)
                .ownerUserId(9L)
                .domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY)
                .objectKey("media/profile/9/31.webp")
                .build();

        when(mediaAssetRepository.findByDomainAndStatusAndDerivedFromIsNullOrderByIdDesc(
                        eq(MediaDomain.PROFILE),
                        eq(MediaAssetStatus.READY),
                        any()))
                .thenReturn(List.of(primaryAsset));
        when(mediaAssetRepository.findByDerivedFrom_Id(31L)).thenReturn(Optional.empty());
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageConfig.getSignedUrlTtlSeconds()).thenReturn(600);
        when(storageStrategy.exists("profile-bucket", "media/profile/9/31.webp")).thenReturn(Mono.just(true));
        when(storageStrategy.getUrl("profile-bucket", "media/profile/9/31.webp", 600))
                .thenReturn(Mono.just("https://signed.example/media/profile/9/31.webp"));

        MediaSmokeReport report = mediaMaintenanceService.runSmoke(5, List.of(MediaDomain.PROFILE));
        MediaSmokeDomainReport profileReport = report.domains().stream()
                .filter(domain -> domain.domain() == MediaDomain.PROFILE)
                .findFirst()
                .orElseThrow();

        assertThat(report.requestedDomains()).containsExactly("PROFILE");
        assertThat(report.hasFailures()).isTrue();
        assertThat(profileReport.checkedCount()).isEqualTo(1);
        assertThat(profileReport.feedDerivativeMissingCount()).isEqualTo(1);
        assertThat(profileReport.failedObjectKeys()).contains("media/profile/9/31.webp (feed_missing)");
    }

    @Test
    void profileBackfillDoesNotUploadFeedAfterLosingClaim() throws Exception {
        byte[] source = {1, 2, 3};
        byte[] primary = {4, 5, 6};
        byte[] feed = {7, 8, 9};
        String token = "00000000-0000-0000-0000-000000000070";
        String primaryKey = MediaDomain.PROFILE.buildFinalObjectKey(24L, 70L, token, "webp");
        String feedKey = MediaDomain.PROFILE.buildProfileFeedObjectKey(24L, 70L, token, "webp");
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageStrategy.download("profile-bucket", "profiles/24/source.png"))
                .thenReturn(Mono.just(new StoredObject(source, "image/png")));
        when(imageUtil.getImageDimension(source)).thenReturn(new ImageUtil.ImageDimension(20, 20));
        when(imageUtil.getImageDimension(primary)).thenReturn(new ImageUtil.ImageDimension(10, 10));
        when(imageUtil.getImageDimension(feed)).thenReturn(new ImageUtil.ImageDimension(5, 5));
        when(imageUtil.processProfileImage(any(), eq("media_backfill_profile")))
                .thenReturn(new ImageUtil.ProcessedImage(primary, "image/webp", "webp"));
        when(imageUtil.processFeedProfileImage(any(), eq("media_backfill_profile_feed")))
                .thenReturn(new ImageUtil.ProcessedImage(feed, "image/webp", "webp"));
        var asset = MediaAsset.builder().id(70L).ownerUserId(24L).domain(MediaDomain.PROFILE).build();
        when(finalizeClaimService.claim(24L, 70L, "profile-bucket"))
                .thenReturn(Optional.of(new MediaFinalizeClaimService.FinalizeClaim(asset, token)));
        when(finalizeClaimService.recordObjectKeys(any(), eq(primaryKey), eq(feedKey))).thenReturn(true);
        when(finalizeClaimService.renew(any())).thenReturn(true, false);
        when(storageStrategy.uploadBytes(primary, "image/webp", "profile-bucket", primaryKey))
                .thenReturn(Mono.just(primaryKey));

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(mediaMaintenanceService,
                "migrateLegacyProfileAsset", 24L, "profiles/24/source.png"))
                .isInstanceOf(IllegalStateException.class);
        verify(storageStrategy, never()).uploadBytes(feed, "image/webp", "profile-bucket", feedKey);
        verify(finalizeAttemptCleanupService).cleanupAfterFailedFinalize(any());
        verify(finalizeClaimService).release(any());
    }

    @Test
    void backfillApplyRejectsAmbientTransactionBeforeStorageOrDatabaseWork() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> mediaMaintenanceService.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), false))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(storageStrategy, chatMediaReferenceQuery);
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void failedBackfillUploadRecordsAttemptBeforeStorageAndSchedulesCleanup() throws Exception {
        ChatMediaReference message = new ChatMediaReference(101L, 24L, "chat/24/legacy.png");
        byte[] source = {1, 2, 3};
        byte[] output = {4, 5, 6};
        String token = "00000000-0000-0000-0000-000000000070";
        String key = "media/chat/24/70/" + token + ".webp";
        when(chatMediaReferenceQuery.loadBatch(0, 100)).thenReturn(new ChatMediaReferenceBatch(List.of(message), false));
        when(chatMediaReferenceMaintenance.normalizeStoragePath("chat/24/legacy.png")).thenReturn("chat/24/legacy.png");
        when(storageConfig.getCheerBucket()).thenReturn("cheer-bucket");
        when(storageStrategy.download("cheer-bucket", "chat/24/legacy.png"))
                .thenReturn(Mono.just(new StoredObject(source, "image/png")));
        when(imageUtil.getImageDimension(source)).thenReturn(new ImageUtil.ImageDimension(640, 640));
        when(imageUtil.process(any(), eq("media_backfill_chat")))
                .thenReturn(new ImageUtil.ProcessedImage(output, "image/webp", "webp"));
        when(imageUtil.getImageDimension(output)).thenReturn(new ImageUtil.ImageDimension(512, 512));
        when(finalizeClaimService.claim(eq(24L), eq(70L), eq("cheer-bucket")))
                .thenAnswer(inv -> Optional.of(new MediaFinalizeClaimService.FinalizeClaim(
                        MediaAsset.builder().id(70L).ownerUserId(24L).domain(MediaDomain.CHAT).build(), token)));
        when(finalizeClaimService.recordObjectKeys(any(), eq(key), org.mockito.ArgumentMatchers.isNull())).thenReturn(true);
        when(finalizeClaimService.renew(any())).thenReturn(true);
        when(storageStrategy.uploadBytes(output, "image/webp", "cheer-bucket", key))
                .thenReturn(Mono.error(new IllegalStateException("synthetic upload failure")));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), false);

        assertThat(report.domains().getFirst().manualReviewCount()).isEqualTo(1);
        var order = org.mockito.Mockito.inOrder(finalizeClaimService, storageStrategy, finalizeAttemptCleanupService);
        order.verify(finalizeClaimService).recordObjectKeys(any(), eq(key), org.mockito.ArgumentMatchers.isNull());
        order.verify(storageStrategy).uploadBytes(output, "image/webp", "cheer-bucket", key);
        order.verify(finalizeAttemptCleanupService).cleanupAfterFailedFinalize(any());
        order.verify(finalizeClaimService).release(any());
        verify(storageStrategy, never()).delete(any(), any());
    }

    @Test
    @DisplayName("chat backfill apply는 legacy chat 경로를 canonical media key와 registry로 승격한다")
    void backfillExistingData_chatApplyPromotesLegacyPath() throws Exception {
        ChatMediaReference message = new ChatMediaReference(101L, 24L, "chat/24/legacy.png");
        String token = "00000000-0000-0000-0000-000000000070";
        String key = "media/chat/24/70/" + token + ".webp";

        byte[] sourceBytes = new byte[] {1, 2, 3};
        byte[] processedBytes = new byte[] {4, 5, 6};
        when(chatMediaReferenceQuery.loadBatch(0, 100))
                .thenReturn(new ChatMediaReferenceBatch(List.of(message), false));
        when(chatMediaReferenceMaintenance.normalizeStoragePath("chat/24/legacy.png"))
                .thenReturn("chat/24/legacy.png");
        when(storageConfig.getCheerBucket()).thenReturn("cheer-bucket");
        when(storageStrategy.download("cheer-bucket", "chat/24/legacy.png"))
                .thenReturn(Mono.just(new StoredObject(sourceBytes, "image/png")));
        when(imageUtil.getImageDimension(sourceBytes))
                .thenReturn(new ImageUtil.ImageDimension(640, 640));
        when(imageUtil.process(any(), eq("media_backfill_chat")))
                .thenReturn(new ImageUtil.ProcessedImage(processedBytes, "image/webp", "webp"));
        when(imageUtil.getImageDimension(processedBytes))
                .thenReturn(new ImageUtil.ImageDimension(512, 512));
        when(finalizeClaimService.claim(eq(24L), eq(70L), eq("cheer-bucket")))
                .thenAnswer(inv -> Optional.of(new MediaFinalizeClaimService.FinalizeClaim(
                        MediaAsset.builder().id(70L).ownerUserId(24L).domain(MediaDomain.CHAT).build(), token)));
        when(finalizeClaimService.recordObjectKeys(any(), eq(key), org.mockito.ArgumentMatchers.isNull())).thenReturn(true);
        when(finalizeClaimService.renew(any())).thenReturn(true);
        when(finalizeClaimService.complete(any(), any(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(Optional.of(MediaAsset.builder().id(70L).objectKey(key).build()));
        when(storageStrategy.uploadBytes(processedBytes, "image/webp", "cheer-bucket", key))
                .thenReturn(Mono.just(key));
        when(mediaLinkService.resolveReadyAssets(24L, MediaDomain.CHAT, List.of(key)))
                .thenReturn(Map.of(
                        key,
                        MediaAsset.builder()
                                .id(70L)
                                .ownerUserId(24L)
                                .domain(MediaDomain.CHAT)
                                .status(MediaAssetStatus.READY)
                                .objectKey(key)
                                .build()));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), false);
        MediaBackfillDomainReport chatReport = report.domains().stream()
                .filter(domain -> "CHAT".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(chatReport.scannedCount()).isEqualTo(1);
        assertThat(chatReport.normalizedCount()).isEqualTo(1);
        assertThat(chatReport.updatedCount()).isEqualTo(1);
        assertThat(chatReport.clearedCount()).isZero();
        assertThat(chatReport.linkSyncedCount()).isEqualTo(1);
        assertThat(chatReport.legacyPathRetainedCount()).isZero();
        assertThat(chatReport.sampleNormalizedTargets()).containsExactly("messageId=101:" + key);
        assertThat(chatReport.sampleManualReviewTargets()).isEmpty();
        verify(chatMediaReferenceMaintenance).updateImageReference(101L, key);
        verify(mediaLinkService).syncChatLink(101L, 24L, key);
        var asset = org.mockito.ArgumentCaptor.forClass(MediaAsset.class);
        verify(mediaAssetRepository).saveAndFlush(asset.capture());
        assertThat(asset.getValue().getStagingObjectKey()).isEqualTo(MediaAsset.CLEARED_STAGING_OBJECT_KEY);
    }

    @Test
    @DisplayName("chat backfill dry-run은 cross-owner legacy key를 audit report로 분류하고 저장하지 않는다")
    void backfillExistingData_chatDryRunAuditsCrossOwnerLegacyWithoutMutation() {
        ChatMediaReference message = new ChatMediaReference(101L, 24L, "chat/99/avatar.png");

        when(chatMediaReferenceQuery.loadBatch(0, 100))
                .thenReturn(new ChatMediaReferenceBatch(List.of(message), false));
        when(chatMediaReferenceMaintenance.normalizeStoragePath("chat/99/avatar.png"))
                .thenReturn("chat/99/avatar.png");
        when(mediaObjectKeyGuard.evaluateChatReadKey("chat/99/avatar.png", 24L))
                .thenReturn(decision(false, MediaObjectKeyGuard.DecisionReason.LEGACY_OWNER_MISMATCH));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(false, 100, List.of(MediaDomain.CHAT), false);
        MediaBackfillDomainReport chatReport = report.domains().stream()
                .filter(domain -> "CHAT".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(report.hasFailures()).isTrue();
        assertThat(chatReport.manualReviewCount()).isEqualTo(1);
        assertThat(chatReport.auditCounts()).containsEntry("LEGACY_OWNER_MISMATCH", 1);
        assertThat(chatReport.auditSamples())
                .extracting("type")
                .containsExactly("LEGACY_OWNER_MISMATCH");
        verify(chatMediaReferenceMaintenance, never()).updateImageReference(any(), any());
        verify(storageStrategy, never()).uploadBytes(any(), any(), any(), any());
        verify(mediaLinkService, never()).syncChatLink(any(), any(), any());
    }

    @Test
    @DisplayName("chat backfill apply는 옵션이 켜지면 손상된 legacy chat 이미지를 비운다")
    void backfillExistingData_chatApplyClearsBrokenLegacyPathWhenEnabled() {
        ChatMediaReference message = new ChatMediaReference(227L, 24L, "chat/24/broken.png");

        when(chatMediaReferenceQuery.loadBatch(0, 100))
                .thenReturn(new ChatMediaReferenceBatch(List.of(message), false));
        when(chatMediaReferenceMaintenance.normalizeStoragePath("chat/24/broken.png"))
                .thenReturn("chat/24/broken.png");
        when(storageConfig.getCheerBucket()).thenReturn("cheer-bucket");
        when(storageStrategy.download("cheer-bucket", "chat/24/broken.png"))
                .thenReturn(Mono.just(new StoredObject(new byte[] {9, 9, 9}, "image/png")));
        when(imageUtil.getImageDimension(new byte[] {9, 9, 9}))
                .thenThrow(new IllegalArgumentException("이미지 치수 확인 실패: Error reading PNG image data"));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), true);
        MediaBackfillDomainReport chatReport = report.domains().stream()
                .filter(domain -> "CHAT".equals(domain.domain()))
                .findFirst()
                .orElseThrow();

        assertThat(chatReport.scannedCount()).isEqualTo(1);
        assertThat(chatReport.normalizedCount()).isEqualTo(1);
        assertThat(chatReport.updatedCount()).isEqualTo(1);
        assertThat(chatReport.clearedCount()).isEqualTo(1);
        assertThat(chatReport.manualReviewCount()).isZero();
        assertThat(chatReport.sampleNormalizedTargets()).containsExactly("messageId=227:(cleared broken legacy chat image)");
        assertThat(chatReport.sampleManualReviewTargets()).isEmpty();
        verify(chatMediaReferenceMaintenance).updateImageReference(227L, null);
        verify(mediaLinkService).unlinkEntity(MediaDomain.CHAT, 227L);
    }

    @Test
    @DisplayName("chat backfill은 hasNext가 true인 동안 다음 page index를 순서대로 처리한다")
    void backfillExistingData_chatProcessesAllBatchesInOrder() {
        ChatMediaReference first = new ChatMediaReference(101L, 24L, null);
        ChatMediaReference second = new ChatMediaReference(202L, 25L, null);
        when(chatMediaReferenceQuery.loadBatch(0, 2))
                .thenReturn(new ChatMediaReferenceBatch(List.of(first), true));
        when(chatMediaReferenceQuery.loadBatch(1, 2))
                .thenReturn(new ChatMediaReferenceBatch(List.of(second), false));

        MediaBackfillReport report = mediaMaintenanceService.backfillExistingData(
                false,
                2,
                List.of(MediaDomain.CHAT),
                false);

        MediaBackfillDomainReport chatReport = report.domains().stream()
                .filter(domain -> "CHAT".equals(domain.domain()))
                .findFirst()
                .orElseThrow();
        assertThat(chatReport.scannedCount()).isEqualTo(2);
        verify(chatMediaReferenceQuery).loadBatch(0, 2);
        verify(chatMediaReferenceQuery).loadBatch(1, 2);
        verify(chatMediaReferenceQuery, never()).loadBatch(2, 2);
    }

    private MediaAsset assignMediaAssetId(MediaAsset asset) {
        if (asset.getId() == null) {
            asset.setId(mediaAssetIdSequence.getAndIncrement());
        }
        return asset;
    }

    private MediaObjectKeyGuard.KeyDecision decision(
            boolean allowed,
            MediaObjectKeyGuard.DecisionReason reason) {
        return new MediaObjectKeyGuard.KeyDecision(allowed, reason);
    }
}
