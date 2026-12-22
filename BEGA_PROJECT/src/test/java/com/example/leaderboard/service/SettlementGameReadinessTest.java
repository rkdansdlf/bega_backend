package com.example.leaderboard.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.kbo.entity.GameEntity;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class SettlementGameReadinessTest {

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", " draw ", "FINAL", "FINISHED", "DONE", "END", "E", "F", "TIE", "D"})
    void acceptsExplicitCompletedStatuses(String status) {
        assertThat(SettlementGameReadiness.isReady(game(status, 3, 3))).isTrue();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "LIVE", "SCHEDULED", "POSTPONED", "CANCELLED", "UNKNOWN"})
    void rejectsUnfinishedOrUnknownStatusesWithScores(String status) {
        assertThat(SettlementGameReadiness.isReady(game(status, 3, 1))).isFalse();
    }

    @Test
    void requiresBothScores() {
        assertThat(SettlementGameReadiness.isReady(game("COMPLETED", null, 1))).isFalse();
        assertThat(SettlementGameReadiness.isReady(game("DRAW", 1, null))).isFalse();
    }

    @Test
    void rejectsInconsistentDrawScores() {
        assertThat(SettlementGameReadiness.isReady(game("DRAW", 3, 1))).isFalse();
        assertThat(SettlementGameReadiness.hasInconsistentDraw(game("TIE", 3, 1))).isTrue();
    }

    private GameEntity game(String status, Integer home, Integer away) {
        return GameEntity.builder().gameStatus(status).homeScore(home).awayScore(away).build();
    }
}
