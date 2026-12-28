package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.auth.util.HandleNormalizer;
import com.example.common.exception.AuthenticationRequiredException;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.UserNotFoundException;
import com.example.homepage.FeaturedMateCardDto;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.mate.dto.PartyDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.exception.InvalidPartySearchQueryException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 파티 목록·검색·상세·피처드 카드·내 파티 및 메이트 이력 조회를 담당한다.
 */
@Service
@RequiredArgsConstructor
public class PartyQueryService {

    private final PartyRepository partyRepository;
    private final UserRepository userRepository;
    private final PartyApplicationRepository applicationRepository;
    private final PartyMapper partyMapper;
    private final PartyFavoriteService partyFavoriteService;
    private final PublicVisibilityVerifier publicVisibilityVerifier;
    private final MateHistoryMetricsService mateHistoryMetricsService;

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getAllParties(
            String teamId,
            String stadium,
            LocalDate gameDate,
            String searchQuery,
            Pageable pageable,
            Party.PartyStatus status,
            Long currentUserId) {
        String normalizedTeamId = TeamCodeNormalizer.normalize(teamId);
        String normalizedSearchQuery = normalizeSearchQuery(searchQuery);

        List<Party.PartyStatus> excludedStatuses = List.of(
                Party.PartyStatus.CHECKED_IN,
                Party.PartyStatus.COMPLETED);

        if (stadium != null) {
            stadium = stadium.trim();
        }
        if (stadium != null && stadium.isBlank()) {
            stadium = null;
        }
        if (normalizedTeamId != null && normalizedTeamId.isBlank()) {
            normalizedTeamId = null;
        }

        Page<Party> parties = partyRepository.findVisiblePublicPartiesWithFilter(
                normalizedTeamId,
                stadium,
                gameDate,
                normalizedSearchQuery,
                excludedStatuses,
                status,
                currentUserId,
                pageable);
        List<PartyDTO.PublicResponse> visibleContent = partyMapper.toPublicResponses(parties.getContent());
        applyFavoriteState(visibleContent, currentUserId);
        return new PageImpl<>(visibleContent, pageable, parties.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PartyDTO.PublicResponse getPartyById(@NonNull Long id, Long currentUserId) {
        Party party = partyRepository.findById(id)
                .orElseThrow(() -> new PartyNotFoundException(id));
        validatePartyVisibility(party, currentUserId);
        PartyDTO.PublicResponse response = Objects.requireNonNull(partyMapper.toPublicResponse(party));
        response.setFavorited(currentUserId != null && partyFavoriteService.isFavorited(currentUserId, id));
        response.setMembers(buildPartyMembers(party));
        return response;
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getPartiesByStatus(
            Party.PartyStatus status,
            Long currentUserId,
            Pageable pageable) {
        Page<Party> parties = partyRepository.findVisiblePublicPartiesWithCriteria(
                null, null, null, null, List.of(), status, null, null, currentUserId, pageable);
        return toPublicResponsePage(parties, currentUserId);
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getPartiesByHostHandle(
            String handle,
            Long currentUserId,
            Pageable pageable) {
        UserEntity host = HandleNormalizer.candidates(handle).stream()
                .map(userRepository::findByHandle)
                .flatMap(Optional::stream)
                .findFirst()
                .orElseThrow(() -> new UserNotFoundException("handle", handle));
        publicVisibilityVerifier.validate(host, currentUserId, "파티");
        Page<Party> parties = partyRepository.findVisiblePublicPartiesWithCriteria(
                null, null, null, null, List.of(), null, host.getId(), null, currentUserId, pageable);
        return toPublicResponsePage(parties, currentUserId);
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> searchParties(String query, Long currentUserId, Pageable pageable) {
        if (query == null || query.isBlank()) {
            throw new InvalidPartySearchQueryException();
        }

        Page<Party> parties = partyRepository.findVisiblePublicPartiesWithCriteria(
                null, null, null, query, List.of(), null, null, null, currentUserId, pageable);
        return toPublicResponsePage(parties, currentUserId);
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getUpcomingParties(Long currentUserId, Pageable pageable) {
        LocalDate today = LocalDate.now();
        Page<Party> parties = partyRepository.findVisiblePublicPartiesWithCriteria(
                null, null, null, null, List.of(), null, null, today, currentUserId, pageable);
        return toPublicResponsePage(parties, currentUserId);
    }

    @Transactional(readOnly = true)
    public List<FeaturedMateCardDto> getFeaturedMateCards(LocalDate baseDate, int limit) {
        int targetLimit = Math.max(1, limit);
        Pageable pageable = PageRequest.of(
                0,
                Math.max(targetLimit * 3, targetLimit),
                Sort.by(Sort.Direction.ASC, "gameDate")
                        .and(Sort.by(Sort.Direction.ASC, "gameTime"))
                        .and(Sort.by(Sort.Direction.DESC, "createdAt")));

        Page<Party> candidatePage = partyRepository.findByStatusAndGameDateGreaterThanEqual(
                Party.PartyStatus.PENDING,
                baseDate,
                pageable);

        return filterVisiblePublicParties(candidatePage.getContent(), null).stream()
                .limit(targetLimit)
                .map(partyMapper::toFeaturedMateCard)
                .toList();
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.HistoryResponse> getMyPartyHistory(Long userId, String group, Pageable pageable) {
        long startedAtNanos = System.nanoTime();
        try {
            if (userId == null) {
                throw new AuthenticationRequiredException("인증 정보가 없습니다.");
            }

            List<Party.PartyStatus> statuses = resolveMyHistoryStatuses(group);
            Page<PartyDTO.HistoryResponse> response = partyRepository.findMyHistory(userId, statuses, pageable)
                    .map(PartyDTO.HistoryResponse::from);
            mateHistoryMetricsService.recordRequest(group, "success", elapsedNanos(startedAtNanos));
            return response;
        } catch (RuntimeException ex) {
            mateHistoryMetricsService.recordRequest(group, "failure", elapsedNanos(startedAtNanos));
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public List<PartyDTO.Response> getMyParties(Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증 정보가 없습니다.");
        }

        // 1. 호스트로 생성한 파티
        List<Party> hostedParties = partyRepository.findByHostId(userId);

        // 2. 참여자로 승인된 파티
        List<PartyApplication> approvedApplications = applicationRepository
                .findByApplicantIdAndIsApprovedTrue(userId);

        List<Long> partyIds = approvedApplications.stream()
                .map(PartyApplication::getPartyId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        List<Party> participatedParties = partyRepository.findAllById(partyIds);

        // 3. 두 리스트 합치기 (중복 제거)
        List<Party> allParties = new ArrayList<>(hostedParties);
        Set<Long> includedPartyIds = new HashSet<>();
        hostedParties.forEach(party -> includedPartyIds.add(party.getId()));
        participatedParties.forEach(party -> {
            if (includedPartyIds.add(party.getId())) {
                allParties.add(party);
            }
        });

        // 4. 최신순 정렬 (null 필드 대응)
        allParties.sort((a, b) -> {
            if (a.getCreatedAt() == null && b.getCreatedAt() == null)
                return 0;
            if (a.getCreatedAt() == null)
                return 1;
            if (b.getCreatedAt() == null)
                return -1;
            return b.getCreatedAt().compareTo(a.getCreatedAt());
        });

        return partyMapper.toResponses(allParties);
    }

    // 참여현황 표시용 승인 멤버(호스트 + 승인 신청자). 프라이버시: 이니셜+아바타만 노출.
    private List<PartyDTO.MemberSummary> buildPartyMembers(Party party) {
        List<PartyDTO.MemberSummary> members = new ArrayList<>();
        members.add(PartyDTO.MemberSummary.builder()
                .initial(toMemberInitial(party.getHostName()))
                .profileImageUrl(cleanProfileImageUrl(party.getHostProfileImageUrl()))
                .role("호스트")
                .host(true)
                .build());

        List<PartyApplication> approved = applicationRepository.findByPartyIdAndIsApprovedTrue(party.getId());
        if (approved == null || approved.isEmpty()) {
            return members;
        }

        List<Long> applicantIds = approved.stream()
                .map(PartyApplication::getApplicantId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, String> imageByUserId = new HashMap<>();
        for (UserEntity user : userRepository.findAllById(applicantIds)) {
            imageByUserId.put(user.getId(), cleanProfileImageUrl(user.getProfileImageUrl()));
        }

        for (PartyApplication application : approved) {
            members.add(PartyDTO.MemberSummary.builder()
                    .initial(toMemberInitial(application.getApplicantName()))
                    .profileImageUrl(application.getApplicantId() == null ? null : imageByUserId.get(application.getApplicantId()))
                    .role("메이트")
                    .host(false)
                    .build());
        }
        return members;
    }

    private String toMemberInitial(String name) {
        if (name == null) {
            return "M";
        }
        String trimmed = name.trim();
        return trimmed.isEmpty() ? "M" : trimmed.substring(0, 1);
    }

    private String cleanProfileImageUrl(String url) {
        return (url != null && partyMapper.isLegacyOrInvalidProfileValue(url)) ? null : url;
    }

    private void applyFavoriteState(List<PartyDTO.PublicResponse> responses, Long currentUserId) {
        if (responses == null || responses.isEmpty()) {
            return;
        }

        if (currentUserId == null) {
            responses.forEach(response -> response.setFavorited(false));
            return;
        }

        List<Long> partyIds = responses.stream()
                .map(PartyDTO.PublicResponse::getId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        List<Long> favoriteIds = partyFavoriteService.getFavoritePartyIds(currentUserId, partyIds);
        Set<Long> favoritePartyIds = favoriteIds == null ? Set.of() : Set.copyOf(favoriteIds);
        responses.forEach(response ->
                response.setFavorited(response.getId() != null && favoritePartyIds.contains(response.getId())));
    }

    private Page<PartyDTO.PublicResponse> toPublicResponsePage(Page<Party> parties, Long currentUserId) {
        List<PartyDTO.PublicResponse> responses = partyMapper.toPublicResponses(parties.getContent());
        applyFavoriteState(responses, currentUserId);
        return new PageImpl<>(responses, parties.getPageable(), parties.getTotalElements());
    }

    private List<Party> filterVisiblePublicParties(List<Party> parties, Long currentUserId) {
        if (parties == null || parties.isEmpty()) {
            return List.of();
        }

        Map<Long, UserEntity> hostsById = userRepository.findAllById(
                parties.stream()
                        .map(Party::getHostId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList())
                .stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));

        return parties.stream()
                .filter(party -> {
                    UserEntity host = hostsById.get(party.getHostId());
                    return host == null || publicVisibilityVerifier.canAccess(host, currentUserId);
                })
                .toList();
    }

    private void validatePartyVisibility(Party party, Long currentUserId) {
        if (party.getHostId() == null) {
            return;
        }

        userRepository.findById(party.getHostId())
                .ifPresent(host -> publicVisibilityVerifier.validate(host, currentUserId, "파티"));
    }

    private List<Party.PartyStatus> resolveMyHistoryStatuses(String group) {
        String normalizedGroup = group == null || group.isBlank()
                ? "all"
                : group.trim().toLowerCase(Locale.ROOT);

        return switch (normalizedGroup) {
            case "all" -> null;
            case "completed" -> List.of(Party.PartyStatus.COMPLETED, Party.PartyStatus.CHECKED_IN);
            case "ongoing" -> List.of(Party.PartyStatus.PENDING, Party.PartyStatus.MATCHED);
            default -> throw new BadRequestBusinessException(
                    "INVALID_MATE_HISTORY_GROUP",
                    "지원되지 않는 메이트 내역 그룹입니다.");
        };
    }

    private long elapsedNanos(long startedAtNanos) {
        return System.nanoTime() - startedAtNanos;
    }

    private String normalizeSearchQuery(String searchQuery) {
        if (searchQuery == null) {
            return "";
        }
        return searchQuery.trim();
    }
}
