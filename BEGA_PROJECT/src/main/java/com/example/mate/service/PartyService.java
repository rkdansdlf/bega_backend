package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserProviderRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.common.exception.AuthenticationRequiredException;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InvalidAuthorException;
import com.example.common.exception.UserNotFoundException;
import com.example.homepage.FeaturedMateCardDto;
import com.example.kbo.dto.TicketInfo;
import com.example.kbo.service.TicketVerificationTokenStore;
import com.example.mate.dto.PartyDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.exception.PartyFullException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.kbo.util.TicketTeamNormalizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.beans.factory.annotation.Value;

import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

@Service
@lombok.extern.slf4j.Slf4j
public class PartyService {

    private final PartyRepository partyRepository;
    private final UserRepository userRepository;
    private final PartyApplicationRepository applicationRepository;
    private final PartyMapper partyMapper;
    private final UserProviderRepository userProviderRepository;
    private final TicketVerificationTokenStore ticketVerificationTokenStore;
    private final PartyQueryService partyQueryService;
    private final PartyUserDeletionService partyUserDeletionService;

    @Value("${mate.auth.require-social-verification:true}")
    private boolean requireSocialVerification;

    public PartyService(
            PartyRepository partyRepository,
            UserRepository userRepository,
            PartyApplicationRepository applicationRepository,
            PartyMapper partyMapper,
            PartyFavoriteService partyFavoriteService,
            UserProviderRepository userProviderRepository,
            PublicVisibilityVerifier publicVisibilityVerifier,
            TicketVerificationTokenStore ticketVerificationTokenStore,
            com.example.notification.service.NotificationService notificationService,
            MateHistoryMetricsService mateHistoryMetricsService) {
        this(partyRepository,
                userRepository,
                applicationRepository,
                partyMapper,
                partyFavoriteService,
                userProviderRepository,
                publicVisibilityVerifier,
                ticketVerificationTokenStore,
                notificationService,
                mateHistoryMetricsService,
                null,
                null);
    }

    @Autowired
    public PartyService(
            PartyRepository partyRepository,
            UserRepository userRepository,
            PartyApplicationRepository applicationRepository,
            PartyMapper partyMapper,
            PartyFavoriteService partyFavoriteService,
            UserProviderRepository userProviderRepository,
            PublicVisibilityVerifier publicVisibilityVerifier,
            TicketVerificationTokenStore ticketVerificationTokenStore,
            com.example.notification.service.NotificationService notificationService,
            MateHistoryMetricsService mateHistoryMetricsService,
            @Nullable PartyQueryService partyQueryService,
            @Nullable PartyUserDeletionService partyUserDeletionService) {
        this.partyRepository = partyRepository;
        this.userRepository = userRepository;
        this.applicationRepository = applicationRepository;
        this.partyMapper = partyMapper;
        this.userProviderRepository = userProviderRepository;
        this.ticketVerificationTokenStore = ticketVerificationTokenStore;
        this.partyQueryService = partyQueryService != null
                ? partyQueryService
                : new PartyQueryService(
                        partyRepository,
                        userRepository,
                        applicationRepository,
                        partyMapper,
                        partyFavoriteService,
                        publicVisibilityVerifier,
                        mateHistoryMetricsService);
        this.partyUserDeletionService = partyUserDeletionService != null
                ? partyUserDeletionService
                : new PartyUserDeletionService(
                        partyRepository,
                        applicationRepository,
                        notificationService);
    }

    @Transactional
    public PartyDTO.Response createParty(PartyDTO.@NonNull Request request, Principal principal) {
        return createParty(request, getUserIdFromPrincipal(principal));
    }

