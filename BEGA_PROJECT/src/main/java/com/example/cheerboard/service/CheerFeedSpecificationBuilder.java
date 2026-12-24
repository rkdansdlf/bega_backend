package com.example.cheerboard.service;

import com.example.auth.entity.UserBlock;
import com.example.auth.entity.UserEntity;
import com.example.auth.entity.UserFollow;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import java.util.List;
import java.util.Locale;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

/**
 * 응원 피드 동적 JPA Specification 및 기본 정렬 조건 빌더
 */
final class CheerFeedSpecificationBuilder {

    private CheerFeedSpecificationBuilder() {
    }

    static boolean usesCustomFeedSort(Pageable pageable) {
        return pageable.getSort().isSorted()
                && pageable.getSort().stream().anyMatch(order -> !order.getProperty().equals("createdAt"));
    }

    static Specification<CheerPost> defaultFeedOrder(java.time.Instant cutoffDate) {
        return (root, query, cb) -> {
            if (query != null && !Long.class.equals(query.getResultType()) && !long.class.equals(query.getResultType())) {
                query.orderBy(
                        cb.asc(cb.selectCase()
                                .when(
                                        cb.and(
                                                cb.equal(root.get("postType"), PostType.NOTICE),
                                                cb.greaterThan(root.get("createdAt"), cutoffDate)),
                                        0)
                                .otherwise(1)),
                        cb.desc(root.get("createdAt")));
            }
            return cb.conjunction();
        };
    }

    static Specification<CheerPost> notSimpleRepost() {
        return (root, query, cb) -> cb.or(
                cb.isNull(root.get("repostType")),
                cb.notEqual(root.get("repostType"), CheerPost.RepostType.SIMPLE));
    }

    static Specification<CheerPost> teamMatches(String normalizedTeamId) {
        return (root, query, cb) -> normalizedTeamId == null
                ? cb.conjunction()
                : cb.equal(root.get("team").get("teamId"), normalizedTeamId);
    }

    static Specification<CheerPost> postTypeMatches(PostType postType) {
        return (root, query, cb) -> postType == null
                ? cb.conjunction()
                : cb.equal(root.get("postType"), postType);
    }

    static Specification<CheerPost> contentContains(String queryText) {
        return (root, query, cb) -> {
            if (queryText == null || queryText.isBlank()) {
                return cb.conjunction();
            }
            String escapedQuery = queryText.trim().toLowerCase(Locale.ROOT)
                    .replace("!", "!!")
                    .replace("%", "!%")
                    .replace("_", "!_");
            return cb.like(
                    cb.lower(root.get("content").as(String.class)),
                    "%" + escapedQuery + "%",
                    '!');
        };
    }

    static Specification<CheerPost> authorHandleMatches(String handle) {
        return (root, query, cb) -> cb.equal(root.get("author").get("handle"), handle);
    }

    static Specification<CheerPost> authorIdIn(List<Long> authorIds) {
        return (root, query, cb) -> authorIds == null || authorIds.isEmpty()
                ? cb.disjunction()
                : root.get("author").get("id").in(authorIds);
    }

    static Specification<CheerPost> followedBy(Long followerId) {
        return (root, query, cb) -> {
            var followSubquery = query.subquery(Integer.class);
            var followRoot = followSubquery.from(UserFollow.class);
            followSubquery.select(cb.literal(1));
            followSubquery.where(
                    cb.equal(followRoot.get("id").get("followerId"), followerId),
                    cb.equal(followRoot.get("id").get("followingId"), root.get("author").get("id")));
            return cb.exists(followSubquery);
        };
    }

    static Specification<CheerPost> visibleToViewer(UserEntity me) {
        Long viewerId = me != null ? me.getId() : null;
        return (root, query, cb) -> {
            if (viewerId == null) {
                return cb.equal(root.get("author").get("privateAccount").as(Boolean.class), Boolean.FALSE);
            }

            var authorId = root.get("author").get("id");
            var authorPrivate = root.get("author").get("privateAccount").as(Boolean.class);

            var blockSubquery = query.subquery(Integer.class);
            var blockRoot = blockSubquery.from(UserBlock.class);
            blockSubquery.select(cb.literal(1));
            blockSubquery.where(
                    cb.or(
                            cb.and(
                                    cb.equal(blockRoot.get("id").get("blockerId"), viewerId),
                                    cb.equal(blockRoot.get("id").get("blockedId"), authorId)),
                            cb.and(
                                    cb.equal(blockRoot.get("id").get("blockerId"), authorId),
                                    cb.equal(blockRoot.get("id").get("blockedId"), viewerId))));

            var followSubquery = query.subquery(Integer.class);
            var followRoot = followSubquery.from(UserFollow.class);
            followSubquery.select(cb.literal(1));
            followSubquery.where(
                    cb.equal(followRoot.get("id").get("followerId"), viewerId),
                    cb.equal(followRoot.get("id").get("followingId"), authorId));

            return cb.or(
                    cb.equal(authorId, viewerId),
                    cb.and(
                            cb.not(cb.exists(blockSubquery)),
                            cb.or(
                                    cb.equal(authorPrivate, Boolean.FALSE),
                                    cb.exists(followSubquery))));
        };
    }
}
