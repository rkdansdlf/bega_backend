package com.example.cheerboard.integration;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.dto.CreatePostReq;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.UpdatePostReq;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.service.CheerPostCreationOutcome;
import com.example.cheerboard.service.CheerPostService;
import com.example.common.exception.RepostNotAllowedException;
import com.example.common.ratelimit.RateLimitService;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.TeamRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.UUID;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
                "spring.profiles.active=test",
                "spring.datasource.url=jdbc:h2:mem:cheer_edge;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=30000",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.flyway.enabled=false",
                "spring.jpa.open-in-view=false",
                "storage.type=oci",
                "oci.s3.endpoint=http://localhost:4566",
                "oci.s3.access-key=test-access-key",
                "oci.s3.secret-key=test-secret-key",
                "oci.s3.bucket=test-bucket",
                "oci.s3.region=ap-seoul-1"
})
@Transactional
class CheerEdgeCaseIntegrationTest {

        @Autowired
        private CheerPostService postService;

        @Autowired
        private com.example.cheerboard.service.CheerService cheerService;

        @Autowired
        private CheerPostRepo postRepo;

        @Autowired
        private UserRepository userRepo;

        @Autowired
        private TeamRepository teamRepo;

        @Autowired
        private BegaDiaryRepository diaryRepository;

        @Autowired
        private GameRepository gameRepository;

        @Autowired
        private ObjectMapper objectMapper;

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private EntityManager entityManager;

        @MockitoBean
        private RateLimitService rateLimitService;

        private UserEntity author1;
        private UserEntity author2;
        private TeamEntity team;

        @BeforeEach
        void setUp() {
                if (!teamRepo.existsById("LG")) {
                        team = TeamEntity.builder().teamId("LG").teamName("LG Twins").teamShortName("LG").city("Seoul")
                                        .build();
                        teamRepo.save(team);
                } else {
                        team = teamRepo.findById("LG").orElseThrow();
                }

                author1 = createUser("Author1", "a1", "author1@test.com");
                author2 = createUser("Author2", "a2", "author2@test.com");
        }

        private UserEntity createUser(String name, String handlePrefix, String email) {
                String setupSuffix = UUID.randomUUID().toString().substring(0, 8);
                UserEntity u = UserEntity.builder()
                                .email(email)
                                .name(name)
                                .handle(handlePrefix + setupSuffix)
                                .uniqueId(UUID.randomUUID())
                                .provider("LOCAL")
                                .role("ROLE_USER")
                                .favoriteTeam(team)
                                .build();
                return userRepo.save(u);
        }

