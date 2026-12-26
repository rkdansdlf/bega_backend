package com.example.teamRecommendationTest;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class TeamRecommendationFavoriteService {

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;

    @Transactional
    public TeamRecommendationFavoriteResponseDto applyFavoriteTeam(
            Long userId,
            TeamRecommendationFavoriteRequestDto request) {
        if (request == null || request.getTeamCode() == null || request.getTeamCode().trim().isEmpty()) {
            throw new BadRequestBusinessException("INVALID_TEAM_CODE", "추천 팀 코드는 필수입니다.");
        }

        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new UserNotFoundException(userId));

        TeamEntity resolvedTeam = resolveTeam(request.getTeamCode());
        String previousTeamId = user.getFavoriteTeamId();
        boolean changed = previousTeamId == null
                || !previousTeamId.equalsIgnoreCase(resolvedTeam.getTeamId());

        if (changed) {
            user.setFavoriteTeam(resolvedTeam);
            userRepository.save(user);
        }

        String shareHeadline = buildShareHeadline(resolvedTeam);
        String shareSummary = buildShareSummary(resolvedTeam, request.getMatchScore());

        return TeamRecommendationFavoriteResponseDto.builder()
                .teamId(resolvedTeam.getTeamId())
                .teamName(resolvedTeam.getTeamName())
                .teamShortName(resolvedTeam.getTeamShortName())
                .color(resolvedTeam.getColor())
                .stadiumName(resolvedTeam.getStadiumName())
                .previousTeamId(previousTeamId)
                .changed(changed)
                .shareHeadline(shareHeadline)
                .shareSummary(shareSummary)
                .build();
    }

    private TeamEntity resolveTeam(String rawTeamInput) {
        String trimmed = rawTeamInput.trim();
        String normalizedCode = TeamCodeNormalizer.normalize(trimmed);

        Optional<TeamEntity> byNormalized = teamRepository.findByTeamIdAndIsActive(normalizedCode, true);
        if (byNormalized.isPresent()) {
            return byNormalized.get();
        }

        if (!normalizedCode.equals(trimmed)) {
            Optional<TeamEntity> byExactId = teamRepository.findByTeamIdAndIsActive(trimmed, true);
            if (byExactId.isPresent()) {
                return byExactId.get();
            }
        }

        Optional<TeamEntity> byName = teamRepository.findByTeamName(trimmed)
                .filter(TeamEntity::isActiveKboTeam);
        if (byName.isPresent()) {
            return byName.get();
        }

        throw new BadRequestBusinessException(
                "INVALID_TEAM_CODE",
                "유효하지 않은 구단 코드입니다: " + trimmed);
    }

    private String buildShareHeadline(TeamEntity team) {
        return "BEGA 구단 추천 테스트 결과: " + team.getTeamName();
    }

    private String buildShareSummary(TeamEntity team, Integer matchScore) {
        StringBuilder sb = new StringBuilder();
        sb.append("나와 가장 잘 맞는 KBO 구단은 ").append(team.getTeamName()).append("!");
        if (matchScore != null && matchScore > 0) {
            sb.append(" (추천 점수 ").append(matchScore).append("점)");
        }
        if (team.getStadiumName() != null && !team.getStadiumName().isBlank()) {
            sb.append(" 홈구장: ").append(team.getStadiumName());
        }
        return sb.toString();
    }
}