    @Transactional
    public PartyDTO.Response createParty(PartyDTO.@NonNull Request request, @NonNull Long hostId) {
        UserEntity hostUser = userRepository.findById(hostId)
                .orElseThrow(() -> new UserNotFoundException(hostId));
        boolean socialVerified = isSocialVerified(hostId);

        // 본인인증(소셜 연동) 여부 확인
        if (requireSocialVerification && !socialVerified) {
            throw new com.example.common.exception.IdentityVerificationRequiredException(
                    "메이트를 생성하려면 카카오 또는 네이버 계정 연동이 필요합니다.");
        }

        // 사용자 정보에서 profileImageUrl, favoriteTeam 가져오기
        String hostProfileImageUrl = hostUser.getProfileImageUrl();
        if (hostProfileImageUrl != null && partyMapper.isLegacyOrInvalidProfileValue(hostProfileImageUrl)) {
            hostProfileImageUrl = null;
        }
        String hostFavoriteTeam = hostUser.getFavoriteTeamId();
        String hostName = hostUser.getName();
        Party.BadgeType hostBadge = resolveHostBadge(hostId, socialVerified);
        MateContentPolicyValidator.validatePartyDescription(request.getDescription());
        TicketInfo verifiedTicket = consumeAndValidateTicketToken(request);
        Party.CheeringSide cheeringSide = Objects.requireNonNull(request.getCheeringSide());
        String normalizedHomeTeam = normalizeTeamCode(request.getHomeTeam());
        String normalizedAwayTeam = normalizeTeamCode(request.getAwayTeam());
        String resolvedTeamId = resolveTeamId(cheeringSide, normalizedHomeTeam, normalizedAwayTeam);

        Party party = Party.builder()
                .hostId(hostId)
                .hostName(hostName)
                .hostProfileImageUrl(hostProfileImageUrl)
                .hostFavoriteTeam(hostFavoriteTeam)
                .hostBadge(hostBadge)
                .teamId(resolvedTeamId)
                .cheeringSide(cheeringSide)
                .gameDate(request.getGameDate())
                .gameTime(request.getGameTime())
                .stadium(request.getStadium())
                .homeTeam(normalizedHomeTeam)
                .awayTeam(normalizedAwayTeam)
                .section(request.getSection())
                .seatDetail(request.getSeatDetail())
                .maxParticipants(request.getMaxParticipants())
                .currentParticipants(1) // 호스트 포함
                .description(request.getDescription())
                .searchText(buildSearchText(
                        request.getStadium(),
                        normalizedHomeTeam,
                        normalizedAwayTeam,
                        request.getSection(),
                        request.getSeatDetail(),
                        hostName,
                        request.getDescription()))
                .ticketVerified(verifiedTicket != null)
                .ticketImageUrl(null)
                .ticketPrice(request.getTicketPrice())
                .reservationDepositAmount(request.getReservationDepositAmount())
                .reservationNumber(request.getReservationNumber())
                .status(Party.PartyStatus.PENDING)
                .build();

        Party savedParty = partyRepository.save(party);

        return Objects.requireNonNull(partyMapper.toResponse(savedParty));
    }

    // 모든 파티 조회 (검색 및 필터링 통합)
    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getAllParties(String teamId, String stadium, LocalDate gameDate,
            String searchQuery,
            Pageable pageable, Party.PartyStatus status, Long currentUserId) {
        return partyQueryService.getAllParties(teamId, stadium, gameDate, searchQuery, pageable, status, currentUserId);
    }

    // 파티 ID로 조회
    @Transactional(readOnly = true)
    public PartyDTO.PublicResponse getPartyById(@NonNull Long id, Long currentUserId) {
        return partyQueryService.getPartyById(id, currentUserId);
    }

