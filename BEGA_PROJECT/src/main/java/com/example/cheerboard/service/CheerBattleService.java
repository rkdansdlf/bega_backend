package com.example.cheerboard.service;

import com.example.cheerboard.entity.CheerVoteEntity;
import com.example.cheerboard.repository.CheerVoteRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class CheerBattleService {

    private final CheerVoteRepository cheerVoteRepository;
    private final com.example.cheerboard.repository.CheerBattleLogRepository cheerBattleLogRepository;
    private final com.example.auth.repository.UserRepository userRepository;
    private final CheerBattleVoteTransactionService voteTransactionService;

    private final Map<String, GameStatsState> gameStats = new ConcurrentHashMap<>();

    public int vote(String gameId, String teamId, Long userId) {
        String normalizedTeamId = TeamCodeNormalizer.normalize(teamId);
        int newValue;
        try {
            newValue = voteTransactionService.vote(gameId, normalizedTeamId, userId);
        } catch (CheerBattleVoteTransactionService.VoteCountInsertRaceException race) {
            newValue = voteTransactionService.vote(gameId, normalizedTeamId, userId);
        }
        updateMemoryAfterCommit(gameId, normalizedTeamId, newValue);
        return newValue;
    }

    private void updateMemoryAfterCommit(String gameId, String teamId, int voteCount) {
        Runnable updateCache = () -> {
            GameStatsState stats = gameStats.computeIfAbsent(gameId, ignored -> new GameStatsState());
            synchronized (stats) {
                stats.generation++;
                stats.loaded = false;
                stats.voteCounts.merge(teamId, voteCount, Math::max);
            }
        };

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            updateCache.run();
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                updateCache.run();
            }
        });
    }

    public Map<String, Integer> getGameStats(String gameId) {
        GameStatsState stats = gameStats.computeIfAbsent(gameId, ignored -> new GameStatsState());
        long generation;
        synchronized (stats) {
            if (stats.loaded) {
                return snapshotGameStats(stats);
            }
            generation = stats.generation;
        }

        List<CheerVoteEntity> entities = cheerVoteRepository.findByGameId(gameId);
        Map<String, Integer> loadedCounts = new HashMap<>();
        entities.forEach(entity -> loadedCounts.merge(entity.getTeamId(), entity.getVoteCount(), Math::max));
        synchronized (stats) {
            loadedCounts.forEach((teamId, count) -> stats.voteCounts.merge(teamId, count, Math::max));
            if (stats.generation == generation) {
                stats.loaded = true;
            }
            return snapshotGameStats(stats);
        }
    }

    private Map<String, Integer> snapshotGameStats(GameStatsState stats) {
        return new HashMap<>(stats.voteCounts);
    }

    private static final class GameStatsState {
        private final Map<String, Integer> voteCounts = new HashMap<>();
        private long generation;
        private boolean loaded;
    }

    public String getUserVote(String gameId, Long userId) {
        return userRepository.findById(userId)
                .flatMap(user -> cheerBattleLogRepository.findByGameIdAndUserEmail(gameId, user.getEmail()))
                .map(com.example.cheerboard.entity.CheerBattleLog::getTeamId)
                .orElse(null);
    }

    public void clearMemoryCache() {
        // 메모리 상의 투표 집계 초기화
        gameStats.clear();
    }
}
