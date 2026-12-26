package com.example.kbo.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * 구단별 오프시즌 이적시장 하이라이트 요약 DTO.
 */
public record OffseasonTeamSummaryDto(
        String teamCode,
        int totalMovements,
        int faCount,
        int tradeCount,
        int foreignCount,
        int otherCount,
        LocalDate latestMovementDate,
        List<MovementHighlight> recentHighlights) {

    public record MovementHighlight(
            Long id,
            LocalDate movementDate,
            String section,
            String playerName,
            String summary,
            String contractValue,
            String counterpartyTeam) {
    }
}
