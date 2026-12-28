package com.example.profile;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PublicProfileActivitySummaryDto {

    private String handle;
    private String favoriteTeamId;
    private String favoriteTeamName;
    private int cheerPostCount;
    private int diaryCount;
    private long mateHostedCount;
    private long mateJoinedCount;
    private long totalMateCount;
    private String activityTier;
}