        private void authenticate(UserEntity user) {
                SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(user.getId(), null, List.of()));
        }

        @Test
        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
        @DisplayName("Repost Cycle: Manually crafting a circular repost graph should be rejected over resolveRepostRootPost")
        void testRepostCycleDetection() {
                // Given: Create a root post by Author1
                authenticate(author1);
                CheerPost post1 = CheerPost.builder()
                                .author(author1)
                                .team(team)
                                .content("Root Content 1")
                                .postType(PostType.NORMAL)
                                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                                .build();
                CheerPost savedPost1 = postRepo.saveAndFlush(post1);

                // Create another root post by Author2
                authenticate(author2);
                CheerPost post2 = CheerPost.builder()
                                .author(author2)
                                .team(team)
                                .content("Root Content 2")
                                .postType(PostType.NORMAL)
                                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                                .build();
                CheerPost savedPost2 = postRepo.saveAndFlush(post2);

                // Now, manually manipulate the DB to create a cycle: post1 -> post2 -> post1
                savedPost1.setRepostOf(savedPost2);
                savedPost1.setRepostType(CheerPost.RepostType.QUOTE);
                postRepo.saveAndFlush(savedPost1);

                savedPost2.setRepostOf(savedPost1);
                savedPost2.setRepostType(CheerPost.RepostType.QUOTE);
                postRepo.saveAndFlush(savedPost2);

                // When/Then: Attempting to resolve the root of post2 should now throw a cycle
                // exception
                // Note: Creating a simple repost forces target resolution
                authenticate(author2);
                assertThatThrownBy(() -> postService.toggleRepost(savedPost2.getId(), author2))
                                .isInstanceOf(RepostNotAllowedException.class)
                                .hasMessageContaining("리포스트 대상이 비정상적으로 설정되어 있습니다.");
        }

        @Test
        @DisplayName("AI Moderation: Create Post should block profanity/inappropriate content")
        void testAIModerationBlocksInappropriatePost() {
                authenticate(author1);
                CreatePostReq req = new CreatePostReq("LG", "개새끼야 똑바로 해라", null, "NORMAL");

                assertThatThrownBy(() -> cheerService.createPost(req))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("부적절한 내용이 포함되어 게시글을 작성할 수 없습니다.");
        }

        @Test
        @DisplayName("AI Moderation: Quote Repost should block profanity/inappropriate content")
        void testAIModerationBlocksInappropriateQuoteRepost() {
                authenticate(author1);
                CheerPost rootPost = CheerPost.builder()
                                .author(author1)
                                .team(team)
                                .content("Good Post")
                                .postType(PostType.NORMAL)
                                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                                .build();
                CheerPost savedRootPost = postRepo.saveAndFlush(rootPost);

                authenticate(author2);
                QuoteRepostReq quoteReq = new QuoteRepostReq("이런 씨발");

                assertThatThrownBy(() -> cheerService.createQuoteRepost(savedRootPost.getId(), quoteReq))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("부적절한 내용이 포함되어 리포스트를 작성할 수 없습니다.");
        }

        @Test
        @DisplayName("Soft-deleting a linked post permits the same source to be shared again")
        void softDelete_allowsLinkedSourceReshare() {
                BegaDiary diary = persistEligibleDiary(author1);
                CreatePostReq req = new CreatePostReq(
                                "LG", "첫 직관 인증", List.of(), "CHECKIN", null,
                                null, null, null, null, null, null, null, diary.getId(), null);

                CheerPostCreationOutcome first = postService.createPost(req, author1, com.example.common.service.AIModerationService.ModerationResult.allow());
                first.post().setDeleted(true);
                postRepo.saveAndFlush(first.post());

                CheerPostCreationOutcome reshared = postService.createPost(req, author1, com.example.common.service.AIModerationService.ModerationResult.allow());

                assertThat(first.created()).isTrue();
                assertThat(reshared.created()).isTrue();
                assertThat(reshared.post().getId()).isNotEqualTo(first.post().getId());
                assertThat(postRepo.findFirstByDiaryIdAndDeletedFalse(diary.getId()))
                                .get().extracting(CheerPost::getId).isEqualTo(reshared.post().getId());
        }

        @Test
        @DisplayName("Raw forged linked fields in update JSON cannot mutate persisted source identity")
        void rawForgedUpdate_keepsLinkedTypeAndSourceImmutable() throws Exception {
                CheerPost linked = postRepo.saveAndFlush(CheerPost.builder()
                                .author(author1)
                                .team(team)
                                .content("원문")
                                .postType(PostType.CHECKIN)
                                .diaryId(7001L)
                                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                                .build());
                String rawJson = """
                                {
                                  "content": "수정된 본문",
                                  "postType": "RECRUITMENT",
                                  "diaryId": 9001,
                                  "partyId": 9002
                                }
                                """;
                UpdatePostReq update = objectMapper.readValue(rawJson, UpdatePostReq.class);

                CheerPost response = postService.updatePostEntity(linked.getId(), update, author1, com.example.common.service.AIModerationService.ModerationResult.allow());
                postRepo.flush();
                entityManager.clear();
                CheerPost persisted = postRepo.findById(linked.getId()).orElseThrow();

                assertThat(response.getContent()).isEqualTo("수정된 본문");
                assertThat(persisted.getPostType()).isEqualTo(PostType.CHECKIN);
                assertThat(persisted.getDiaryId()).isEqualTo(7001L);
                assertThat(persisted.getPartyId()).isNull();
        }

        @Test
        @DisplayName("Raw forged linked attribution cannot add an external source to a trusted linked post")
        void rawForgedLinkedAttribution_isRejected() throws Exception {
                org.mockito.Mockito.when(rateLimitService.isAllowed(
                                org.mockito.ArgumentMatchers.anyString(),
                                org.mockito.ArgumentMatchers.anyInt(),
                                org.mockito.ArgumentMatchers.anyInt(),
                                org.mockito.ArgumentMatchers.anyBoolean()))
                                .thenReturn(true);

                CheerPost linked = postRepo.saveAndFlush(CheerPost.builder()
                                .author(author1)
                                .team(team)
                                .content("원문")
                                .postType(PostType.RECRUITMENT)
                                .partyId(7002L)
                                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                                .build());
                String rawJson = """
                                {
                                  "content": "위조된 출처",
                                  "shareMode": "EXTERNAL_LINK",
                                  "sourceUrl": "https://attacker.invalid/phishing",
                                  "sourceTitle": "신뢰할 수 있는 원본",
                                  "sourceAuthor": "위조 작성자",
                                  "sourceLicense": "위조 라이선스",
                                  "sourceLicenseUrl": "https://attacker.invalid/license",
                                  "sourceChangedNote": "위조 변경사항",
                                  "sourceSnapshotType": "위조 스냅샷"
                                }
                                """;
                authenticate(author1);

                mockMvc.perform(put("/api/cheer/posts/{id}", linked.getId())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawJson))
                                .andExpect(status().isBadRequest());

                postRepo.flush();
                entityManager.clear();
                CheerPost persisted = postRepo.findById(linked.getId()).orElseThrow();

                assertThat(persisted.getContent()).isEqualTo("원문");
                assertThat(persisted.getPostType()).isEqualTo(PostType.RECRUITMENT);
                assertThat(persisted.getPartyId()).isEqualTo(7002L);
                assertThat(persisted.getDiaryId()).isNull();
                assertThat(persisted.getShareMode()).isEqualTo(CheerPost.ShareMode.INTERNAL_REPOST);
                assertThat(persisted.getSourceUrl()).isNull();
                assertThat(persisted.getSourceTitle()).isNull();
                assertThat(persisted.getSourceAuthor()).isNull();
                assertThat(persisted.getSourceLicense()).isNull();
                assertThat(persisted.getSourceLicenseUrl()).isNull();
                assertThat(persisted.getSourceChangedNote()).isNull();
                assertThat(persisted.getSourceSnapshotType()).isNull();
        }

        private BegaDiary persistEligibleDiary(UserEntity owner) {
                String suffix = UUID.randomUUID().toString().substring(0, 8);
                GameEntity game = gameRepository.save(GameEntity.builder()
                                .gameId("T4" + suffix)
                                .gameDate(LocalDate.of(2026, 7, 13))
                                .homeTeam("LG")
                                .awayTeam("KIA")
                                .stadium("잠실")
                                .build());
                return diaryRepository.saveAndFlush(BegaDiary.builder()
                                .diaryDate(game.getGameDate())
                                .game(game)
                                .memo("internal test fixture")
                                .mood(BegaDiary.DiaryEmoji.HAPPY)
                                .type(BegaDiary.DiaryType.ATTENDED)
                                .winning(BegaDiary.DiaryWinning.WIN)
                                .photoUrls(List.of())
                                .user(owner)
                                .team("LG")
                                .stadium("잠실")
                                .ticketVerified(true)
                                .ticketVerifiedAt(LocalDateTime.now())
                                .build());
        }
}
