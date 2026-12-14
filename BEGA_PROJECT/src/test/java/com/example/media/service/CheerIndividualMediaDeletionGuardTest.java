package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.common.exception.ConflictBusinessException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({CheerIndividualMediaDeletion.class, MediaCleanupReferenceGuard.class})
class CheerIndividualMediaDeletionGuardTest {
    @Autowired MediaAssetRepository assets;
    @Autowired CheerPostRepo posts;
    @Autowired UserRepository users;
    @Autowired TeamRepository teams;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.example.kbo.repository.GameRepository games;
    @Autowired com.example.BegaDiary.Repository.BegaDiaryRepository diaries;
    @Autowired CheerIndividualMediaDeletion individualMediaDeletion;
    @Autowired MediaCleanupReferenceGuard cleanupReferences;
    @MockitoBean com.example.cheerboard.storage.config.StorageConfig storageConfig;

    @Test
    void ordinaryAuthorAndAssetOwnerPassTheGuard() {
        Fixture fixture = fixture(user("author", null, false), user("owner", null, false));

        assertThatCode(() -> individualMediaDeletion.lockOwners(fixture.key(), fixture.author().getId()))
                .doesNotThrowAnyException();
    }

    @Test
    void authorInGracePeriodBlocksTheGuard() {
        Fixture fixture = fixture(user("gauthor", LocalDateTime.now().plusDays(7), false),
                user("owner", null, false));

        assertThatThrownBy(() -> individualMediaDeletion.lockOwners(fixture.key(), fixture.author().getId()))
                .isInstanceOf(ConflictBusinessException.class);
    }

    @Test
    void assetOwnerInGracePeriodBlocksTheGuard() {
        Fixture fixture = fixture(user("author", null, false),
                user("gowner", LocalDateTime.now().plusDays(7), false));

        assertThatThrownBy(() -> individualMediaDeletion.lockOwners(fixture.key(), fixture.author().getId()))
                .isInstanceOf(ConflictBusinessException.class);
    }

