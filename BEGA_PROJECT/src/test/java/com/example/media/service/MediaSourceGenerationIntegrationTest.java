package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.BegaDiary.Entity.SeatViewPhoto;
import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.storage.entity.PostImage;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
class MediaSourceGenerationIntegrationTest {
    @Autowired UserRepository users;
    @Autowired TeamRepository teams;
    @Autowired CheerPostRepo posts;
    @Autowired PostImageRepository images;
    @Autowired SeatViewPhotoRepository photos;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;

    @Test
    void newSourcesRetainDistinctGenerationsAndHistoricalNullRemainsUnknown() {
        var user = users.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID()).handle("genprobe")
                .name("Synthetic").email("generation@example.invalid").role("ROLE_USER").enabled(true).build());
        var team = teams.saveAndFlush(TeamEntity.builder().teamId("ZG").teamName("Synthetic")
                .teamShortName("ZG").city("Synthetic").build());
        var post = posts.saveAndFlush(CheerPost.builder().author(user).team(team).content("synthetic").build());
        var image = images.saveAndFlush(PostImage.builder().post(post).storagePath("shared.webp")
                .mimeType("image/webp").bytes(3L).build());
        var photo = photos.saveAndFlush(SeatViewPhoto.builder().userId(user.getId()).storagePath("shared.webp")
                .sourceType(SeatViewPhoto.SourceType.DIARY_UPLOAD).build());
        String imageGeneration = image.getSourceGeneration();
        String photoGeneration = photo.getSourceGeneration();
        assertThat(UUID.fromString(imageGeneration)).isNotNull();
        assertThat(UUID.fromString(photoGeneration)).isNotNull();
        assertThat(photoGeneration).isNotEqualTo(imageGeneration);

        entityManager.clear();
        assertThat(images.findById(image.getId()).orElseThrow().getSourceGeneration()).isEqualTo(imageGeneration);
        var reloadedPhoto = photos.findById(photo.getId()).orElseThrow();
        reloadedPhoto.updateUserSelection(true);
        photos.flush();
        entityManager.clear();
        assertThat(photos.findById(photo.getId()).orElseThrow().getSourceGeneration()).isEqualTo(photoGeneration);

        jdbc.update("UPDATE post_images SET source_generation = NULL WHERE id = ?", image.getId());
        jdbc.update("UPDATE seat_view_photo SET source_generation = NULL WHERE id = ?", photo.getId());
        entityManager.clear();
        assertThat(images.findById(image.getId()).orElseThrow().getSourceGeneration()).isNull();
        var legacyPhoto = photos.findById(photo.getId()).orElseThrow();
        legacyPhoto.updateUserSelection(false);
        photos.flush();
        entityManager.clear();
        assertThat(photos.findById(photo.getId()).orElseThrow().getSourceGeneration()).isNull();
    }
}
