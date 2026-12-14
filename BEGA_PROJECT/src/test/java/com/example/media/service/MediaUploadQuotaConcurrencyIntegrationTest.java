package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.PresignedUpload;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.common.image.ImageUtil;
import com.example.media.dto.InitMediaUploadRequest;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.exception.MediaQuotaExceededException;
import com.example.media.repository.MediaAssetRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({MediaUploadService.class, MediaQuotaService.class, MediaCleanupReferenceGuard.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MediaUploadQuotaConcurrencyIntegrationTest {
    @Autowired MediaUploadService uploads;
    @Autowired MediaQuotaService quota;
    @Autowired MediaAssetRepository assets;
    @Autowired UserRepository users;
    @MockitoBean StorageConfig config;
    @MockitoBean StorageStrategy storage;
    @MockitoBean MediaFinalizeClaimService finalizeClaims;
    @MockitoBean MediaFinalizeAttemptCleanupService attemptCleanup;
    @MockitoBean MediaUploadValidationService validation;
    @MockitoBean MediaRateLimitService rateLimit;
    @MockitoBean ImageUtil imageUtil;
    @MockitoBean ImageOptimizationMetricsService metrics;

    @ParameterizedTest
    @EnumSource(value = MediaDomain.class, names = {"DIARY", "CHAT"})
    void concurrentReservationsCannotExceedDailyByteQuota(MediaDomain secondDomain) throws Exception {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("quota-probe")
                .name("Synthetic").email("quota-probe@example.invalid").role("ROLE_USER").enabled(true).build());
        when(config.getMediaDailyUploadBytesLimit()).thenReturn(100L);
        when(config.getMediaDiaryDailyCountLimit()).thenReturn(20);
        when(config.getMediaChatDailyCountLimit()).thenReturn(20);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(config.getCheerBucket()).thenReturn("synthetic-bucket");
        when(config.getMediaUploadUrlTtlSeconds()).thenReturn(900);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        when(storage.presignPut(anyString(), anyString(), anyString(), anyLong(), anyInt())).thenAnswer(invocation ->
                Mono.fromCallable(() -> {
                    if (calls.incrementAndGet() == 1) {
                        entered.countDown();
                        if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                    }
                    return new PresignedUpload("https://synthetic.invalid/upload", Map.of());
                }));
        var request = new InitMediaUploadRequest(MediaDomain.DIARY, "synthetic.png", "image/png", 60L, 10, 10);
        var secondRequest = new InitMediaUploadRequest(secondDomain, "synthetic.png", "image/png", 60L, 10, 10);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> uploads.initUpload(user.getId(), request));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> uploads.initUpload(user.getId(), secondRequest));
                assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(MediaQuotaExceededException.class);
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).assetId()).isNotNull();
        } finally {
            assets.deleteAll();
            users.deleteById(user.getId());
        }
    }

    @Test
    void failedSigningReleasesUnissuedReservationFromQuota() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("sign-probe")
                .name("Synthetic").email("sign-probe@example.invalid").role("ROLE_USER").enabled(true).build());
        when(config.getMediaDailyUploadBytesLimit()).thenReturn(100L);
        when(config.getMediaDiaryDailyCountLimit()).thenReturn(20);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(config.getMediaUploadUrlTtlSeconds()).thenReturn(900);
        when(storage.presignPut(anyString(), anyString(), anyString(), anyLong(), anyInt()))
                .thenReturn(Mono.error(new IllegalStateException("synthetic signing failure")));
        try {
            var request = new InitMediaUploadRequest(MediaDomain.DIARY, "synthetic.png", "image/png", 60L, 10, 10);
            assertThatThrownBy(() -> uploads.initUpload(user.getId(), request)).isInstanceOf(IllegalStateException.class);
            assertThat(assets.findByOwnerUserIdAndIdGreaterThanOrderByIdAsc(user.getId(), 0L,
                    org.springframework.data.domain.PageRequest.of(0, 10)))
                    .singleElement().satisfies(asset -> {
                        assertThat(asset.getStatus()).isEqualTo(com.example.media.entity.MediaAssetStatus.DELETED);
                        assertThat(asset.getStagingObjectKey()).startsWith("media/staging/diary/");
                        assertThat(asset.getFinalizeToken()).isNotBlank();
                        assertThat(asset.getFinalizeLeaseUntil()).isAfter(asset.getUploadExpiresAt());
                        assertThat(asset.getUploadExpiresAt()).isNotNull();
                    });
            assertThat(assets.sumDailyUsageBytes(user.getId(),
                    java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"))
                            .atStartOfDay(java.time.ZoneId.of("Asia/Seoul"))
                            .withZoneSameInstant(java.time.ZoneId.systemDefault())
                            .toLocalDateTime(),
                    com.example.media.entity.MediaAssetStatus.DELETED,
                    MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE)).isZero();
        } finally {
            assets.deleteAll();
            users.deleteById(user.getId());
        }
    }

    @Test
    void legacyProfileCleanupReservationDoesNotConsumeUploadQuota() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("profile-quota")
                .name("Synthetic").email("profile-quota-probe@example.invalid").role("ROLE_USER").enabled(true).build());
        when(config.getMediaDailyUploadBytesLimit()).thenReturn(1_000L);
        when(config.getMediaProfileDailyCountLimit()).thenReturn(1);
        var now = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).atStartOfDay().plusHours(1);
        var legacyKey = "profiles/" + user.getId() + "/legacy.png";
        var uploadedKey = "profiles/" + user.getId() + "/uploaded.png";
        try {
            assets.saveAndFlush(MediaAsset.builder()
                    .ownerUserId(user.getId()).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                    .declaredContentType("application/octet-stream").declaredBytes(0L)
                    .declaredWidth(0).declaredHeight(0)
                    .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                    .objectKey(legacyKey)
                    .storedContentType(MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE)
                    .uploadExpiresAt(now).build());

            assertThatCode(() -> quota.assertWithinQuota(user.getId(), MediaDomain.PROFILE, 100L))
                    .doesNotThrowAnyException();

            assets.saveAndFlush(MediaAsset.builder()
                    .ownerUserId(user.getId()).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                    .declaredContentType("image/png").declaredBytes(40L)
                    .declaredWidth(10).declaredHeight(10)
                    .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                    .objectKey(uploadedKey)
                    .storedContentType("image/png").storedBytes(40L)
                    .uploadExpiresAt(now).build());

            assertThatThrownBy(() -> quota.assertWithinQuota(user.getId(), MediaDomain.PROFILE, 100L))
                    .isInstanceOf(MediaQuotaExceededException.class);
        } finally {
            assets.deleteAll(assets.findByObjectKeyIn(List.of(legacyKey, uploadedKey)));
            users.deleteById(user.getId());
        }
    }

    @Test
    void cancellationDoesNotOverwriteAnAlreadyClaimedFinalize() {
        var asset = assets.saveAndFlush(com.example.media.entity.MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.DIARY).status(com.example.media.entity.MediaAssetStatus.FINALIZING)
                .declaredContentType("image/png").declaredBytes(60L).declaredWidth(10).declaredHeight(10)
                .stagingObjectKey("media/staging/diary/synthetic")
                .uploadExpiresAt(java.time.LocalDateTime.now().plusMinutes(5))
                .finalizeToken("synthetic-claim").build());
        try {
            quota.cancelUnissuedReservation(7L, asset.getId());
            var after = assets.findById(asset.getId()).orElseThrow();
            assertThat(after.getStatus()).isEqualTo(com.example.media.entity.MediaAssetStatus.FINALIZING);
            assertThat(after.getFinalizeToken()).isEqualTo("synthetic-claim");
        } finally {
            assets.deleteById(asset.getId());
        }
    }
}
