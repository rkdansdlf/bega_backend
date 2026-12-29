package com.example.mate.dto;

import java.time.Instant;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HostTrustSummaryDto {

    private String hostHandle;
    private String hostName;
    private long completedHostPartyCount;
    private int totalReviewCount;
    private double averageRating;
    private int positiveReviewRate;
    private String trustBadge;
    private List<RecentReviewHighlight> recentHighlights;

    @Getter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecentReviewHighlight {
        private Integer rating;
        private String comment;
        private Instant createdAt;
    }
}
