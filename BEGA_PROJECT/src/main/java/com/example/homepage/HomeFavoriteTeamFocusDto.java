package com.example.homepage;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HomeFavoriteTeamFocusDto {

    private String teamId;
    private String teamName;
    private String teamColor;
    private boolean hasGameToday;
    private String focusType;
    private String focusDate;
    private boolean homeGame;
    private String opponentTeamId;
    private String opponentTeamName;
    private HomePageGameDto game;
    private String headline;
}
