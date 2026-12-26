package com.example.kbo.service;

import com.example.kbo.dto.OffseasonTeamSummaryDto;
import com.example.kbo.dto.OffseasonTeamSummaryDto.MovementHighlight;
import com.example.kbo.entity.PlayerMovement;
import com.example.kbo.repository.PlayerMovementRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OffseasonTeamSummaryService {

    private static final int MAX_HIGHLIGHTS = 4;

    private final PlayerMovementRepository playerMovementRepository;

    public OffseasonTeamSummaryDto getTeamSummary(String rawTeamCode) {
        if (rawTeamCode == null || rawTeamCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "team 파라미터가 필요합니다.");
        }
        String normalizedTeam = TeamCodeNormalizer.normalize(rawTeamCode.trim());
        List<PlayerMovement> allMovements = playerMovementRepository.findAllByOrderByMovementDateDesc();

        List<PlayerMovement> matched = allMovements.stream()
                .filter(movement -> matchesTeam(movement, normalizedTeam))
                .toList();

        int faCount = 0;
        int tradeCount = 0;
        int foreignCount = 0;
        int otherCount = 0;

        for (PlayerMovement movement : matched) {
            String section = movement.getSection() == null
                    ? ""
                    : movement.getSection().trim().toUpperCase(Locale.ROOT);
            if (section.contains("FA")) {
                faCount++;
            } else if (section.contains("트레이드") || section.contains("TRADE")) {
                tradeCount++;
            } else if (section.contains("외국인") || section.contains("FOREIGN")) {
                foreignCount++;
            } else {
                otherCount++;
            }
        }

        LocalDate latestDate = matched.isEmpty() ? null : matched.get(0).getMovementDate();
        List<MovementHighlight> highlights = matched.stream()
                .limit(MAX_HIGHLIGHTS)
                .map(this::toHighlight)
                .toList();

        return new OffseasonTeamSummaryDto(
                normalizedTeam,
                matched.size(),
                faCount,
                tradeCount,
                foreignCount,
                otherCount,
                latestDate,
                highlights);
    }

    private boolean matchesTeam(PlayerMovement movement, String normalizedTeam) {
        if (movement == null) {
            return false;
        }
        String primary = movement.getTeamCode() != null && !movement.getTeamCode().isBlank()
                ? TeamCodeNormalizer.normalize(movement.getTeamCode().trim())
                : "";
        if (normalizedTeam.equalsIgnoreCase(primary)) {
            return true;
        }
        String counterparty = movement.getCounterpartyTeam() != null && !movement.getCounterpartyTeam().isBlank()
                ? TeamCodeNormalizer.normalize(movement.getCounterpartyTeam().trim())
                : "";
        return normalizedTeam.equalsIgnoreCase(counterparty);
    }

    private MovementHighlight toHighlight(PlayerMovement movement) {
        return new MovementHighlight(
                movement.getId(),
                movement.getMovementDate(),
                movement.getSection(),
                movement.getPlayerName(),
                movement.getSummary(),
                movement.getContractValue(),
                movement.getCounterpartyTeam());
    }
}
