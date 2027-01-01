package com.example.BegaDiary.Service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.service.ImageService;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.service.MediaLinkService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({BegaDiaryService.class, MediaLinkService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DiaryManagedUploadRollbackIntegrationTest {
    @Autowired BegaDiaryService diariesService;
    @Autowired BegaDiaryRepository diaries;
    @Autowired UserRepository users;
    @Autowired GameRepository games;
    @Autowired MediaAssetRepository assets;
    @Autowired MediaAssetLinkRepository links;
    @Autowired MediaLinkService mediaLinks;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired com.example.BegaDiary.Repository.SeatViewPhotoRepository seatViewPhotos;
    @MockitoBean ImageService images;
    @MockitoBean BegaGameService gameService;
    @MockitoBean SeatViewService seatViews;
    @MockitoBean com.example.kbo.service.TicketVerificationTokenStore tickets;
    @MockitoBean com.example.leaderboard.service.AchievementService achievements;

    @Test
    void deleteFailureKeepsDiaryPhotoAndSeatViewInDatabase() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("diaryhold")
                .name("Synthetic").email("diary-hold@example.invalid").role("ROLE_USER").enabled(true).build());
        var game = games.saveAndFlush(GameEntity.builder().gameId("diary-hold")
                .gameDate(LocalDate.of(2026, 1, 1)).build());
        var diary = diaries.saveAndFlush(BegaDiary.builder().user(user).game(game).diaryDate(LocalDate.of(2026, 1, 1))
                .team("synthetic").stadium("synthetic").mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.ATTENDED).photoUrls(new ArrayList<>()).build());
        String path = "diary/" + user.getId() + "/" + diary.getId() + "/shared.webp";
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var row = diaries.findById(diary.getId()).orElseThrow();
            row.getPhotoUrls().add(path);
            diaries.saveAndFlush(row);
            seatViewPhotos.saveAndFlush(com.example.BegaDiary.Entity.SeatViewPhoto.builder().diary(row)
                    .userId(user.getId()).storagePath(path)
                    .sourceType(com.example.BegaDiary.Entity.SeatViewPhoto.SourceType.DIARY_UPLOAD).build());
        });
        var config = org.mockito.Mockito.mock(com.example.cheerboard.storage.config.StorageConfig.class);
        var storage = org.mockito.Mockito.mock(com.example.cheerboard.storage.strategy.StorageStrategy.class);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        var realImages = new ImageService(null, null, storage, null, config, null, null, null, null, null, null,
                null, new com.example.media.service.MediaObjectKeyGuard(mediaLinks), null, transactionManager,
                assets, links, null, null);
        org.mockito.Mockito.doAnswer(invocation -> {
            realImages.requireDeletableDiaryImages(List.of(path));
            return null;
        }).when(images).requireDeletableDiaryImages(List.of(path));
        try {
            assertThatThrownBy(() -> diariesService.delete(diary.getId(), user.getId()))
                    .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
            assertThat(diaries.existsById(diary.getId())).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bega_diary_photo_urls WHERE bega_diary_id = ? AND photo_urls = ?",
                    Long.class, diary.getId(), path)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seat_view_photo WHERE diary_id = ? AND storage_path = ?",
                    Long.class, diary.getId(), path)).isEqualTo(1L);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never())
                    .delete(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        } finally {
            seatViewPhotos.deleteAll();
            diaries.deleteById(diary.getId());
            games.deleteById(game.getId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void conflictingManagedLinkRollsBackDiaryPhotoUpdate() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("diaryrollback")
                .name("Synthetic").email("diary-rollback@example.invalid").role("ROLE_USER").enabled(true).build());
        var game = games.saveAndFlush(GameEntity.builder().gameId("diary-rollback")
                .gameDate(LocalDate.of(2026, 1, 1)).stadium("synthetic").build());
        var diary = diaries.saveAndFlush(BegaDiary.builder().user(user).game(game).diaryDate(LocalDate.of(2026, 1, 1))
                .team("synthetic").stadium("synthetic").mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.ATTENDED).photoUrls(new ArrayList<>()).build());
        String key = "media/diary/" + user.getId() + "/rollback.webp";
        var asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(user.getId()).domain(MediaDomain.DIARY)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        var request = new com.example.BegaDiary.Entity.DiaryRequestDto();
        request.setEmojiName(BegaDiary.DiaryEmoji.HAPPY.getKoreanName());
        request.setWinningName(BegaDiary.DiaryWinning.WIN.name());
        request.setPhotos(List.of(key));
        when(images.normalizeDiaryStoragePathsForWrite(List.of(key), user.getId(), diary.getId(), true))
                .thenReturn(List.of(key));
        try {
            mediaLinks.syncDiaryLinks(diary.getId() + 1000, user.getId(), List.of(key));
            assertThatThrownBy(() -> diariesService.update(diary.getId(), user.getId(), request))
                    .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            assertThat(jdbc.queryForObject("select count(*) from bega_diary_photo_urls where bega_diary_id = ?",
                    Long.class, diary.getId())).isZero();
            assertThat(links.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(diary.getId() + 1000);
        } finally {
            links.deleteAll();
            assets.deleteById(asset.getId());
            diaries.deleteById(diary.getId());
            games.deleteById(game.getId());
            users.deleteById(user.getId());
        }
    }
}
