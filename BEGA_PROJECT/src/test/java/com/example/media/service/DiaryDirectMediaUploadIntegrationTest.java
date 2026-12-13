package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.image.ImageUtil;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaFinalizeAttemptStatus;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.repository.MediaFinalizeAttemptRepository;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({DiaryDirectMediaUploadService.class, MediaQuotaService.class, MediaFinalizeClaimService.class,
        MediaFinalizeAttemptCleanupService.class, MediaCleanupReferenceGuard.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DiaryDirectMediaUploadIntegrationTest {
    @Autowired DiaryDirectMediaUploadService uploads;
    @Autowired MediaFinalizeAttemptCleanupService cleanup;
    @Autowired MediaFinalizeClaimService claims;
    @Autowired MediaAssetRepository assets;
    @Autowired MediaFinalizeAttemptRepository attempts;
    @Autowired UserRepository users;
    @Autowired com.example.media.repository.MediaAssetLinkRepository links;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @MockitoBean StorageConfig config;
    @MockitoBean StorageStrategy storage;
    @MockitoBean ImageUtil imageUtil;
    @MockitoBean MediaRateLimitService rateLimit;
    @MockitoBean MediaUploadValidationService validation;

    @Test
    void partialFailureRetainsPublishedAssetAndDurableFailedAttempt() throws Exception {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("diaryprobe")
                .name("Synthetic").email("direct-diary@example.invalid").role("ROLE_USER").enabled(true).build());
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(config.getMediaUploadUrlTtlSeconds()).thenReturn(900);
        when(config.getMediaDailyUploadBytesLimit()).thenReturn(1000L);
        when(config.getMediaDiaryDailyCountLimit()).thenReturn(20);
        when(config.getMaxImagesPerDiary()).thenReturn(5);
        when(imageUtil.getImageDimension(any(byte[].class))).thenReturn(new ImageUtil.ImageDimension(2, 2));
        when(storage.deleteChecked(anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("synthetic delete failure")));
        var calls = new AtomicInteger();
        when(storage.uploadBytes(any(), eq("image/webp"), eq("synthetic-bucket"), anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(3);
            assertThat(attempts.findAll()).anySatisfy(attempt -> {
                assertThat(attempt.getObjectKey()).isEqualTo(key);
                assertThat(attempt.getStatus()).isEqualTo(MediaFinalizeAttemptStatus.ACTIVE);
            });
            return calls.incrementAndGet() == 1 ? Mono.just("synthetic-bucket/" + key)
                    : Mono.error(new IllegalStateException("synthetic upload failure"));
        });
        var processed = new ImageUtil.ProcessedImage(new byte[] {1, 2, 3}, "image/webp", "webp");
        when(imageUtil.process(any(org.springframework.web.multipart.MultipartFile.class), eq("diary"))).thenReturn(processed);
        var imageService = new com.example.cheerboard.storage.service.ImageService(
                mock(com.example.cheerboard.storage.repository.PostImageRepository.class),
                mock(com.example.cheerboard.repo.CheerPostRepo.class), storage,
                mock(com.example.cheerboard.storage.validator.ImageValidator.class), config,
                mock(com.example.cheerboard.config.CurrentUser.class),
                mock(com.example.cheerboard.service.PermissionValidator.class),
                mock(org.springframework.cache.CacheManager.class),
                mock(org.springframework.data.redis.core.StringRedisTemplate.class), imageUtil,
                mock(com.example.common.image.ImageOptimizationMetricsService.class),
                mock(com.example.auth.service.PublicVisibilityVerifier.class), mock(MediaObjectKeyGuard.class),
                mock(CheerIndividualMediaDeletion.class), transactionManager, assets, links,
                mock(com.example.cheerboard.storage.service.CheerPostPurgeReferenceGuard.class), uploads);
        var first = new org.springframework.mock.web.MockMultipartFile("images", "a.png", "image/png", new byte[] {1});
        var second = new org.springframework.mock.web.MockMultipartFile("images", "b.png", "image/png", new byte[] {2});
        try {
            assertThatThrownBy(() -> imageService.uploadDiaryImages(user.getId(), 1L, java.util.List.of(first, second)).block())
                    .isInstanceOf(RuntimeException.class);
            assertThat(assets.findAll()).anySatisfy(asset -> {
                assertThat(asset.getStatus()).isEqualTo(MediaAssetStatus.READY);
                assertThat(asset.getObjectKey()).startsWith("media/diary/" + user.getId() + "/");
            });
            assertThat(assets.findAll()).anySatisfy(asset -> {
                assertThat(asset.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
                assertThat(asset.getFinalizeToken()).isNotBlank();
            });
            assertThat(assets.findUnlinkedAssetsOlderThan(MediaAssetStatus.READY, LocalDateTime.now().plusSeconds(1),
                    org.springframework.data.domain.PageRequest.of(0, 10)))
                    .singleElement().satisfies(asset ->
                            assertThat(asset.getObjectKey()).startsWith("media/diary/" + user.getId() + "/"));
            assertThat(attempts.findAll()).extracting(attempt -> attempt.getStatus())
                    .contains(MediaFinalizeAttemptStatus.PUBLISHED, MediaFinalizeAttemptStatus.CLEANUP_REQUIRED);
            when(storage.deleteChecked(anyString(), anyString())).thenReturn(Mono.empty());
            when(storage.exists(anyString(), anyString())).thenReturn(Mono.just(false));
            assertThat(cleanup.cleanupDueAttempts(LocalDateTime.now().plusMinutes(16))).isEqualTo(1);
            assertThat(attempts.findAll()).extracting(attempt -> attempt.getStatus())
                    .contains(MediaFinalizeAttemptStatus.PUBLISHED, MediaFinalizeAttemptStatus.CLEANED);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(imageService, "shutdownImageUploadExecutor");
            attempts.deleteAll();
            assets.deleteAll();
            users.deleteById(user.getId());
        }
    }

    @Test
    void lateUploadCannotOverwriteNewFinalizeClaim() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("diarylate")
                .name("Synthetic").email("diary-late@example.invalid").role("ROLE_USER").enabled(true).build());
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(config.getMediaUploadUrlTtlSeconds()).thenReturn(900);
        when(config.getMediaDailyUploadBytesLimit()).thenReturn(1000L);
        when(config.getMediaDiaryDailyCountLimit()).thenReturn(20);
        when(imageUtil.getImageDimension(any(byte[].class))).thenReturn(new ImageUtil.ImageDimension(2, 2));
        var objectExists = new java.util.concurrent.atomic.AtomicBoolean();
        var deletes = new AtomicInteger();
        when(storage.deleteChecked(anyString(), anyString())).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            deletes.incrementAndGet();
            objectExists.set(false);
        }));
        when(storage.exists(anyString(), anyString())).thenAnswer(invocation -> Mono.fromSupplier(objectExists::get));
        var winningToken = new java.util.concurrent.atomic.AtomicReference<String>();
        when(storage.uploadBytes(any(), eq("image/webp"), eq("synthetic-bucket"), anyString()))
                .thenAnswer(invocation -> Mono.fromCallable(() -> {
                    var oldAttempt = attempts.findAll().getFirst();
                    jdbc.update("update media_assets set finalize_lease_until = ? where id = ?",
                            LocalDateTime.now().minusMinutes(1), oldAttempt.getMediaAssetId());
                    var winner = claims.claim(user.getId(), oldAttempt.getMediaAssetId(), "synthetic-bucket").orElseThrow();
                    winningToken.set(winner.token());
                    assertThat(cleanup.cleanupDueAttempts(LocalDateTime.now().plusSeconds(1))).isEqualTo(1);
                    objectExists.set(true);
                    return invocation.<String>getArgument(3);
                }));
        var processed = new ImageUtil.ProcessedImage(new byte[] {1, 2, 3}, "image/webp", "webp");
        try {
            assertThatThrownBy(() -> uploads.upload(user.getId(), processed)).isInstanceOf(IllegalStateException.class);
            var asset = assets.findAll().getFirst();
            assertThat(asset.getStatus()).isEqualTo(MediaAssetStatus.FINALIZING);
            assertThat(asset.getFinalizeToken()).isEqualTo(winningToken.get()).isNotBlank();
            assertThat(attempts.findAll()).extracting(attempt -> attempt.getStatus())
                    .contains(MediaFinalizeAttemptStatus.ACTIVE, MediaFinalizeAttemptStatus.CLEANED);
            assertThat(deletes).hasValue(2);
            assertThat(objectExists).isFalse();
        } finally {
            attempts.deleteAll();
            assets.deleteAll();
            users.deleteById(user.getId());
        }
    }
}
