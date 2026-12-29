package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.mate.dto.PendingReviewReminderDto;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PartyReview;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class PendingReviewReminderService {

    private static final List<Party.PartyStatus> COMPLETED_STATUSES = List.of(Party.PartyStatus.COMPLETED);
    private static final int DEFAULT_LIMIT = 5;
    private static final int MAX_LIMIT = 10;

    private final PartyRepository partyRepository;
    private final PartyApplicationRepository partyApplicationRepository;
    private final PartyReviewRepository partyReviewRepository;
    private final UserRepository userRepository;

    @Transactional(readOnly = true)
    public PendingReviewReminderDto getPendingReviews(Long userId, Integer requestedLimit) {
        int limit = resolveLimit(requestedLimit);

        List<PartyApplication> approvedParticipantApps =
                partyApplicationRepository.findApprovedByApplicantIdAndPartyStatusIn(userId, COMPLETED_STATUSES);
        List<Party> hostedCompletedParties =
                partyRepository.findByHostIdAndStatusIn(userId, COMPLETED_STATUSES);

        Set<Long> participantPartyIds = approvedParticipantApps.stream()
                .map(PartyApplication::getPartyId)
                .filter(id -> id != null)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<Long, Party> participantPartyMap = participantPartyIds.isEmpty()
                ? Map.of()
                : partyRepository.findByIdIn(participantPartyIds).stream()
                        .filter(party -> party.getStatus() == Party.PartyStatus.COMPLETED)
                        .collect(Collectors.toMap(Party::getId, Function.identity(), (a, b) -> a));

        List<Long> hostedPartyIds = hostedCompletedParties.stream()
                .map(Party::getId)
                .filter(id -> id != null)
                .toList();

        List<PartyApplication> hostedApprovedApps = hostedPartyIds.isEmpty()
                ? List.of()
                : partyApplicationRepository.findByPartyIdInAndIsApprovedTrue(hostedPartyIds);

        Set<String> alreadyReviewedKeys = new HashSet<>();
        for (PartyReview review : partyReviewRepository.findByReviewerIdOrRevieweeId(userId, userId)) {
            if (userId.equals(review.getReviewerId())
                    && review.getPartyId() != null
                    && review.getRevieweeId() != null) {
                alreadyReviewedKeys.add(reviewKey(review.getPartyId(), review.getRevieweeId()));
            }
        }

        List<Candidate> candidates = new ArrayList<>();
        Set<String> seenCandidateKeys = new HashSet<>();
        Set<Long> revieweeIds = new LinkedHashSet<>();

        for (PartyApplication app : approvedParticipantApps) {
            Party party = participantPartyMap.get(app.getPartyId());
            if (party == null || party.getHostId() == null || userId.equals(party.getHostId())) {
                continue;
            }
            String key = reviewKey(party.getId(), party.getHostId());
            if (alreadyReviewedKeys.contains(key) || !seenCandidateKeys.add(key)) {
                continue;
            }
            candidates.add(new Candidate(party, party.getHostId(), "HOST", "PARTICIPANT"));
            revieweeIds.add(party.getHostId());
        }

        Map<Long, Party> hostedPartyMap = hostedCompletedParties.stream()
                .collect(Collectors.toMap(Party::getId, Function.identity(), (a, b) -> a));
        for (PartyApplication app : hostedApprovedApps) {
            Party party = hostedPartyMap.get(app.getPartyId());
            if (party == null || app.getApplicantId() == null || userId.equals(app.getApplicantId())) {
                continue;
            }
            String key = reviewKey(party.getId(), app.getApplicantId());
            if (alreadyReviewedKeys.contains(key) || !seenCandidateKeys.add(key)) {
                continue;
            }
            candidates.add(new Candidate(party, app.getApplicantId(), "PARTICIPANT", "HOST"));
            revieweeIds.add(app.getApplicantId());
        }

        if (candidates.isEmpty()) {
            return new PendingReviewReminderDto(0, List.of());
        }

        Map<Long, UserEntity> userMap = new HashMap<>();
        for (UserEntity user : userRepository.findAllById(revieweeIds)) {
            if (user.getId() != null) {
                userMap.put(user.getId(), user);
            }
        }

        List<PendingReviewReminderDto.PendingReviewItem> resolved = new ArrayList<>();
        for (Candidate candidate : candidates) {
            UserEntity reviewee = userMap.get(candidate.revieweeId());
            if (reviewee == null || reviewee.getHandle() == null || reviewee.getHandle().isBlank()) {
                continue;
            }
            Party party = candidate.party();
            String displayName = (reviewee.getName() != null && !reviewee.getName().isBlank())
                    ? reviewee.getName()
                    : reviewee.getHandle();
            resolved.add(new PendingReviewReminderDto.PendingReviewItem(
                    party.getId(),
                    party.getStadium(),
                    party.getGameDate(),
                    party.getHomeTeam(),
                    party.getAwayTeam(),
                    party.getSection(),
                    reviewee.getHandle(),
                    displayName,
                    candidate.revieweeRole(),
                    candidate.myRole()
            ));
        }

        resolved.sort(Comparator
                .comparing(
                        PendingReviewReminderDto.PendingReviewItem::gameDate,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(
                        PendingReviewReminderDto.PendingReviewItem::partyId,
                        Comparator.nullsLast(Comparator.reverseOrder())));

        int totalPendingCount = resolved.size();
        List<PendingReviewReminderDto.PendingReviewItem> limited = resolved.size() > limit
                ? List.copyOf(resolved.subList(0, limit))
                : List.copyOf(resolved);

        return new PendingReviewReminderDto(totalPendingCount, limited);
    }

    private int resolveLimit(Integer requestedLimit) {
        if (requestedLimit == null) {
            return DEFAULT_LIMIT;
        }
        return Math.max(1, Math.min(requestedLimit, MAX_LIMIT));
    }

    private String reviewKey(Long partyId, Long revieweeId) {
        return partyId + ":" + revieweeId;
    }

    private record Candidate(
            Party party,
            Long revieweeId,
            String revieweeRole,
            String myRole
    ) {}
}
