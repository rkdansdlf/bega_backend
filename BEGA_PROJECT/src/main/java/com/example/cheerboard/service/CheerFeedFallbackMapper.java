package com.example.cheerboard.service;

import com.example.auth.entity.UserEntity;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.dto.EmbeddedPostDto;
import com.example.cheerboard.dto.LinkedContentRes;
import com.example.cheerboard.dto.PostLightweightSummaryRes;
import com.example.cheerboard.dto.PostSummaryRes;
import com.example.kbo.entity.TeamEntity;
import com.example.profile.storage.service.ProfileImageService;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 피드용 프로필 이미지 해석과, 상세 보강에 실패했을 때 쓰는 최소 DTO 매핑을 담당한다.
 */
@Slf4j
final class CheerFeedFallbackMapper {

    private final ProfileImageService profileImageService;
    private final PermissionValidator permissionValidator;

    CheerFeedFallbackMapper(ProfileImageService profileImageService, PermissionValidator permissionValidator) {
        this.profileImageService = profileImageService;
        this.permissionValidator = permissionValidator;
    }

    PostLightweightSummaryRes lightweightSummary(
            CheerPost post,
            Map<Long, String> feedProfileImageUrls,
            Map<Long, LinkedContentRes> linkedContentByPostId) {
        return PostLightweightSummaryRes.of(
                post.getId(),
                post.getContent(),
                null,
                post.getLikeCount(),
                post.getCommentCount(),
                post.getCreatedAt(),
                resolveDisplayName(post.getAuthor()),
                resolveAuthorProfileImageUrl(post.getAuthor(), feedProfileImageUrls),
                post.getPostType().name(),
                linkedContentByPostId.get(post.getId()));
    }

    PostSummaryRes summary(
            CheerPost post,
            UserEntity me,
            boolean likedByMe,
            boolean bookmarkedByMe,
            boolean repostedByMe,
            int bookmarkCount,
            Map<Long, String> feedProfileImageUrls,
            Map<Long, LinkedContentRes> linkedContentByPostId) {
        boolean isOwner = me != null && permissionValidator.isOwnerOrAdmin(me, post.getAuthor());
        CheerPost original = post.isRepost() ? post.getRepostOf() : null;
        EmbeddedPostDto originalPost = original != null
                ? buildFallbackEmbeddedPost(original, feedProfileImageUrls, linkedContentByPostId)
                : null;
        return new PostSummaryRes(
                post.getId(),
                post.getTeamId(),
                resolveTeamName(post.getTeam()),
                resolveTeamShortName(post.getTeam()),
                resolveTeamColor(post.getTeam()),
                post.getContent(),
                resolveDisplayName(post.getAuthor()),
                resolveAuthorHandle(post.getAuthor()),
                resolveAuthorProfileImageUrl(post.getAuthor(), feedProfileImageUrls),
                resolveAuthorTeamId(post.getAuthor()),
                post.getCreatedAt(),
                post.getCommentCount(),
                post.getLikeCount(),
                bookmarkCount,
                likedByMe,
                safeInt(post.getViews()),
                false,
                bookmarkedByMe,
                isOwner,
                post.getRepostCount(),
                repostedByMe,
                resolvePostTypeName(post),
                Collections.emptyList(),
                original != null ? original.getId() : null,
                post.getRepostType() != null ? post.getRepostType().name() : null,
                originalPost,
                post.isRepost() && original == null,
                null,
                null,
                linkedContentByPostId.get(post.getId()));
    }

    private EmbeddedPostDto buildFallbackEmbeddedPost(
            CheerPost original,
            Map<Long, String> feedProfileImageUrls,
            Map<Long, LinkedContentRes> linkedContentByPostId) {
        return EmbeddedPostDto.of(
                original.getId(),
                original.getTeamId(),
                resolveTeamColor(original.getTeam()),
                original.getContent(),
                resolveDisplayName(original.getAuthor()),
                resolveAuthorHandle(original.getAuthor()),
                resolveAuthorProfileImageUrl(original.getAuthor(), feedProfileImageUrls),
                original.getCreatedAt(),
                Collections.emptyList(),
                original.getLikeCount(),
                original.getCommentCount(),
                original.getRepostCount(),
                resolvePostTypeName(original),
                linkedContentByPostId.get(original.getId()));
    }

    private int safeInt(Integer value) {
        return value == null ? 0 : value;
    }

