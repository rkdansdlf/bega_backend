package com.example.cheerboard.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.example.cheerboard.dto.CreateCommentReq;
import com.example.cheerboard.dto.CreatePostReq;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.UpdatePostReq;
import com.example.cheerboard.repo.CheerCommentRepo;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.service.CheerService;
import com.example.common.ratelimit.RateLimitService;
import com.example.common.service.port.ContentModerationDecision;
import com.example.common.service.port.ContentModerationPort;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:cheer_moderation_tx;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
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
class CheerModerationTransactionBoundaryIntegrationTest {

    @Autowired private CheerService cheerService;
    @Autowired private CheerPostRepo postRepo;
    @Autowired private CheerCommentRepo commentRepo;
    @Autowired private UserRepository userRepo;
    @Autowired private TeamRepository teamRepo;

    @MockitoBean private ContentModerationPort moderationPort;
    @MockitoBean private RateLimitService rateLimitService;
    // opsForValue() returns null, so the duplicate-comment guard falls back to "acquired".
    @MockitoBean private StringRedisTemplate stringRedisTemplate;

    private final List<Boolean> transactionActiveDuringModeration = new ArrayList<>();
    private UserEntity writer;
    private UserEntity reposter;

    @BeforeEach
    void setUp() {
        if (!teamRepo.existsById("LG")) {
            teamRepo.save(TeamEntity.builder()
                    .teamId("LG").teamName("LG Twins").teamShortName("LG").city("Seoul").build());
        }
        writer = newUser();
        reposter = newUser();
        when(moderationPort.moderate(anyString())).thenAnswer(invocation -> {
            transactionActiveDuringModeration.add(TransactionSynchronizationManager.isActualTransactionActive());
            String content = invocation.getArgument(0);
            return content.contains("blocked-by-model")
                    ? Optional.of(new ContentModerationDecision("SPAM", "blocked", "BLOCK", "MODEL", "HIGH"))
                    : Optional.empty();
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void everyCheerWritePathModeratesOutsideADatabaseTransaction() {
        authenticate(writer);
        Long postId = cheerService.createPost(new CreatePostReq("LG", "post", List.of(), "NORMAL"))
                .post().id();
        cheerService.updatePost(postId, new UpdatePostReq("updated post"));
        Long commentId = cheerService.addComment(postId, new CreateCommentReq("comment")).id();
        cheerService.addReply(postId, commentId, new CreateCommentReq("reply"));

        authenticate(reposter);
        cheerService.createQuoteRepost(postId, new QuoteRepostReq("quote"));

        assertThat(transactionActiveDuringModeration).containsExactly(false, false, false, false, false);
        assertThat(postRepo.findById(postId).orElseThrow().getContent()).isEqualTo("updated post");
    }

    @Test
    void blockedContentStillWritesNothing() {
        authenticate(writer);
        Long postId = cheerService.createPost(new CreatePostReq("LG", "post", List.of(), "NORMAL"))
                .post().id();
        long comments = commentRepo.count();
        long posts = postRepo.count();

        assertThatThrownBy(() -> cheerService.addComment(postId, new CreateCommentReq("blocked-by-model")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cheerService.updatePost(postId, new UpdatePostReq("blocked-by-model")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cheerService.createPost(
                new CreatePostReq("LG", "blocked-by-model", List.of(), "NORMAL")))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(commentRepo.count()).isEqualTo(comments);
        assertThat(postRepo.count()).isEqualTo(posts);
        assertThat(postRepo.findById(postId).orElseThrow().getContent()).isEqualTo("post");
    }

    private UserEntity newUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepo.save(UserEntity.builder()
                .email("moderation+" + suffix + "@test.com")
                .name("User" + suffix)
                .handle("m" + suffix)
                .uniqueId(UUID.randomUUID())
                .provider("LOCAL")
                .role("ROLE_USER")
                .favoriteTeam(teamRepo.findById("LG").orElseThrow())
                .build());
    }

    private void authenticate(UserEntity user) {
        // CurrentUser is request-scoped: a new user needs a new request.
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user.getId(), null, List.of()));
    }
}
