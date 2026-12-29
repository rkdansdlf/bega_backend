package com.example.leaderboard.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.leaderboard.dto.LeaderboardRivalPromotionDto;
import com.example.leaderboard.entity.UserScore;
import com.example.leaderboard.repository.UserScoreRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class LeaderboardRivalPromotionService {

    private static final int BASE_WIN_POINTS = 100;
    private static final int LEADERBOARD_SCAN_SIZE = 200;
    private static final int MAX_RIVALS_AHEAD = 2;
    private static final int MAX_RIVALS_BEHIND = 1;

    private final UserScoreRepository userScoreRepository;
    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public LeaderboardRivalPromotionDto getMyRivalAndPromotionSummary(Long userId) {
        UserScore myScoreEntity = userScoreRepository.findByUserId(userId)
                .orElseGet(() -> UserScore.createForUser(userId));

        long mySeasonScore = myScoreEntity.getSeasonScore() != null ? myScoreEntity.getSeasonScore() : 0L;
        int myLevel = myScoreEntity.getUserLevel() != null ? myScoreEntity.getUserLevel() : 1;
        long myExp = myScoreEntity.getExperiencePoints() != null ? myScoreEntity.getExperiencePoints() : 0L;
        int currentStreak = myScoreEntity.getCurrentStreak() != null ? myScoreEntity.getCurrentStreak() : 0;
        int nextWinComboPoints = BASE_WIN_POINTS * Math.max(1, currentStreak + 1);

        PageRequest pageRequest = PageRequest.of(
                0,
                LEADERBOARD_SCAN_SIZE,
                Sort.by(Sort.Direction.DESC, "seasonScore")
                        .and(Sort.by(Sort.Direction.DESC, "totalScore"))
                        .and(Sort.by(Sort.Direction.ASC, "userId")));
        Page<UserScore> visiblePage = userScoreRepository.findVisibleLeaderboard(userId, pageRequest);
        List<UserScore> entries = visiblePage != null && visiblePage.getContent() != null
                ? visiblePage.getContent()
                : List.of();
        long totalRankedUsers = visiblePage != null ? visiblePage.getTotalElements() : entries.size();

        int myIndex = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (userId.equals(entries.get(i).getUserId())) {
                myIndex = i;
                break;
            }
        }

        long myRank;
        List<UserScore> aheadRaw = new ArrayList<>();
        List<UserScore> behindRaw = new ArrayList<>();

        if (myIndex >= 0) {
            myRank = myIndex + 1L;
            int startAhead = Math.max(0, myIndex - MAX_RIVALS_AHEAD);
            for (int i = startAhead; i < myIndex; i++) {
                aheadRaw.add(entries.get(i));
            }
            int endBehind = Math.min(entries.size(), myIndex + 1 + MAX_RIVALS_BEHIND);
            for (int i = myIndex + 1; i < endBehind; i++) {
                behindRaw.add(entries.get(i));
            }
        } else {
            Long fallbackRank = userScoreRepository.findSeasonRankByScore(mySeasonScore);
            myRank = fallbackRank != null ? fallbackRank : (totalRankedUsers + 1L);
            if (!entries.isEmpty()) {
                int startAhead = Math.max(0, entries.size() - MAX_RIVALS_AHEAD);
                for (int i = startAhead; i < entries.size(); i++) {
                    aheadRaw.add(entries.get(i));
                }
            }
        }

        Set<Long> rivalUserIds = new HashSet<>();
        for (UserScore s : aheadRaw) {
            rivalUserIds.add(s.getUserId());
        }
        for (UserScore s : behindRaw) {
            rivalUserIds.add(s.getUserId());
        }

        Map<Long, UserEntity> usersById = new HashMap<>();
        if (!rivalUserIds.isEmpty()) {
            for (UserEntity user : userRepository.findAllById(rivalUserIds)) {
                usersById.put(user.getId(), user);
            }
        }

        List<LeaderboardRivalPromotionDto.RivalEntry> rivalsAhead = new ArrayList<>();
        int aheadBaseRank = myIndex >= 0
                ? Math.max(1, myIndex - aheadRaw.size() + 1)
                : Math.max(1, entries.size() - aheadRaw.size() + 1);
        for (int i = 0; i < aheadRaw.size(); i++) {
            UserScore rival = aheadRaw.get(i);
            long rivalScore = rival.getSeasonScore() != null ? rival.getSeasonScore() : 0L;
            long gap = Math.max(0L, rivalScore - mySeasonScore);
            rivalsAhead.add(toRivalEntry(aheadBaseRank + i, rival, gap, usersById.get(rival.getUserId())));
        }

        List<LeaderboardRivalPromotionDto.RivalEntry> rivalsBehind = new ArrayList<>();
        for (int i = 0; i < behindRaw.size(); i++) {
            UserScore rival = behindRaw.get(i);
            long rivalScore = rival.getSeasonScore() != null ? rival.getSeasonScore() : 0L;
            long gap = Math.max(0L, mySeasonScore - rivalScore);
            rivalsBehind.add(toRivalEntry(myRank + 1L + i, rival, gap, usersById.get(rival.getUserId())));
        }

        long pointsToOvertakeNextRival = 0L;
        if (!rivalsAhead.isEmpty()) {
            LeaderboardRivalPromotionDto.RivalEntry immediateRival = rivalsAhead.get(rivalsAhead.size() - 1);
            pointsToOvertakeNextRival = Math.max(1L, immediateRival.getScore() - mySeasonScore + 1L);
        }
        int estimatedWinsToOvertake = pointsToOvertakeNextRival > 0
                ? (int) Math.ceil((double) pointsToOvertakeNextRival / nextWinComboPoints)
                : 0;

        UserScore.RankTier currentTier = UserScore.RankTier.fromLevel(myLevel);
        UserScore.RankTier nextTier = resolveNextTier(currentTier);
        long pointsToNextTier = 0L;
        int estimatedWinsToNextTier = 0;
        if (nextTier != null) {
            long requiredExp = expRequiredForTier(nextTier);
            pointsToNextTier = Math.max(0L, requiredExp - myExp);
            estimatedWinsToNextTier = pointsToNextTier > 0
                    ? (int) Math.ceil((double) pointsToNextTier / BASE_WIN_POINTS)
                    : 0;
        }

        return LeaderboardRivalPromotionDto.builder()
                .scope("season")
                .myRank(myRank)
                .totalRankedUsers(Math.max(totalRankedUsers, myRank))
                .myScore(mySeasonScore)
                .myLevel(myLevel)
                .currentStreak(currentStreak)
                .nextWinComboPoints(nextWinComboPoints)
                .currentTierName(currentTier.name())
                .currentTierLabel(currentTier.getKoreanName())
                .nextTierName(nextTier != null ? nextTier.name() : null)
                .nextTierLabel(nextTier != null ? nextTier.getKoreanName() : null)
                .pointsToNextTier(pointsToNextTier)
                .estimatedWinsToNextTier(estimatedWinsToNextTier)
                .pointsToOvertakeNextRival(pointsToOvertakeNextRival)
                .estimatedWinsToOvertakeNextRival(estimatedWinsToOvertake)
                .rivalsAhead(rivalsAhead)
                .rivalsBehind(rivalsBehind)
                .build();
    }

    private LeaderboardRivalPromotionDto.RivalEntry toRivalEntry(
            long rank,
            UserScore scoreEntity,
            long scoreGap,
            UserEntity userEntity) {
        int level = scoreEntity.getUserLevel() != null ? scoreEntity.getUserLevel() : 1;
        long score = scoreEntity.getSeasonScore() != null ? scoreEntity.getSeasonScore() : 0L;
        String handle = userEntity != null && userEntity.getHandle() != null
                ? userEntity.getHandle()
                : "@user" + scoreEntity.getUserId();
        String userName = userEntity != null && userEntity.getName() != null
                ? userEntity.getName()
                : handle;
        return LeaderboardRivalPromotionDto.RivalEntry.builder()
                .rank(rank)
                .handle(handle)
                .userName(userName)
                .score(score)
                .scoreGap(scoreGap)
                .userLevel(level)
                .tierLabel(UserScore.RankTier.fromLevel(level).getKoreanName())
                .build();
    }

    private UserScore.RankTier resolveNextTier(UserScore.RankTier current) {
        return switch (current) {
            case ROOKIE -> UserScore.RankTier.MINOR_LEAGUER;
            case MINOR_LEAGUER -> UserScore.RankTier.MAJOR_LEAGUER;
            case MAJOR_LEAGUER -> UserScore.RankTier.HALL_OF_FAME;
            case HALL_OF_FAME -> null;
        };
    }

    private long expRequiredForTier(UserScore.RankTier tier) {
        int minLevel = switch (tier) {
            case ROOKIE -> 1;
            case MINOR_LEAGUER -> 11;
            case MAJOR_LEAGUER -> 31;
            case HALL_OF_FAME -> 61;
        };
        long delta = minLevel - 1L;
        return delta * delta * 100L;
    }
}
