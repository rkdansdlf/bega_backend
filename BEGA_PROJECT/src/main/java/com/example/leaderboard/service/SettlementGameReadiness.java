package com.example.leaderboard.service;

import com.example.kbo.entity.GameEntity;
import java.util.Locale;
import java.util.Set;

final class SettlementGameReadiness {

    private static final Set<String> COMPLETED_STATUSES = Set.of(
            "COMPLETED", "DRAW", "FINAL", "FINISHED", "DONE", "END", "E", "F", "TIE", "D");

    private SettlementGameReadiness() {
    }

    static boolean isReady(GameEntity game) {
        String status = game.getGameStatus();
        return game.isFinished() && status != null
                && COMPLETED_STATUSES.contains(status.trim().toUpperCase(Locale.ROOT))
                && !hasInconsistentDraw(game);
    }

    static boolean hasInconsistentDraw(GameEntity game) {
        String status = game.getGameStatus();
        return status != null && Set.of("DRAW", "TIE", "D").contains(status.trim().toUpperCase(Locale.ROOT))
                && game.isFinished() && !game.getHomeScore().equals(game.getAwayScore());
    }

    static boolean requiresManualReview(GameEntity game) {
        String status = game.getGameStatus();
        return status != null && COMPLETED_STATUSES.contains(status.trim().toUpperCase(Locale.ROOT))
                && (!game.isFinished() || hasInconsistentDraw(game));
    }

    static boolean isExcludedFromPerfectDay(GameEntity game) {
        String status = game.getGameStatus();
        return status != null && Set.of("CANCELLED", "POSTPONED").contains(status.trim().toUpperCase(Locale.ROOT));
    }
}
