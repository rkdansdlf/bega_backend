package com.example.cheerboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import com.example.profile.storage.service.ProfileImageService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CheerFeedFallbackMapperTest {

    private final ProfileImageService profileImageService = mock(ProfileImageService.class);
    private final CheerFeedFallbackMapper mapper =
            new CheerFeedFallbackMapper(profileImageService, mock(PermissionValidator.class));

    @Test
    void collectsAuthorsOfPostsAndRepostOriginalsOnce() {
        UserEntity writer = UserEntity.builder().id(1L).name("writer").build();
        UserEntity original = UserEntity.builder().id(2L).name("original").build();
        CheerPost originalPost = CheerPost.builder().id(10L).author(original).postType(PostType.NORMAL).build();
        CheerPost repost = CheerPost.builder()
                .id(11L)
                .author(writer)
                .postType(PostType.NORMAL)
                .repostType(CheerPost.RepostType.QUOTE)
                .repostOf(originalPost)
                .build();

        assertThat(mapper.feedProfileAuthors(List.of(repost, originalPost))).containsExactly(writer, original);
    }

    @Test
    void usesPreloadedProfileImageAndHandleWhenNameIsBlank() {
        UserEntity author = UserEntity.builder().id(3L).name(" ").handle("@slugger").build();
        CheerPost post = CheerPost.builder().id(12L).author(author).content("c").postType(PostType.NORMAL).build();

        var result = mapper.lightweightSummary(post, Map.of(3L, "https://cdn.example/a.webp"), Map.of());

        assertThat(result.authorNickname()).isEqualTo("@slugger");
        assertThat(result.authorProfileImage()).isEqualTo("https://cdn.example/a.webp");
    }

    @Test
    void failedProfileImageResolutionCarriesRawUrlFallback() {
        UserEntity author = UserEntity.builder().id(4L).profileImageUrl("https://cdn.example/raw.webp").build();
        when(profileImageService.getProfileImageUrlForCheerFeed(4L, "https://cdn.example/raw.webp", null))
                .thenThrow(new IllegalStateException("storage down"));

        assertThatThrownBy(() -> mapper.resolveProfileImageUrls(List.of(author)))
                .isInstanceOf(CheerFeedEnrichmentBulkhead.FeedEnrichmentDegradedException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }
}
