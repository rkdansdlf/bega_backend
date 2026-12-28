package com.example.cheerboard.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * 경기별 응원 배틀 집계 결과 리캡 및 공유 문구 DTO.
 */
public record CheerBattleRecapDto(
        LocalDate date,
        int totalVotesAcrossGames,
        List<GameBattleRecap> games) {

    public record GameBattleRecap(
            String gameId,
            String stadium,
            String homeTeam,
            String awayTeam,
            Integer homeScore,
            Integer awayScore,
            String gameStatus,
            int homeVotes,
            int awayVotes,
            int totalVotes,
            double homeVoteRate,
            double awayVoteRate,
            String battleWinnerTeam,
            String shareText) {
    }
}
