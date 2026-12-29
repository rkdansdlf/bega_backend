package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.UserNotFoundException;
import com.example.mate.dto.HostTrustSummaryDto;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyReview;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class HostTrustSummaryService {

    private static final List<Party.PartyStatus> COMPLETED_STATUSES = List.of(Party.PartyStatus.COMPLETED);
    private static final int MAX_HIGHLIGHTS = 2;

    private final UserRepository userRepository;
    private final PartyReviewRepository partyReviewRepository;
    private final PartyRepository partyRepository;

    @Transactional(readOnly = true)
    public HostTrustSummaryDto getHostTrustSummary(String rawHandle) {
        if (rawHandle == null || rawHandle.isBlank()) {
            throw new UserNotFoundException("handle", "");
        }

        UserEntity host = resolveHostByHandle(rawHandle.trim())
                .orElseThrow(() -> new UserNotFoundException("handle", rawHandle));

        if (!host.isEnabled() || host.isPendingDeletion()) {
            throw new UserNotFoundException("handle", rawHandle);
        }

        Long hostId = host.getId();
        List<PartyReview> reviews = partyReviewRepository.findByRevieweeId(hostId);
        List<PartyReview> safeReviews = reviews != null ? reviews : List.of();

        int totalReviewCount = safeReviews.size();
        double averageRating = 0.0;
        int positiveReviewRate = 0;
        if (totalReviewCount > 0) {
            int ratingSum = 0;
            int positiveCount = 0;
            for (PartyReview review : safeReviews) {
                int rating = review.getRating() != null ? review.getRating() : 0;
                ratingSum += rating;
                if (rating >= 4) {
                    positiveCount++;
                }
            }
            averageRating = Math.round(((double) ratingSum / totalReviewCount) * 10.0) / 10.0;
            positiveReviewRate = (int) Math.round((positiveCount * 100.0) / totalReviewCount);
        }

        long completedHostPartyCount = Math.max(
                0L,
                partyRepository.countByHostIdAndStatusIn(hostId, COMPLETED_STATUSES));

        List<HostTrustSummaryDto.RecentReviewHighlight> recentHighlights = safeReviews.stream()
                .filter(review -> review.getComment() != null && !review.getComment().isBlank())
                .sorted(Comparator.comparing(
                        PartyReview::getCreatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(MAX_HIGHLIGHTS)
                .map(review -> HostTrustSummaryDto.RecentReviewHighlight.builder()
                        .rating(review.getRating())
                        .comment(review.getComment().trim())
                        .createdAt(review.getCreatedAt())
                        .build())
                .toList();

        String trustBadge = resolveTrustBadge(totalReviewCount, averageRating, completedHostPartyCount);

        return HostTrustSummaryDto.builder()
                .hostHandle(host.getHandle())
                .hostName(host.getName())
                .completedHostPartyCount(completedHostPartyCount)
                .totalReviewCount(totalReviewCount)
                .averageRating(averageRating)
                .positiveReviewRate(positiveReviewRate)
                .trustBadge(trustBadge)
                .recentHighlights(recentHighlights)
                .build();
    }

    private Optional<UserEntity> resolveHostByHandle(String trimmedHandle) {
        String withAt = trimmedHandle.startsWith("@") ? trimmedHandle : "@" + trimmedHandle;
        Optional<UserEntity> found = userRepository.findByHandle(withAt);
        if (found.isPresent()) {
            return found;
        }
        String withoutAt = trimmedHandle.startsWith("@") ? trimmedHandle.substring(1) : trimmedHandle;
        return userRepository.findByHandle(withoutAt);
    }

    private String resolveTrustBadge(
            int totalReviewCount,
            double averageRating,
            long completedHostPartyCount) {
        if (totalReviewCount >= 5 && averageRating >= 4.5 && completedHostPartyCount >= 3) {
            return "베테랑 호스트";
        }
        if (totalReviewCount >= 2 && averageRating >= 4.0) {
            return "신뢰 호스트";
        }
        return "신규 호스트";
    }
}
