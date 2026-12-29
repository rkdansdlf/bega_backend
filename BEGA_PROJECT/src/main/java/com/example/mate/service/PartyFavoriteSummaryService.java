package com.example.mate.service;

import com.example.mate.dto.PartyFavoriteSummaryDto;
import com.example.mate.dto.PartyFavoriteSummaryDto.PartyFavoriteItemDto;
import com.example.mate.entity.Party;
import com.example.mate.entity.Party.PartyStatus;
import com.example.mate.entity.UserPartyFavorite;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.UserPartyFavoriteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 사용자의 찜한 파티 목록과 마감 임박(경기 임박 또는 잔여 1석) 필터 요약을 조회한다.
 */
@Service
@RequiredArgsConstructor
public class PartyFavoriteSummaryService {

    private static final int MIN_CLOSING_SOON_DAYS = 1;
    private static final int MAX_CLOSING_SOON_DAYS = 14;
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 50;

    private final UserPartyFavoriteRepository favoriteRepository;
    private final PartyRepository partyRepository;

    @Transactional(readOnly = true)
    public PartyFavoriteSummaryDto getFavoriteSummary(
            Long userId,
            boolean closingSoonOnly,
            int closingSoonDays,
            int limit
    ) {
        return getFavoriteSummary(userId, closingSoonOnly, closingSoonDays, limit, LocalDate.now());
    }

    @Transactional(readOnly = true)
    public PartyFavoriteSummaryDto getFavoriteSummary(
            Long userId,
            boolean closingSoonOnly,
            int closingSoonDays,
            int limit,
            LocalDate today
    ) {
        int safeDays = Math.max(MIN_CLOSING_SOON_DAYS, Math.min(MAX_CLOSING_SOON_DAYS, closingSoonDays));
        int safeLimit = Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, limit));

        List<UserPartyFavorite> favorites = favoriteRepository.findByUserId(userId);
        if (favorites.isEmpty()) {
            return new PartyFavoriteSummaryDto(0, 0, 0, safeDays, closingSoonOnly, List.of());
        }

        // created_at 은 nullable 컬럼이라 null 값을 허용하지 않는 Collectors.toMap 을 쓰지 않는다.
        Map<Long, LocalDateTime> favoritedAtByPartyId = new HashMap<>();
        favorites.forEach(favorite -> favoritedAtByPartyId.put(favorite.getPartyId(), favorite.getCreatedAt()));

        List<Long> partyIds = favorites.stream()
                .map(UserPartyFavorite::getPartyId)
                .distinct()
                .toList();

        Map<Long, Party> partiesById = partyRepository.findAllById(partyIds).stream()
                .collect(Collectors.toMap(Party::getId, Function.identity()));

        List<PartyFavoriteItemDto> allActiveItems = partyIds.stream()
                .map(partiesById::get)
                .filter(Objects::nonNull)
                .filter(party -> party.getGameDate() != null && !party.getGameDate().isBefore(today))
                .map(party -> toItemDto(party, favoritedAtByPartyId.get(party.getId()), today, safeDays))
                .sorted(Comparator
                        .comparing(PartyFavoriteItemDto::closingSoon).reversed()
                        .thenComparing(PartyFavoriteItemDto::gameDate)
                        .thenComparing(PartyFavoriteItemDto::remainingSeats))
                .toList();

        int closingSoonCount = (int) allActiveItems.stream()
                .filter(PartyFavoriteItemDto::closingSoon)
                .count();

        int remainingSeatTotal = allActiveItems.stream()
                .mapToInt(PartyFavoriteItemDto::remainingSeats)
                .sum();

        List<PartyFavoriteItemDto> filteredItems = allActiveItems.stream()
                .filter(item -> !closingSoonOnly || item.closingSoon())
                .limit(safeLimit)
                .toList();

        return new PartyFavoriteSummaryDto(
                allActiveItems.size(),
                closingSoonCount,
                remainingSeatTotal,
                safeDays,
                closingSoonOnly,
                filteredItems
        );
    }

    private PartyFavoriteItemDto toItemDto(
            Party party,
            LocalDateTime favoritedAt,
            LocalDate today,
            int closingSoonDays
    ) {
        int current = party.getCurrentParticipants() != null ? party.getCurrentParticipants() : 0;
        int max = party.getMaxParticipants() != null ? party.getMaxParticipants() : 0;
        int remainingSeats = Math.max(0, max - current);
        long daysUntilGame = Math.max(0L, ChronoUnit.DAYS.between(today, party.getGameDate()));
        boolean isOpen = party.getStatus() == PartyStatus.PENDING || party.getStatus() == PartyStatus.SELLING;
        boolean closingSoon = isOpen && (daysUntilGame <= closingSoonDays || remainingSeats == 1);

        return new PartyFavoriteItemDto(
                party.getId(),
                party.getHomeTeam(),
                party.getAwayTeam(),
                party.getStadium(),
                party.getSection(),
                party.getGameDate(),
                party.getGameTime(),
                party.getStatus() != null ? party.getStatus().name() : PartyStatus.PENDING.name(),
                current,
                max,
                remainingSeats,
                daysUntilGame,
                closingSoon,
                party.getTicketPrice(),
                favoritedAt
        );
    }
}
