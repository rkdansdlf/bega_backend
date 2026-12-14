package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Entity.SeatViewPhoto.SourceType;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.BegaDiary.Service.SeatViewClassificationService;
import com.example.BegaDiary.Service.SeatViewService;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.entity.PostImage;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.service.CheerPostPurgeReferenceGuard;
import com.example.cheerboard.storage.service.ImageService;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.TeamRepository;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({MediaLinkService.class, MediaObjectKeyGuard.class, CheerMediaPurgeReservation.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SharedLegacyMediaRaceIntegrationTest {
    @Autowired UserRepository users;
    @Autowired TeamRepository teams;
    @Autowired GameRepository games;
    @Autowired BegaDiaryRepository diaries;
    @Autowired CheerPostRepo posts;
    @Autowired PostImageRepository images;
    @Autowired SeatViewPhotoRepository seatViews;
    @Autowired ReportEvidenceMediaRetentionRepository retention;
    @Autowired MediaAssetRepository assets;
    @Autowired MediaAssetLinkRepository assetLinks;
    @Autowired MediaLinkService mediaLinks;
    @Autowired MediaObjectKeyGuard keyGuard;
    @Autowired CheerMediaPurgeReservation purgeReservation;
    @Autowired PlatformTransactionManager transactions;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @MockitoBean StorageConfig config;
    @MockitoBean StorageStrategy storage;

    @Test
    void postPurgeMustNotDeleteImageStillUsedByChatMessage() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("chatpurgeprobe")
                .name("Synthetic").email("chat-purge-probe@example.invalid").role("ROLE_USER").enabled(true).build());
        var team = teams.saveAndFlush(TeamEntity.builder().teamId("ZY").teamName("Synthetic")
                .teamShortName("ZY").city("Synthetic").build());
        var post = posts.saveAndFlush(CheerPost.builder().author(user).team(team).content("synthetic").build());
        String path = "chat/" + user.getId() + "/shared.webp";
        images.saveAndFlush(PostImage.builder().post(post).storagePath(path).mimeType("image/webp").bytes(3L).build());
        jdbc.update("INSERT INTO chat_messages (party_id, sender_id, sender_name, message, image_url, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                999L, user.getId(), "Synthetic", "synthetic", path, java.time.Instant.now());
        when(config.getCheerBucket()).thenReturn("synthetic-bucket");
        when(storage.deleteChecked("synthetic-bucket", path)).thenReturn(Mono.empty());
        var guard = new CheerPostPurgeReferenceGuard(retention, seatViews, config);
        var imageService = new ImageService(images, posts, storage,
                mock(com.example.cheerboard.storage.validator.ImageValidator.class), config,
                mock(com.example.cheerboard.config.CurrentUser.class), mock(com.example.cheerboard.service.PermissionValidator.class),
                mock(org.springframework.cache.CacheManager.class), mock(org.springframework.data.redis.core.StringRedisTemplate.class),
                mock(com.example.common.image.ImageUtil.class), mock(com.example.common.image.ImageOptimizationMetricsService.class),
                mock(com.example.auth.service.PublicVisibilityVerifier.class), keyGuard, mock(CheerIndividualMediaDeletion.class),
                transactions, assets, assetLinks, guard, mock(DiaryDirectMediaUploadService.class));
        try {
            assertThat(imageService.deleteImagesByPostId(post.getId())).isFalse();
            verify(storage, never()).deleteChecked("synthetic-bucket", path);
        } finally {
            jdbc.update("DELETE FROM chat_messages WHERE image_url = ?", path);
            images.deleteAll();
            posts.deleteById(post.getId());
            teams.deleteById(team.getTeamId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void diaryObjectIsHeldWhenSeatViewReferenceIsCreatedAfterPurgeAttempt() throws Exception {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("sharedprobe")
                .name("Synthetic").email("shared-probe@example.invalid").role("ROLE_USER").enabled(true).build());
        var team = teams.saveAndFlush(TeamEntity.builder().teamId("ZX").teamName("Synthetic")
                .teamShortName("ZX").city("Synthetic").build());
        var game = games.saveAndFlush(GameEntity.builder().gameId("shared-race").gameDate(LocalDate.of(2026, 1, 1)).build());
        var diary = diaries.saveAndFlush(BegaDiary.builder().user(user).game(game).diaryDate(LocalDate.of(2026, 1, 1))
                .team("synthetic").stadium("synthetic").mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.ATTENDED).photoUrls(new ArrayList<>()).build());
        var post = posts.saveAndFlush(CheerPost.builder().author(user).team(team).content("synthetic").build());
        String path = "diary/" + user.getId() + "/" + diary.getId() + "/shared.webp";
        images.saveAndFlush(PostImage.builder().post(post).storagePath(path).mimeType("image/webp").bytes(3L).build());
        jdbc.update("update cheer_post set deleted = ? where id = ?", true, post.getId());
        when(config.getCheerBucket()).thenReturn("synthetic-bucket");
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(storage.download("synthetic-bucket", path)).thenReturn(Mono.just(new StoredObject(new byte[] {1}, "image/webp")));
        when(storage.getUrl(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(Mono.just("https://synthetic.invalid/preview"));
        when(storage.deleteChecked("synthetic-bucket", path)).thenReturn(Mono.empty());
        var guard = spy(new CheerPostPurgeReferenceGuard(retention, seatViews, config));
        var imageService = new ImageService(images, posts, storage,
                mock(com.example.cheerboard.storage.validator.ImageValidator.class), config,
                mock(com.example.cheerboard.config.CurrentUser.class), mock(com.example.cheerboard.service.PermissionValidator.class),
                mock(org.springframework.cache.CacheManager.class), mock(org.springframework.data.redis.core.StringRedisTemplate.class),
                mock(com.example.common.image.ImageUtil.class), mock(com.example.common.image.ImageOptimizationMetricsService.class),
                mock(com.example.auth.service.PublicVisibilityVerifier.class), keyGuard, mock(CheerIndividualMediaDeletion.class),
                transactions, assets, assetLinks, guard, mock(DiaryDirectMediaUploadService.class));
        var seatService = new SeatViewService(seatViews, diaries, imageService, mock(SeatViewClassificationService.class),
                mock(com.example.leaderboard.service.ScoringService.class), mediaLinks);
        var boundary = mock(com.example.cheerboard.service.CheerPostTransactionBoundary.class);
        when(boundary.inWriteTransaction(any())).thenAnswer(invocation -> {
            java.util.function.Supplier<?> operation = invocation.getArgument(0);
            return new TransactionTemplate(transactions).execute(status -> operation.get());
        });
        var postService = new com.example.cheerboard.service.CheerPostService(posts, null, teams, users, null,
                imageService, images, null, null, null, null, null, null, null, null, mediaLinks, config,
                null, boundary, purgeReservation);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var purge = executor.submit(() -> postService.cleanupSoftDeletedPost(post.getId()));
            assertThat(purge.get(10, TimeUnit.SECONDS)).isFalse();
            assertThat(jdbc.queryForObject("SELECT purge_started_at FROM cheer_post WHERE id = ?",
                    java.time.LocalDateTime.class, post.getId())).isNotNull();
            assertThat(jdbc.queryForObject("SELECT purge_claim_token FROM cheer_post WHERE id = ?",
                    String.class, post.getId())).isNull();
            assertThat(jdbc.queryForObject("SELECT purge_retry_at FROM cheer_post WHERE id = ?",
                    java.time.LocalDateTime.class, post.getId())).isAfter(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM post_images WHERE post_id = ?", Long.class, post.getId())).isEqualTo(1L);
            new TransactionTemplate(transactions).executeWithoutResult(status -> seatService.createCandidatesFromStoragePaths(
                    diary.getId(), user.getId(), List.of(path), List.of(SourceType.TICKET_SCAN)));
            verify(storage, never()).deleteChecked("synthetic-bucket", path);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> imageService
                    .deleteDiaryImages(List.of(path), user.getId(), diary.getId()).block())
                    .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
            verify(storage, never()).delete("synthetic-bucket", path);
        } finally {
            seatViews.deleteAll();
            images.deleteAll();
            jdbc.update("delete from cheer_post where id = ?", post.getId());
            diaries.deleteById(diary.getId());
            games.deleteById(game.getId());
            teams.deleteById(team.getTeamId());
            users.deleteById(user.getId());
        }
    }
}
