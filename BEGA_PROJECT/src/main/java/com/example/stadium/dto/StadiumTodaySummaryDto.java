package com.example.stadium.dto;

import com.example.kbo.validation.ManualBaseballDataRequest;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

public record StadiumTodaySummaryDto(
        String stadiumId,
        LocalDate date,
        List<Game> games,
        int recruitingPartyCount,
        List<RecruitingParty> parties,
        ManualBaseballDataRequest manualDataRequest) {

    public record Game(
            String gameId,
            String homeTeam,
            String awayTeam,
            LocalTime startTime,
            String gameStatus) {
    }

    public record RecruitingParty(
            Long id,
            String homeTeam,
            String awayTeam,
            LocalTime gameTime,
            String section,
            int currentParticipants,
            int maxParticipants) {
    }
}
