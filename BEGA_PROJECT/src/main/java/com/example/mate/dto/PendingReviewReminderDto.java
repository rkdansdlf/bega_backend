package com.example.mate.dto;

import java.time.LocalDate;
import java.util.List;

public record PendingReviewReminderDto(
        int totalPendingCount,
        List<PendingReviewItem> items
) {
    public record PendingReviewItem(
            Long partyId,
            String stadium,
            LocalDate gameDate,
            String homeTeam,
            String awayTeam,
            String section,
            String revieweeHandle,
            String revieweeName,
            String revieweeRole,
            String myRole
    ) {}
}