    private String resolveTeamName(TeamEntity team) {
        return team != null ? team.getTeamName() : null;
    }

    private String resolveTeamShortName(TeamEntity team) {
        return team != null ? team.getTeamShortName() : null;
    }

    private String resolveTeamColor(TeamEntity team) {
        return team != null ? team.getColor() : null;
    }

    private String resolveDisplayName(UserEntity author) {
        if (author == null) {
            return "사용자";
        }
        if (author.getName() != null && !author.getName().isBlank()) {
            return author.getName();
        }
        if (author.getHandle() != null && !author.getHandle().isBlank()) {
            return author.getHandle();
        }
        return "사용자";
    }

    private String resolveAuthorProfileImageUrl(UserEntity author) {
        if (author == null) {
            return null;
        }
        try {
            return resolveAuthorProfileImageUrlOrThrow(author);
        } catch (Exception e) {
            log.warn("Cheer feed profile image URL 정규화 실패: userId={}, error={}", author.getId(), e.getMessage());
        }
        return rawProfileImageFallback(author.getProfileImageUrl());
    }

    private String resolveAuthorProfileImageUrlOrThrow(UserEntity author) {
        String rawValue = author.getProfileImageUrl();
        String resolved = profileImageService.getProfileImageUrlForCheerFeed(
                author.getId(),
                rawValue,
                author.getProfileFeedImageUrl());
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        return rawProfileImageFallback(rawValue);
    }

    private String rawProfileImageFallback(String rawValue) {
        if (rawValue != null && !rawValue.isBlank()) {
            if (rawValue.startsWith("http://") || rawValue.startsWith("https://") || rawValue.startsWith("/")) {
                return rawValue;
            }
        }
        return null;
    }

    private String resolveAuthorProfileImageUrl(UserEntity author, Map<Long, String> preloadedUrls) {
        if (author == null) {
            return null;
        }
        if (preloadedUrls != null && preloadedUrls.containsKey(author.getId())) {
            return preloadedUrls.get(author.getId());
        }
        return resolveAuthorProfileImageUrl(author);
    }

    List<UserEntity> feedProfileAuthors(List<CheerPost> posts) {
        if (posts == null || posts.isEmpty()) {
            return Collections.emptyList();
        }
        java.util.LinkedHashMap<Long, UserEntity> authorsById = new java.util.LinkedHashMap<>();
        for (CheerPost post : posts) {
            if (post == null) {
                continue;
            }
            addAuthorById(authorsById, post.getAuthor());
            if (post.isRepost() && post.getRepostOf() != null) {
                addAuthorById(authorsById, post.getRepostOf().getAuthor());
            }
        }
        return List.copyOf(authorsById.values());
    }

    private void addAuthorById(Map<Long, UserEntity> authorsById, UserEntity author) {
        if (author == null || author.getId() == null) {
            return;
        }
        authorsById.putIfAbsent(author.getId(), author);
    }

    Map<Long, String> resolveProfileImageUrls(List<UserEntity> authors) {
        if (authors == null || authors.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, String> urlsByAuthorId = new java.util.HashMap<>();
        Throwable firstFailure = null;
        for (UserEntity author : authors) {
            if (author == null || author.getId() == null) {
                continue;
            }
            try {
                urlsByAuthorId.put(author.getId(), resolveAuthorProfileImageUrlOrThrow(author));
            } catch (Exception exception) {
                log.warn(
                        "Cheer feed profile image URL 정규화 실패: userId={}, error={}",
                        author.getId(),
                        exception.getMessage());
                urlsByAuthorId.put(author.getId(), rawProfileImageFallback(author.getProfileImageUrl()));
                if (firstFailure == null) {
                    firstFailure = exception;
                }
            }
        }
        if (firstFailure != null) {
            throw new CheerFeedEnrichmentBulkhead.FeedEnrichmentDegradedException(urlsByAuthorId, firstFailure);
        }
        return urlsByAuthorId;
    }

    private String resolveAuthorHandle(UserEntity author) {
        if (author == null) {
            return null;
        }
        String handle = author.getHandle();
        return handle == null || handle.isBlank() ? null : handle;
    }

    private String resolveAuthorTeamId(UserEntity author) {
        if (author == null) {
            return null;
        }
        return author.getFavoriteTeamId();
    }

    private String resolvePostTypeName(CheerPost post) {
        if (post == null || post.getPostType() == null) {
            return PostType.NORMAL.name();
        }
        return post.getPostType().name();
    }
}
