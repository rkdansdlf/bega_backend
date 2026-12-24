package com.example.cheerboard.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.service.FollowService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.dto.PostSummaryRes;
import com.example.cheerboard.repo.CheerPostRepo;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

/**
 * 응원 피드 인기글(Hot) 글로벌/하이브리드 랭킹 계산 및 무효 엔트리 정리 전담 서비스
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CheerHotPostService {

    interface HotFeedSupport {
        List<CheerPost> filterVisiblePosts(List<CheerPost> posts, UserEntity me);
        List<PostSummaryRes> mapPostSummaries(List<CheerPost> posts, UserEntity me);
        Set<Long> getExcludedUserIds(UserEntity me);
        Map<Long, Integer> safeGetViewCounts(List<Long> postIds);
    }

    private final CheerPostRepo postRepo;
    private final RedisPostService redisPostService;
    private final PopularFeedScoringService popularFeedScoringService;
    private final FollowService followService;

    Page<PostSummaryRes> getHotPosts(
            Pageable pageable,
            PopularFeedAlgorithm algorithm,
            UserEntity me,
            HotFeedSupport support) {
        return algorithm == PopularFeedAlgorithm.HYBRID
                ? getHybridHotPosts(pageable, me, support)
                : getGlobalHotPosts(pageable, algorithm, me, support);
    }

    private Page<PostSummaryRes> getGlobalHotPosts(Pageable pageable, PopularFeedAlgorithm algorithm, UserEntity me, HotFeedSupport support) {
        long start = pageable.getOffset();
        long end = start + pageable.getPageSize() - 1L;
        long totalElements = redisPostService.getHotListSize(algorithm);

        Set<Long> hotPostIds = redisPostService.getHotPostIds(start, end, algorithm);
        if (hotPostIds.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalElements);
        }

        List<CheerPost> posts = postRepo.findAllByIdWithGraph(hotPostIds);
        Map<Long, CheerPost> postMap = posts.stream()
                .collect(Collectors.toMap(CheerPost::getId, Function.identity()));
        List<CheerPost> orderedPosts = hotPostIds.stream()
                .map(postMap::get)
                .filter(Objects::nonNull)
                .toList();
        List<CheerPost> visibleOrderedPosts = me == null ? support.filterVisiblePosts(orderedPosts, null) : orderedPosts;
        totalElements = pruneExplicitHotEntries(
                algorithm,
                totalElements,
                missingPostIdsFromPosts(orderedPosts, visibleOrderedPosts));

        Map<Long, Integer> viewCountMap = support.safeGetViewCounts(visibleOrderedPosts.stream().map(CheerPost::getId).toList());
        java.time.Instant now = java.time.Instant.now();
        Map<Long, Boolean> eligibilityMap = visibleOrderedPosts.stream()
                .collect(Collectors.toMap(
                        CheerPost::getId,
                        post -> popularFeedScoringService.isHotEligible(
                                post,
                                post.getViews() + viewCountMap.getOrDefault(post.getId(), 0),
                                now)));
        totalElements = pruneInvalidHotEntries(
                algorithm,
                totalElements,
                hotPostIds,
                visibleOrderedPosts,
                eligibilityMap);

        // 차단 필터링
        java.util.Set<Long> excludedIds = support.getExcludedUserIds(me);

        // Redis 순서 유지 정렬
        List<CheerPost> sortedPosts = visibleOrderedPosts.stream()
                .filter(post -> !excludedIds.contains(post.getAuthor().getId()))
                .toList();

        List<CheerPost> eligiblePosts = sortedPosts.stream()
                .filter(post -> eligibilityMap.getOrDefault(post.getId(), false))
                .toList();

        List<PostSummaryRes> content = toHotPostSummary(eligiblePosts, me, support);
        return new PageImpl<>(Objects.requireNonNull(content), pageable, totalElements);
    }

    /**
     * Hybrid hot feed candidate cap.
     * 개인화(team/follow affinity) 점수가 사용자별로 달라 사전 ZADD로 대체할 수 없는 구조이지만,
     * 후보 풀이 너무 크면 EntityGraph 적용된 1000건 가량을 매 호출에 in-memory 스코어링 + DB EAGER 조인으로 처리하게 된다.
     * 일반 사용 시나리오(상위 100~200건 내 노출)를 가정하고 cap을 절반으로 낮춰 worst-case 부하를 완화한다.
     */
    private static final int HYBRID_HOT_FEED_CANDIDATE_CAP = 499;

    private Page<PostSummaryRes> getHybridHotPosts(Pageable pageable, UserEntity me, HotFeedSupport support) {
        long start = pageable.getOffset();
        long end = start + pageable.getPageSize() - 1L;
        if (start > HYBRID_HOT_FEED_CANDIDATE_CAP) {
            return new PageImpl<>(
                    Collections.emptyList(),
                    pageable,
                    redisPostService.getHotListSize(PopularFeedAlgorithm.TIME_DECAY));
        }

        long candidateEnd = Math.min(HYBRID_HOT_FEED_CANDIDATE_CAP, end + 200L);
        Set<Long> candidateIds = redisPostService.getHotPostIds(0, candidateEnd, PopularFeedAlgorithm.TIME_DECAY);
        long totalElements = redisPostService.getHotListSize(PopularFeedAlgorithm.TIME_DECAY);
        if (candidateIds.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalElements);
        }

        List<CheerPost> posts = postRepo.findAllByIdWithGraph(candidateIds);
        Set<Long> excludedIds = support.getExcludedUserIds(me);

        Map<Long, CheerPost> postMap = posts.stream()
                .collect(Collectors.toMap(CheerPost::getId, Function.identity()));
        List<CheerPost> orderedCandidatePosts = candidateIds.stream()
                .map(postMap::get)
                .filter(Objects::nonNull)
                .toList();
        totalElements = pruneExplicitHotEntries(
                PopularFeedAlgorithm.TIME_DECAY,
                totalElements,
                missingPostIdsFromIds(candidateIds, orderedCandidatePosts));
        List<CheerPost> visibleCandidatePosts = me == null ? support.filterVisiblePosts(orderedCandidatePosts, null)
                : orderedCandidatePosts;
        totalElements = pruneExplicitHotEntries(
                PopularFeedAlgorithm.TIME_DECAY,
                totalElements,
                missingPostIdsFromPosts(orderedCandidatePosts, visibleCandidatePosts));
        List<CheerPost> candidatePosts = visibleCandidatePosts.stream()
                .filter(post -> !excludedIds.contains(post.getAuthor().getId()))
                .toList();

        if (candidatePosts.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalElements);
        }

        List<Long> candidatePostIds = visibleCandidatePosts.stream().map(CheerPost::getId).toList();
        Map<Long, Integer> viewCountMap = support.safeGetViewCounts(candidatePostIds);
        Set<Long> followingIds = me != null
                ? new HashSet<>(followService.getFollowingIds(me.getId()))
                : Collections.emptySet();
        java.time.Instant now = java.time.Instant.now();
        Map<Long, Boolean> eligibilityMap = visibleCandidatePosts.stream()
                .collect(Collectors.toMap(
                        CheerPost::getId,
                        post -> popularFeedScoringService.isHotEligible(
                                post,
                                post.getViews() + viewCountMap.getOrDefault(post.getId(), 0),
                                now)));
        totalElements = pruneInvalidHotEntries(
                PopularFeedAlgorithm.TIME_DECAY,
                totalElements,
                candidateIds,
                visibleCandidatePosts,
                eligibilityMap);
        List<CheerPost> eligibleCandidates = candidatePosts.stream()
                .filter(post -> eligibilityMap.getOrDefault(post.getId(), false))
                .toList();

        List<ScoredHotPost> scoredPosts = eligibleCandidates.stream()
                .map(post -> {
                    int combinedViews = post.getViews() + viewCountMap.getOrDefault(post.getId(), 0);
                    double globalScore = popularFeedScoringService.calculateTimeDecayScore(post, combinedViews, now);
                    double normalizedGlobal = popularFeedScoringService.normalizeGlobalHotScore(globalScore);
                    double engagementScore = popularFeedScoringService.calculateEngagementRateScore(post,
                            combinedViews);
                    double normalizedEngagement = popularFeedScoringService
                            .normalizeGlobalHotScore(engagementScore * 100);
                    double teamAffinity = me != null
                            ? popularFeedScoringService.calculateTeamAffinity(me.getFavoriteTeamId(), post.getTeamId())
                            : popularFeedScoringService.calculateTeamAffinity(null, post.getTeamId());
                    double followAffinity = me != null
                            ? popularFeedScoringService.calculateFollowAffinity(followingIds, post.getAuthor().getId())
                            : 0.0;
                    double freshnessBoost = popularFeedScoringService.calculateFreshnessBoost(post.getCreatedAt(), now);
                    double hybridScore = popularFeedScoringService.calculateHybridScore(
                            normalizedGlobal, normalizedEngagement, teamAffinity, followAffinity, freshnessBoost);
                    return new ScoredHotPost(post, hybridScore);
                })
                .sorted(Comparator.comparingDouble(ScoredHotPost::score)
                        .reversed()
                        .thenComparing(scored -> scored.post().getCreatedAt(), Comparator.reverseOrder()))
                .toList();

        if (scoredPosts.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, totalElements);
        }

        int fromIndex = (int) Math.min(start, scoredPosts.size());
        int toIndex = (int) Math.min(end + 1L, scoredPosts.size());
        if (fromIndex >= toIndex) { // Handle case where start is beyond size due to filtering
            return new PageImpl<>(Collections.emptyList(), pageable, totalElements);
        }

        List<CheerPost> pagedPosts = scoredPosts.subList(fromIndex, toIndex).stream()
                .map(ScoredHotPost::post)
                .toList();

        List<PostSummaryRes> content = toHotPostSummary(pagedPosts, me, support);
        return new PageImpl<>(Objects.requireNonNull(content), pageable, totalElements);
    }

    private long pruneInvalidHotEntries(
            PopularFeedAlgorithm algorithm,
            long currentTotalElements,
            Set<Long> requestedIds,
            List<CheerPost> resolvedPosts,
            Map<Long, Boolean> eligibilityMap) {
        LinkedHashSet<Long> invalidIds = new LinkedHashSet<>();
        Set<Long> resolvedIds = resolvedPosts.stream()
                .map(CheerPost::getId)
                .collect(Collectors.toSet());

        requestedIds.stream()
                .filter(id -> !resolvedIds.contains(id))
                .forEach(invalidIds::add);

        resolvedPosts.stream()
                .map(CheerPost::getId)
                .filter(id -> !eligibilityMap.getOrDefault(id, false))
                .forEach(invalidIds::add);

        if (invalidIds.isEmpty()) {
            return currentTotalElements;
        }

        invalidIds.forEach(redisPostService::removeFromHotList);
        return redisPostService.getHotListSize(algorithm);
    }

    private List<Long> missingPostIdsFromPosts(List<CheerPost> requestedPosts, List<CheerPost> resolvedPosts) {
        if (requestedPosts == null || requestedPosts.isEmpty()) {
            return Collections.emptyList();
        }
        return missingPostIdsFromIds(
                requestedPosts.stream().map(CheerPost::getId).toList(),
                resolvedPosts);
    }

    private List<Long> missingPostIdsFromIds(Set<Long> requestedIds, List<CheerPost> resolvedPosts) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return Collections.emptyList();
        }
        return missingPostIdsFromIds(List.copyOf(requestedIds), resolvedPosts);
    }

    private List<Long> missingPostIdsFromIds(List<Long> requestedIds, List<CheerPost> resolvedPosts) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> resolvedIds = resolvedPosts == null ? Collections.emptySet() : resolvedPosts.stream()
                .map(CheerPost::getId)
                .collect(Collectors.toSet());
        return requestedIds.stream()
                .filter(id -> !resolvedIds.contains(id))
                .toList();
    }

    private long pruneExplicitHotEntries(
            PopularFeedAlgorithm algorithm,
            long currentTotalElements,
            List<Long> invalidIds) {
        if (invalidIds == null || invalidIds.isEmpty()) {
            return currentTotalElements;
        }
        invalidIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .forEach(redisPostService::removeFromHotList);
        return redisPostService.getHotListSize(algorithm);
    }

    private List<PostSummaryRes> toHotPostSummary(List<CheerPost> posts, UserEntity me, HotFeedSupport support) {
        if (posts.isEmpty())
            return Collections.emptyList();
        return support.mapPostSummaries(support.filterVisiblePosts(posts, me), me);
    }

    private record ScoredHotPost(CheerPost post, double score) {
    }
}
