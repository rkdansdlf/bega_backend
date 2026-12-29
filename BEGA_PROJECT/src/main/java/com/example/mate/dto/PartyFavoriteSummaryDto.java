package com.example.mate.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

public record PartyFavoriteSummaryDto(
        int totalFavoriteCount,
        int closingSoonCount,
        int remainingSeatTotal,
        int closingSoonDays,
        boolean closingSoonOnly,
        List<PartyFavoriteItemDto> items
) {
    public record PartyFavoriteItemDto(
            Long partyId,
            String homeTeam,
            String awayTeam,
            String stadium,
            String section,
            LocalDate gameDate,
            LocalTime gameTime,
            String status,
            int currentParticipants,
            int maxParticipants,
            int remainingSeats,
            long daysUntilGame,
            boolean closingSoon,
            Integer ticketPrice,
            LocalDateTime favoritedAt
    ) {
    }
}
