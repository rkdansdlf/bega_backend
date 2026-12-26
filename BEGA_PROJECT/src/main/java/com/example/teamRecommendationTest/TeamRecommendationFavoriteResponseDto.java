package com.example.teamRecommendationTest;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TeamRecommendationFavoriteResponseDto {

    private String teamId;
    private String teamName;
    private String teamShortName;
    private String color;
    private String stadiumName;
    private String previousTeamId;
    private boolean changed;
    private String shareHeadline;
    private String shareSummary;
}
