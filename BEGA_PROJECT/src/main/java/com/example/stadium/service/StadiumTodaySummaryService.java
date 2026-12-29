package com.example.stadium.service;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.mate.dto.PartyDTO;
import com.example.mate.entity.Party;
import com.example.mate.service.PartyService;
import com.example.stadium.dto.StadiumTodaySummaryDto;
import com.example.stadium.entity.Stadium;
import com.example.stadium.exception.StadiumNotFoundException;
import com.example.stadium.repository.StadiumRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

/**
 * 구장 가이드에 보여줄 오늘 경기(내부 DB)와 모집 중인 메이트 파티 요약.
 */
@Service
@RequiredArgsConstructor
public class StadiumTodaySummaryService {

    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final String SCOPE = "stadium.today";
    /** 하루 전국 모집 파티 조회 상한. */
    private static final int PARTY_SCAN_LIMIT = 200;
    private static final int PARTY_PREVIEW_LIMIT = 3;

    private final StadiumRepository stadiumRepository;
    private final GameRepository gameRepository;
    private final BaseballDataIntegrityGuard baseballDataIntegrityGuard;
    private final PartyService partyService;

    public StadiumTodaySummaryDto getTodaySummary(String stadiumId, Long viewerId) {
        return getTodaySummary(stadiumId, viewerId, LocalDateTime.now(SEOUL_ZONE));
    }

    StadiumTodaySummaryDto getTodaySummary(String stadiumId, Long viewerId, LocalDateTime now) {
        Stadium stadium = stadiumRepository.findById(stadiumId)
                .orElseThrow(() -> new StadiumNotFoundException(stadiumId));
        LocalDate today = now.toLocalDate();

        List<StadiumTodaySummaryDto.Game> games = new ArrayList<>();
        ManualBaseballDataRequest manualDataRequest = null;
        for (MatchRangeProjection game : gameRepository.findCanonicalRangeProjectionByGameDate(
                today, KboTeamCodePolicy.QUERYABLE_TEAM_CODES)) {
            boolean unknownStadium = game.getStadium() == null || game.getStadium().isBlank();
            if (!unknownStadium && !isSameStadium(stadium, game.getStadium())) {
                continue;
            }
            ManualBaseballDataRequest request =
                    baseballDataIntegrityGuard.findMatchProjectionManualDataRequest(SCOPE, game);
            if (request != null) {
                manualDataRequest = manualDataRequest == null ? request : manualDataRequest;
                continue;
            }
            if (!unknownStadium) {
                games.add(new StadiumTodaySummaryDto.Game(
                        game.getGameId(),
                        game.getHomeTeam(),
                        game.getAwayTeam(),
                        game.getStartTime(),
                        game.getGameStatus()));
            }
        }
        games.sort(Comparator.comparing(
                StadiumTodaySummaryDto.Game::startTime, Comparator.nullsLast(Comparator.naturalOrder())));

        List<PartyDTO.PublicResponse> recruiting = findRecruitingParties(stadium, viewerId, now);
        List<StadiumTodaySummaryDto.RecruitingParty> preview = recruiting.stream()
                .limit(PARTY_PREVIEW_LIMIT)
                .map(party -> new StadiumTodaySummaryDto.RecruitingParty(
                        party.getId(),
                        party.getHomeTeam(),
                        party.getAwayTeam(),
                        party.getGameTime(),
                        party.getSection(),
                        party.getCurrentParticipants(),
                        party.getMaxParticipants()))
                .toList();

        return new StadiumTodaySummaryDto(
                stadium.getStadiumId(), today, games, recruiting.size(), preview, manualDataRequest);
    }

    /** 공개 파티 목록과 같은 조회를 써서 차단·비공개 규칙을 그대로 따른다. */
    private List<PartyDTO.PublicResponse> findRecruitingParties(
            Stadium stadium, Long viewerId, LocalDateTime now) {
        LocalTime currentTime = now.toLocalTime();
        return partyService.getAllParties(
                        null,
                        null,
                        now.toLocalDate(),
                        null,
                        PageRequest.of(0, PARTY_SCAN_LIMIT, Sort.by(Sort.Direction.DESC, "createdAt")),
                        Party.PartyStatus.PENDING,
                        viewerId)
                .getContent()
                .stream()
                .filter(party -> isSameStadium(stadium, party.getStadium()))
                .filter(party -> party.getGameTime() != null && party.getGameTime().isAfter(currentTime))
                .filter(party -> party.getCurrentParticipants() < party.getMaxParticipants())
                .sorted(Comparator.comparing(PartyDTO.PublicResponse::getGameTime))
                .toList();
    }

    private boolean isSameStadium(Stadium stadium, String name) {
        return StadiumAliases.resolve(name)
                .map(id -> id.equalsIgnoreCase(stadium.getStadiumId()))
                .orElseGet(() -> name != null && Objects.equals(name.trim(), stadium.getStadiumName()));
    }
}