    // 상태별 파티 조회
    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getPartiesByStatus(
            Party.PartyStatus status,
            Long currentUserId,
            Pageable pageable) {
        return partyQueryService.getPartiesByStatus(status, currentUserId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getPartiesByHostHandle(
            String handle,
            Long currentUserId,
            Pageable pageable) {
        return partyQueryService.getPartiesByHostHandle(handle, currentUserId, pageable);
    }

    // 검색
    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> searchParties(String query, Long currentUserId, Pageable pageable) {
        return partyQueryService.searchParties(query, currentUserId, pageable);
    }

    // 경기 날짜 이후 파티 조회
    @Transactional(readOnly = true)
    public Page<PartyDTO.PublicResponse> getUpcomingParties(Long currentUserId, Pageable pageable) {
        return partyQueryService.getUpcomingParties(currentUserId, pageable);
    }

    @Transactional(readOnly = true)
    public List<FeaturedMateCardDto> getFeaturedMateCards(LocalDate baseDate, int limit) {
        return partyQueryService.getFeaturedMateCards(baseDate, limit);
    }

    // 파티 업데이트
    @Transactional
    public PartyDTO.Response updateParty(@NonNull Long id, PartyDTO.@NonNull UpdateRequest request,
            Principal principal) {
        return updateParty(id, request, getUserIdFromPrincipal(principal));
    }

    @Transactional
    public PartyDTO.Response updateParty(@NonNull Long id, PartyDTO.@NonNull UpdateRequest request,
            @NonNull Long requesterId) {
        Party party = partyRepository.findByIdAndHostIdForUpdate(id, requesterId)
                .orElseThrow(() -> new PartyNotFoundException(id));

        boolean hasApprovedApplications = applicationRepository.countByPartyIdAndIsApprovedTrue(id) > 0;
        Party.PartyStatus originalStatus = party.getStatus();
        boolean sellingConversionRequested = request.getStatus() == Party.PartyStatus.SELLING;

        validateHostStatusChange(originalStatus, request.getStatus());

        if (request.getDescription() != null) {
            MateContentPolicyValidator.validatePartyDescription(request.getDescription());
            party.setDescription(request.getDescription());
        }

        if (sellingConversionRequested) {
            validateSellingConversionRequest(party, request, hasApprovedApplications, originalStatus);
            party.setStatus(Party.PartyStatus.SELLING);
            party.setPrice(request.getPrice());
            if (request.getTicketPrice() != null) {
                party.setTicketPrice(request.getTicketPrice());
            }
        } else {
            if (request.getStatus() != null) {
                party.setStatus(request.getStatus());
            }

            // price, section, maxParticipants, ticketPrice는 PENDING 상태이고 승인된 신청이 없을 때만 변경
            // 가능
            if (party.getStatus() == Party.PartyStatus.PENDING && !hasApprovedApplications) {
                if (request.getPrice() != null) {
                    party.setPrice(request.getPrice());
                }
                if (request.getSection() != null) {
                    party.setSection(request.getSection());
                }
                if (request.getSeatDetail() != null) {
                    party.setSeatDetail(request.getSeatDetail());
                }
                if (request.getMaxParticipants() != null) {
                    if (request.getMaxParticipants() < party.getCurrentParticipants()) {
                        throw new InvalidApplicationStatusException(
                                "최대 참여 인원은 현재 참여 인원(" + party.getCurrentParticipants() + "명) 이상이어야 합니다.");
                    }
                    party.setMaxParticipants(request.getMaxParticipants());
                }
                if (request.getTicketPrice() != null) {
                    party.setTicketPrice(request.getTicketPrice());
                }
                if (request.getReservationDepositAmount() != null) {
                    party.setReservationDepositAmount(request.getReservationDepositAmount());
                }
            } else if (request.getPrice() != null || request.getSection() != null
                    || request.getSeatDetail() != null
                    || request.getMaxParticipants() != null
                    || request.getTicketPrice() != null
                    || request.getReservationDepositAmount() != null) {
                throw new InvalidApplicationStatusException(
                        "승인된 참여자가 있거나 모집 중 상태가 아닌 경우 가격/예약금/좌석/인원을 변경할 수 없습니다.");
            }
        }

        party.setSearchText(buildSearchText(
                party.getStadium(),
                party.getHomeTeam(),
                party.getAwayTeam(),
                party.getSection(),
                party.getSeatDetail(),
                party.getHostName(),
                party.getDescription()));

        Party updatedParty = partyRepository.save(party);
        return Objects.requireNonNull(partyMapper.toResponse(updatedParty));
    }

    private void validateSellingConversionRequest(
            Party party,
            PartyDTO.UpdateRequest request,
            boolean hasApprovedApplications,
            Party.PartyStatus originalStatus) {
        if (originalStatus != Party.PartyStatus.PENDING && originalStatus != Party.PartyStatus.FAILED) {
            throw new InvalidApplicationStatusException(
                    "판매 전환은 모집 중(PENDING) 또는 실패(FAILED) 상태에서만 가능합니다.");
        }
        if (hasApprovedApplications) {
            throw new InvalidApplicationStatusException("승인된 참여자가 있는 파티는 판매 전환할 수 없습니다.");
        }
        if (request.getPrice() == null) {
            throw new InvalidApplicationStatusException("판매 전환 시 price는 필수입니다.");
        }
        if (request.getPrice() < 100) {
            throw new InvalidApplicationStatusException("판매 가격은 최소 100원 이상이어야 합니다.");
        }
        if (request.getSection() != null || request.getSeatDetail() != null || request.getMaxParticipants() != null
                || request.getReservationDepositAmount() != null) {
            throw new InvalidApplicationStatusException("판매 전환 요청에서는 좌석/인원/예약금 변경을 함께 요청할 수 없습니다.");
        }
    }

    private void validateHostStatusChange(
            Party.PartyStatus originalStatus,
            Party.PartyStatus requestedStatus) {
        if (requestedStatus == null || requestedStatus == originalStatus
                || requestedStatus == Party.PartyStatus.SELLING) {
            return;
        }

        throw new InvalidApplicationStatusException(
                "파티 상태는 승인·체크인·수명주기 처리에서만 변경할 수 있습니다.");
    }

    // 파티 참여 인원 증가
    @Transactional
    public PartyDTO.Response incrementParticipants(@NonNull Long id) {
        Party party = partyRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new PartyNotFoundException(id));

        if (party.getCurrentParticipants() >= party.getMaxParticipants()) {
            throw new PartyFullException(id);
        }

        party.setCurrentParticipants(party.getCurrentParticipants() + 1);

        // 파티가 가득 차면 매칭 성공으로 변경
        if (party.getCurrentParticipants().equals(party.getMaxParticipants())) {
            party.setStatus(Party.PartyStatus.MATCHED);
        }

        Party updatedParty = partyRepository.save(party);
        return Objects.requireNonNull(partyMapper.toResponse(updatedParty));
    }

    // 파티 참여 인원 감소
    @Transactional
    public PartyDTO.Response decrementParticipants(@NonNull Long id) {
        Party party = partyRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new PartyNotFoundException(id));

        if (party.getCurrentParticipants() <= 1) {
            throw new InvalidApplicationStatusException("호스트는 파티를 떠날 수 없습니다.");
        }

        party.setCurrentParticipants(party.getCurrentParticipants() - 1);
        if (party.getStatus() == Party.PartyStatus.MATCHED) {
            party.setStatus(Party.PartyStatus.PENDING);
        }

        Party updatedParty = partyRepository.save(party);
        return Objects.requireNonNull(partyMapper.toResponse(updatedParty));
    }