    @Test
    void tombstoneAuthorWithOpenReportBlocksTheGuard() {
        UserEntity tombstone = user("tauth", null, true);
        Fixture fixture = fixture(tombstone, user("owner", null, false));
        insertOpenReport(fixture.postOfAuthor(), fixture.reporter().getId());

        assertThatThrownBy(() -> individualMediaDeletion.lockOwners(fixture.key(), tombstone.getId()))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @Test
    void tombstoneAuthorWithoutOpenReportPassesTheGuard() {
        UserEntity tombstone = user("tquiet", null, true);
        Fixture fixture = fixture(tombstone, user("owner", null, false));

        assertThatCode(() -> individualMediaDeletion.lockOwners(fixture.key(), tombstone.getId()))
                .doesNotThrowAnyException();
    }

    @Test
    void tombstoneAssetOwnerWithOpenReportBlocksTheGuard() {
        UserEntity tombstoneOwner = user("towner", null, true);
        Fixture fixture = fixture(user("author", null, false), tombstoneOwner);
        insertOpenReport(fixture.postOfOwner(), fixture.reporter().getId());

        assertThatThrownBy(() -> individualMediaDeletion.lockOwners(fixture.key(), fixture.author().getId()))
                .isInstanceOf(ConflictBusinessException.class);
    }

    @Test
    void openReportOnActiveAuthorPassesTheGuard() {
        Fixture fixture = fixture(user("oauthor", null, false), user("oowner", null, false));
        insertOpenReport(fixture.postOfAuthor(), fixture.reporter().getId());

        assertThatCode(() -> individualMediaDeletion.lockOwners(fixture.key(), fixture.author().getId()))
                .doesNotThrowAnyException();
    }

    @Test
    void reserveRefusesMismatchedPathWithoutTouchingAsset() {
        Fixture fixture = fixture(user("rauthor", null, false), user("rowner", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        var candidate = new CheerIndividualMediaDeletion.Candidate(asset.getId(), asset.getOwnerUserId(), fixture.key());

        assertThatThrownBy(() -> individualMediaDeletion.reserve(candidate, 0L, 0L, "media/cheer/other.webp"))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"synthetic-bucket/", "\tsynthetic-bucket/"})
    void reserveRejectsOtherPostImageUsingBucketPrefixedAlias(String aliasPrefix) {
        Fixture fixture = fixture(user("aliasa", null, false), user("aliaso", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        org.mockito.Mockito.when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        jdbc.update("INSERT INTO media_asset_links (asset_id, domain, entity_id, role, linked_at) VALUES (?, ?, ?, ?, ?)",
                asset.getId(), "CHEER", fixture.postOfAuthor(), "CHEER_IMAGE", LocalDateTime.now());
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfOwner(), aliasPrefix + fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        Long imageId = jdbc.queryForObject("SELECT id FROM post_images WHERE storage_path = ?", Long.class, fixture.key());
        var candidate = new CheerIndividualMediaDeletion.Candidate(asset.getId(), asset.getOwnerUserId(), fixture.key());

        assertThatThrownBy(() -> individualMediaDeletion.reserve(candidate, fixture.postOfAuthor(), imageId, fixture.key()))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @Test
    void reserveRejectsManagedImageStillUsedInChat() {
        Fixture fixture = fixture(user("chata", null, false), user("chato", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        org.mockito.Mockito.when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        jdbc.update("INSERT INTO media_asset_links (asset_id, domain, entity_id, role, linked_at) VALUES (?, ?, ?, ?, ?)",
                asset.getId(), "CHEER", fixture.postOfAuthor(), "CHEER_IMAGE", LocalDateTime.now());
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        jdbc.update("INSERT INTO chat_messages (party_id, sender_id, sender_name, message, image_url, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                999L, fixture.owner().getId(), "Synthetic", "synthetic", "synthetic-bucket/" + fixture.key(), java.time.Instant.now());
        Long imageId = jdbc.queryForObject("SELECT id FROM post_images WHERE storage_path = ?", Long.class, fixture.key());
        var candidate = new CheerIndividualMediaDeletion.Candidate(asset.getId(), asset.getOwnerUserId(), fixture.key());

        assertThatThrownBy(() -> individualMediaDeletion.reserve(candidate, fixture.postOfAuthor(), imageId, fixture.key()))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"profile_image_url", "profile_feed_image_url"})
    void reserveRejectsManagedImageStillUsedAsProfile(String column) {
        Fixture fixture = fixture(user("profa", null, false), user("profo", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        org.mockito.Mockito.when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        jdbc.update("INSERT INTO media_asset_links (asset_id, domain, entity_id, role, linked_at) VALUES (?, ?, ?, ?, ?)",
                asset.getId(), "CHEER", fixture.postOfAuthor(), "CHEER_IMAGE", LocalDateTime.now());
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        jdbc.update("UPDATE users SET " + column + " = ? WHERE id = ?", "synthetic-bucket/" + fixture.key(), fixture.reporter().getId());
        Long imageId = jdbc.queryForObject("SELECT id FROM post_images WHERE storage_path = ?", Long.class, fixture.key());
        var candidate = new CheerIndividualMediaDeletion.Candidate(asset.getId(), asset.getOwnerUserId(), fixture.key());

        assertThatThrownBy(() -> individualMediaDeletion.reserve(candidate, fixture.postOfAuthor(), imageId, fixture.key()))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @Test
    void reserveRejectsManagedImageStillUsedInDiary() {
        Fixture fixture = fixture(user("diarya", null, false), user("diaryo", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        org.mockito.Mockito.when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        jdbc.update("INSERT INTO media_asset_links (asset_id, domain, entity_id, role, linked_at) VALUES (?, ?, ?, ?, ?)",
                asset.getId(), "CHEER", fixture.postOfAuthor(), "CHEER_IMAGE", LocalDateTime.now());
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        var date = java.time.LocalDate.of(2026, 1, 1);
        var game = games.saveAndFlush(com.example.kbo.entity.GameEntity.builder().gameId("diary-share-probe").gameDate(date).build());
        diaries.saveAndFlush(com.example.BegaDiary.Entity.BegaDiary.builder().user(fixture.reporter()).game(game).diaryDate(date)
                .team("synthetic").stadium("synthetic").mood(com.example.BegaDiary.Entity.BegaDiary.DiaryEmoji.HAPPY)
                .type(com.example.BegaDiary.Entity.BegaDiary.DiaryType.ATTENDED)
                .photoUrls(new java.util.ArrayList<>(java.util.List.of("synthetic-bucket/" + fixture.key()))).build());
        Long imageId = jdbc.queryForObject("SELECT id FROM post_images WHERE storage_path = ?", Long.class, fixture.key());
        var candidate = new CheerIndividualMediaDeletion.Candidate(asset.getId(), asset.getOwnerUserId(), fixture.key());

        assertThatThrownBy(() -> individualMediaDeletion.reserve(candidate, fixture.postOfAuthor(), imageId, fixture.key()))
                .isInstanceOf(ConflictBusinessException.class);
        assertAssetStillReady(fixture.key());
    }

    @Test
    void tombstoneCleanupMustNotDeleteAnObjectStillUsedByPost() {
        Fixture fixture = fixture(user("tomba", null, false), user("tombo", null, false));
        MediaAsset asset = assets.findByObjectKey(fixture.key()).orElseThrow();
        asset.setStatus(MediaAssetStatus.DELETED);
        asset.setFinalizeToken("synthetic-token");
        asset.setFinalizeLeaseUntil(LocalDateTime.now().minusMinutes(1));
        asset.setStagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY);
        assets.saveAndFlush(asset);
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), fixture.key(), "image/webp", 10L, java.time.Instant.now(), false);
        var claims = org.mockito.Mockito.mock(MediaFinalizeClaimService.class);
        var attempts = org.mockito.Mockito.mock(MediaFinalizeAttemptCleanupService.class);
        var storage = org.mockito.Mockito.mock(com.example.cheerboard.storage.strategy.StorageStrategy.class);
        org.mockito.Mockito.when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        org.mockito.Mockito.when(storageConfig.getMediaCleanupBatchSize()).thenReturn(10);
        org.mockito.Mockito.when(claims.claimDeletedTombstoneForCleanup(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of(new MediaFinalizeClaimService.FinalizeCleanupClaim(asset, "synthetic-token")));
        org.mockito.Mockito.when(storage.deleteChecked("synthetic-bucket", fixture.key())).thenReturn(reactor.core.publisher.Mono.empty());
        org.mockito.Mockito.when(storage.exists("synthetic-bucket", fixture.key())).thenReturn(reactor.core.publisher.Mono.just(false));
        var service = new MediaUploadService(assets, claims, attempts,
                org.mockito.Mockito.mock(com.example.media.repository.MediaAssetLinkRepository.class), storage, storageConfig,
                org.mockito.Mockito.mock(MediaUploadValidationService.class), org.mockito.Mockito.mock(MediaQuotaService.class),
                org.mockito.Mockito.mock(MediaRateLimitService.class), org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class),
                org.mockito.Mockito.mock(com.example.common.image.ImageOptimizationMetricsService.class), cleanupReferences);

        service.cleanupDeletedFinalizeTombstones();

        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked("synthetic-bucket", fixture.key());
        org.mockito.Mockito.verify(claims).updateDeletedTombstoneVerification(
                new MediaFinalizeClaimService.FinalizeCleanupClaim(asset, "synthetic-token"), null);
        org.mockito.Mockito.verify(claims, org.mockito.Mockito.never())
                .clearDeletedTombstone(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void finalizeAttemptCleanupKeepsAnObjectStillUsedByPost() {
        Fixture fixture = fixture(user("trya", null, false), user("tryo", null, false));
        String attemptId = "synthetic-attempt";
        String bucket = "synthetic-bucket";
        String path = fixture.key() + ".attempt";
        var attempt = org.mockito.Mockito.mock(com.example.media.entity.MediaFinalizeAttempt.class);
        org.mockito.Mockito.when(attempt.getAttemptId()).thenReturn(attemptId);
        org.mockito.Mockito.when(attempt.getBucketName()).thenReturn(bucket);
        org.mockito.Mockito.when(attempt.getObjectKey()).thenReturn(path);
        jdbc.update("INSERT INTO post_images (post_id, storage_path, mime_type, bytes, created_at, is_thumbnail) VALUES (?, ?, ?, ?, ?, ?)",
                fixture.postOfAuthor(), bucket + "/" + path, "image/webp", 10L,
                java.time.Instant.now(), false);
        var claims = org.mockito.Mockito.mock(MediaFinalizeClaimService.class);
        var storage = org.mockito.Mockito.mock(com.example.cheerboard.storage.strategy.StorageStrategy.class);
        var cleanup = new MediaFinalizeAttemptCleanupService(claims, storage, cleanupReferences);
        var claim = new MediaFinalizeClaimService.FinalizeAttemptCleanupClaim(attempt, "synthetic-cleanup");
        LocalDateTime now = LocalDateTime.now();
        org.mockito.Mockito.when(attempt.getCleanupLeaseUntil()).thenReturn(now.plusMinutes(15));
        org.mockito.Mockito.when(claims.findDueAttemptCleanupIds(now, java.util.Set.of()))
                .thenReturn(java.util.List.of(attemptId));
        org.mockito.Mockito.when(claims.findDueAttemptCleanupIds(now, java.util.Set.of(attemptId)))
                .thenReturn(java.util.List.of());
        org.mockito.Mockito.when(claims.claimDueAttemptCleanup(attemptId, now))
                .thenReturn(java.util.Optional.of(claim));
        org.mockito.Mockito.when(storage.deleteChecked(bucket, path))
                .thenReturn(reactor.core.publisher.Mono.empty());
        org.mockito.Mockito.when(storage.exists(bucket, path))
                .thenReturn(reactor.core.publisher.Mono.just(false));

        assertThat(cleanup.cleanupDueAttempts(now)).isEqualTo(1);

        org.mockito.Mockito.verifyNoInteractions(storage);
        org.mockito.Mockito.verify(claims).finishAttemptCleanup(claim, false, now);
    }

    private void assertAssetStillReady(String key) {
        assertThat(assets.findByObjectKey(key).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
    }

    private Fixture fixture(UserEntity author, UserEntity owner) {
        UserEntity reporter = user("reporter", null, false);
        TeamEntity team = teams.saveAndFlush(TeamEntity.builder().teamId("ZI").teamName("Synthetic")
                .teamShortName("ZI").city("Synthetic").build());
        CheerPost postOfAuthor = posts.saveAndFlush(CheerPost.builder().author(author).team(team)
                .content("synthetic").build());
        CheerPost postOfOwner = posts.saveAndFlush(CheerPost.builder().author(owner).team(team)
                .content("synthetic").build());
        String key = "media/cheer/synthetic/" + UUID.randomUUID() + ".webp";
        assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(owner.getId()).domain(MediaDomain.CHEER).status(MediaAssetStatus.READY)
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .stagingObjectKey("synthetic-stage-" + UUID.randomUUID()).objectKey(key)
                .uploadExpiresAt(LocalDateTime.now().plusHours(1)).build());
        return new Fixture(key, author, owner, reporter, postOfAuthor.getId(), postOfOwner.getId());
    }

    private UserEntity user(String handle, LocalDateTime scheduledFor, boolean tombstone) {
        boolean pending = scheduledFor != null || tombstone;
        return users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID())
                .handle(handle + "-" + UUID.randomUUID().toString().substring(0, 6)).name("Synthetic")
                .email(handle + "-" + UUID.randomUUID() + "@example.invalid")
                .role("ROLE_USER").enabled(!pending).pendingDeletion(pending)
                .deletionScheduledFor(scheduledFor).locked(tombstone).build());
    }

    private void insertOpenReport(Long postId, Long reporterId) {
        jdbc.update("INSERT INTO cheer_post_reports (post_id, reporter_id, reason, status, appeal_status, appeal_count, createdat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                postId, reporterId, "OTHER", "PENDING", "NONE", 0, LocalDateTime.now().minusDays(2));
    }

    private record Fixture(String key, UserEntity author, UserEntity owner, UserEntity reporter,
                           Long postOfAuthor, Long postOfOwner) {
    }
}
