package com.example.profile;

import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.mate.entity.Party;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PublicProfileActivitySummaryService {

    private static final List<Party.PartyStatus> ACTIVE_OR_COMPLETED_HOST_STATUSES = List.of(
            Party.PartyStatus.MATCHED,
            Party.PartyStatus.COMPLETED);

    private final UserRepository userRepository;
    private final CheerPostRepo cheerPostRepo;
    private final BegaDiaryRepository begaDiaryRepository;
    private final PartyRepository partyRepository;
    private final PartyApplicationRepository partyApplicationRepository;

    @Transactional(readOnly = true)
    public PublicProfileActivitySummaryDto getActivitySummaryByHandle(String rawHandle) {
        if (rawHandle == null || rawHandle.isBlank()) {
            throw new UserNotFoundException("handle", "");
        }

        UserEntity user = resolveUserByHandle(rawHandle.trim())
                .orElseThrow(() -> new UserNotFoundException("handle", rawHandle));

        if (!user.isEnabled() || user.isPendingDeletion()) {
            throw new UserNotFoundException("handle", rawHandle);
        }

        Long userId = user.getId();
        int cheerPostCount = Math.max(0, cheerPostRepo.countByUserId(userId));
        int diaryCount = Math.max(0, begaDiaryRepository.countByUserId(userId));
        long mateHostedCount = Math.max(
                0L,
                partyRepository.countByHostIdAndStatusIn(userId, ACTIVE_OR_COMPLETED_HOST_STATUSES));
        long mateJoinedCount = Math.max(
                0L,
                partyApplicationRepository.countByApplicantIdAndIsApprovedTrue(userId));
        long totalMateCount = mateHostedCount + mateJoinedCount;

        TeamEntity favoriteTeam = user.getFavoriteTeam();
        String favoriteTeamId = favoriteTeam != null ? favoriteTeam.getTeamId() : null;
        String favoriteTeamName = favoriteTeam != null ? favoriteTeam.getTeamName() : null;
        String activityTier = resolveActivityTier(cheerPostCount, diaryCount, totalMateCount);

        return PublicProfileActivitySummaryDto.builder()
                .handle(user.getHandle())
                .favoriteTeamId(favoriteTeamId)
                .favoriteTeamName(favoriteTeamName)
                .cheerPostCount(cheerPostCount)
                .diaryCount(diaryCount)
                .mateHostedCount(mateHostedCount)
                .mateJoinedCount(mateJoinedCount)
                .totalMateCount(totalMateCount)
                .activityTier(activityTier)
                .build();
    }

    private Optional<UserEntity> resolveUserByHandle(String trimmedHandle) {
        String withAt = trimmedHandle.startsWith("@") ? trimmedHandle : "@" + trimmedHandle;
        Optional<UserEntity> found = userRepository.findByHandleWithFavoriteTeam(withAt);
        if (found.isPresent()) {
            return found;
        }
        String withoutAt = trimmedHandle.startsWith("@") ? trimmedHandle.substring(1) : trimmedHandle;
        return userRepository.findByHandleWithFavoriteTeam(withoutAt);
    }

    private String resolveActivityTier(int cheerPostCount, int diaryCount, long totalMateCount) {
        long weightedScore = cheerPostCount + (diaryCount * 3L) + (totalMateCount * 4L);
        if (weightedScore >= 30) {
            return "열혈 직관러";
        }
        if (weightedScore >= 10) {
            return "활발한 팬";
        }
        return "응원 루키";
    }
}