    @Transactional
    public void deleteParty(@NonNull Long id, Principal principal) {
        deleteParty(id, getUserIdFromPrincipal(principal));
    }

    @Transactional
    public void deleteParty(@NonNull Long id, @NonNull Long requesterId) {
        Party party = partyRepository.findByIdAndHostIdForUpdate(id, requesterId)
                .orElseThrow(() -> new PartyNotFoundException(id));

        // 이미 매칭된 파티는 삭제 불가
        if (party.getStatus() == Party.PartyStatus.MATCHED ||
                party.getStatus() == Party.PartyStatus.CHECKED_IN ||
                party.getStatus() == Party.PartyStatus.COMPLETED) {
            throw new InvalidApplicationStatusException("진행 중이거나 완료된 파티는 삭제할 수 없습니다.");
        }

        // 승인된 신청자가 있는지 확인
        List<PartyApplication> approvedApplications = applicationRepository.findByPartyIdAndIsApprovedTrue(id);

        if (!approvedApplications.isEmpty()) {
            throw new InvalidApplicationStatusException(
                    "승인된 참여자가 있는 파티는 삭제할 수 없습니다. 참여자가 취소하거나 거절 후 삭제해주세요.");
        }

        // 대기 중인 신청들은 함께 삭제
        List<PartyApplication> applicationsToDelete = applicationRepository.findByPartyId(id);
        boolean hasPaidApplication = applicationsToDelete != null && applicationsToDelete.stream()
                .anyMatch(application -> Boolean.TRUE.equals(application.getIsPaid()));
        if (hasPaidApplication) {
            throw new InvalidApplicationStatusException(
                    "결제된 신청이 있는 파티는 삭제할 수 없습니다. 신청을 취소하거나 환불한 뒤 다시 시도해주세요.");
        }
        if (applicationsToDelete != null) {
            applicationRepository.deleteAll(applicationsToDelete);
        }

        partyRepository.delete(party);
    }

