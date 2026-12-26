package com.example.teamRecommendationTest;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class TeamRecommendationFavoriteRequestDto {

    @NotBlank(message = "추천 팀 코드는 필수입니다.")
    @Size(max = 60, message = "추천 팀 코드는 60자를 초과할 수 없습니다.")
    private String teamCode;

    @Min(value = 0, message = "추천 점수는 0 이상이어야 합니다.")
    @Max(value = 1000, message = "추천 점수가 허용 범위를 초과했습니다.")
    private Integer matchScore;
}