    // 사용자가 참여한 모든 파티 조회 (호스트 + 참여자)
    @Transactional(readOnly = true)
    public List<PartyDTO.Response> getMyParties(Principal principal) {
        return getMyParties(getUserIdFromPrincipal(principal));
    }

    @Transactional(readOnly = true)
    public Page<PartyDTO.HistoryResponse> getMyPartyHistory(Long userId, String group, Pageable pageable) {
        return partyQueryService.getMyPartyHistory(userId, group, pageable);
    }

    @Transactional(readOnly = true)
    public List<PartyDTO.Response> getMyParties(Long userId) {
        return partyQueryService.getMyParties(userId);
    }

    /**
     * 사용자 계정 삭제 시 cascade cleanup 처리
     */
    @Transactional
    public void handleUserDeletion(Long userId) {
        partyUserDeletionService.handleUserDeletion(userId);
    }

    private TicketInfo consumeAndValidateTicketToken(PartyDTO.Request request) {
        String token = request.getVerificationToken();
        if (token == null || token.isBlank()) {
            throw new BadRequestBusinessException("MATE_TICKET_VERIFICATION_REQUIRED", "예매내역 인증이 필요합니다.");
        }

        TicketInfo ticketInfo = ticketVerificationTokenStore.consumeToken(token);
        if (ticketInfo == null) {
            throw new BadRequestBusinessException("MATE_TICKET_VERIFICATION_FAILED", "유효하지 않거나 만료된 예매 인증 정보입니다.");
        }

        if (!validateTicketMatch(ticketInfo, request)) {
            throw new BadRequestBusinessException("MATE_TICKET_VERIFICATION_FAILED", "예매내역 인증 정보가 현재 경기와 일치하지 않습니다.");
        }

        return ticketInfo;
    }

    private boolean validateTicketMatch(TicketInfo ticketInfo, PartyDTO.Request request) {
        if (ticketInfo == null || request == null || request.getGameDate() == null) {
            return false;
        }

        boolean dateMatch = false;
        try {
            if (ticketInfo.getDate() != null && !ticketInfo.getDate().isBlank()) {
                if (ticketInfo.getDate().equals(request.getGameDate().toString())) {
                    dateMatch = true;
                } else {
                    LocalDate ticketDate = LocalDate.parse(ticketInfo.getDate());
                    dateMatch = ticketDate.isEqual(request.getGameDate());
                }
            }
        } catch (Exception e) {
            log.warn("[PartyCreate] Ticket date parsing failed: {}", ticketInfo.getDate());
        }

        if (!dateMatch) {
            return false;
        }

        if (ticketInfo.getStadium() != null && !ticketInfo.getStadium().isBlank()
                && request.getStadium() != null && !request.getStadium().isBlank()) {
            String ticketStadium = ticketInfo.getStadium().trim();
            String requestStadium = request.getStadium().trim();
            boolean stadiumMatch = ticketStadium.equalsIgnoreCase(requestStadium)
                    || ticketStadium.contains(requestStadium)
                    || requestStadium.contains(ticketStadium);
            if (!stadiumMatch) {
                return false;
            }
        }

        String normalizedTicketHome = TicketTeamNormalizer.normalize(ticketInfo.getHomeTeam());
        String normalizedTicketAway = TicketTeamNormalizer.normalize(ticketInfo.getAwayTeam());
        String normalizedRequestHome = TicketTeamNormalizer.normalize(request.getHomeTeam());
        String normalizedRequestAway = TicketTeamNormalizer.normalize(request.getAwayTeam());
        return normalizedTicketHome != null
                && normalizedTicketAway != null
                && normalizedTicketHome.equalsIgnoreCase(normalizedRequestHome)
                && normalizedTicketAway.equalsIgnoreCase(normalizedRequestAway);
    }

    private String normalizeTeamCode(String teamCode) {
        if (teamCode == null) {
            return null;
        }
        String normalized = TeamCodeNormalizer.normalize(teamCode);
        return normalized == null || normalized.isBlank() ? teamCode : normalized;
    }

    private String resolveTeamId(Party.CheeringSide cheeringSide, String homeTeam, String awayTeam) {
        return switch (cheeringSide) {
            case HOME -> homeTeam;
            case AWAY -> awayTeam;
            case NEUTRAL -> "NEUTRAL";
        };
    }

    private String buildSearchText(
            String stadium,
            String homeTeam,
            String awayTeam,
            String section,
            String seatDetail,
            String hostName,
            String description) {
        return String.join(" ",
                normalizedSearchToken(stadium),
                normalizedSearchToken(homeTeam),
                normalizedSearchToken(awayTeam),
                normalizedSearchToken(section),
                normalizedSearchToken(seatDetail),
                normalizedSearchToken(hostName),
                normalizedSearchToken(description)).trim();
    }

    private String normalizedSearchToken(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private Long getUserIdFromPrincipal(Principal principal) {
        if (principal == null) {
            throw new AuthenticationRequiredException("인증 정보가 없습니다.");
        }
        String principalName = principal.getName();

        if (principalName == null || principalName.isBlank()) {
            throw new AuthenticationRequiredException("인증 정보가 없습니다.");
        }

        // 1) 신규 인증 구조(일반적으로 userId)를 우선 처리
        try {
            Long principalId = Long.valueOf(principalName);
            return userRepository.findById(principalId)
                    .map(UserEntity::getId)
                    .orElseGet(() ->
                    // 2) 기존 구조(이메일) 호환 - 숫자로 보이지만 ID가 아닌 경우
                    userRepository.findByEmail(principalName)
                            .map(UserEntity::getId)
                            .orElseThrow(() -> new InvalidAuthorException("사용자를 찾을 수 없습니다.")));
        } catch (NumberFormatException e) {
            // 2) 기존 구조(이메일) 호환
            return userRepository.findByEmail(principalName)
                    .map(UserEntity::getId)
                    .orElseThrow(() -> new InvalidAuthorException("사용자를 찾을 수 없습니다."));
        }
    }

    private boolean isSocialVerified(Long userId) {
        return userProviderRepository.findByUserId(userId).stream()
                .anyMatch(provider -> "kakao".equalsIgnoreCase(provider.getProvider())
                        || "naver".equalsIgnoreCase(provider.getProvider()));
    }

    private Party.BadgeType resolveHostBadge(Long userId, boolean socialVerified) {
        int checkedInPartyCount = applicationRepository.countCheckedInPartiesByUserId(userId);
        if (checkedInPartyCount >= 3) {
            return Party.BadgeType.TRUSTED;
        }
        if (socialVerified) {
            return Party.BadgeType.VERIFIED;
        }
        return Party.BadgeType.NEW;
    }

}
