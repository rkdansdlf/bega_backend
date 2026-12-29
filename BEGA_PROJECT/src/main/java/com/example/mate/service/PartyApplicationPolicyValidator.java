package com.example.mate.service;

import com.example.kbo.dto.TicketInfo;
import com.example.kbo.service.TicketVerificationTokenStore;
import com.example.kbo.util.TicketTeamNormalizer;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PartyApplicationPolicyValidator {

    private final PartyApplicationRepository applicationRepository;
    private final PartyReviewRepository partyReviewRepository;
    private final TicketVerificationTokenStore ticketVerificationTokenStore;
    private final MatePaymentModeService matePaymentModeService;

    public void validatePartyStatusForApplication(
            Party party,
            PartyApplication.PaymentType requestedPaymentType,
            PartyApplication.PaymentType confirmedPaymentType,
            boolean sellingPaymentEnforced) {
        Party.PartyStatus partyStatus = party.getStatus();
        if (matePaymentModeService.isDirectTrade()) {
            if (partyStatus == Party.PartyStatus.PENDING || partyStatus == Party.PartyStatus.SELLING) {
                return;
            }
            throw new InvalidApplicationStatusException(
                    "모집 중이거나 판매 중인 파티만 신청할 수 있습니다.");
        }

        if (confirmedPaymentType == null
                && requestedPaymentType == PartyApplication.PaymentType.FULL
                && matePaymentModeService.isInAppPayment()
                && sellingPaymentEnforced) {
            throw new InvalidApplicationStatusException("전액 결제 신청은 결제 승인 API를 통해서만 생성할 수 있습니다.");
        }

        PartyApplication.PaymentType paymentType = confirmedPaymentType != null
                ? confirmedPaymentType
                : requestedPaymentType;
        boolean sellingFull = paymentType == PartyApplication.PaymentType.FULL;
        Party.PartyStatus requiredStatus = sellingFull
                ? Party.PartyStatus.SELLING
                : Party.PartyStatus.PENDING;
        if (partyStatus != requiredStatus) {
            throw new InvalidApplicationStatusException(sellingFull
                    ? "SELLING 상태 파티만 전액 결제를 진행할 수 있습니다."
                    : "모집 중인 파티만 예약금 결제를 진행할 수 있습니다.");
        }
    }

    public void validateFullPaymentPolicy(
            PartyApplicationDTO.Request request,
            Party party,
            boolean sellingPaymentEnforced) {
        if (request.getPaymentType() != PartyApplication.PaymentType.FULL) {
            return;
        }

        if (matePaymentModeService.isDirectTrade() && party.getStatus() != Party.PartyStatus.SELLING) {
            throw new InvalidApplicationStatusException("직거래 모드에서는 SELLING 상태에서만 전액 신청이 가능합니다.");
        }

        if (matePaymentModeService.isInAppPayment()) {
            if (sellingPaymentEnforced) {
                throw new InvalidApplicationStatusException("전액 결제 신청은 결제 승인 API를 통해서만 생성할 수 있습니다.");
            }
            return;
        }

        if (party.getStatus() != Party.PartyStatus.SELLING) {
            throw new InvalidApplicationStatusException("직거래 모드에서는 SELLING 상태에서만 전액 신청이 가능합니다.");
        }
    }

    public ApplicationPaymentSnapshot resolveApplicationPaymentSnapshot(
            PartyApplicationDTO.Request request,
            Party party) {
        if (!matePaymentModeService.isDirectTrade()) {
            return new ApplicationPaymentSnapshot(
                    request.getDepositAmount() != null ? request.getDepositAmount() : 0,
                    request.getPaymentType());
        }

        if (party.getStatus() == Party.PartyStatus.SELLING) {
            Integer sellingPrice = party.getPrice();
            if (sellingPrice == null || sellingPrice <= 0) {
                throw new InvalidApplicationStatusException("직거래 판매 파티의 거래 기준 금액이 올바르지 않습니다.");
            }
            return new ApplicationPaymentSnapshot(sellingPrice, PartyApplication.PaymentType.FULL);
        }

        Integer reservationDepositAmount = party.getReservationDepositAmount();
        Integer ticketPrice = party.getTicketPrice();
        int baselineAmount = reservationDepositAmount != null && reservationDepositAmount > 0
                ? reservationDepositAmount
                : (ticketPrice != null ? ticketPrice : 0);
        if (baselineAmount < 0) {
            throw new InvalidApplicationStatusException("직거래 파티의 티켓 가격이 올바르지 않습니다.");
        }
        return new ApplicationPaymentSnapshot(baselineAmount, PartyApplication.PaymentType.DEPOSIT);
    }

    public boolean consumeAndValidateTicketToken(
            PartyApplicationDTO.Request request,
            Party party,
            Long applicantId) {
        boolean isTicketVerified = false;
        String token = request.getVerificationToken();
        if (token == null || token.isBlank()) {
            return false;
        }

        TicketInfo ticketInfo = ticketVerificationTokenStore.consumeToken(token);
        if (ticketInfo != null) {
            isTicketVerified = validateTicketMatch(ticketInfo, party);
            if (!isTicketVerified) {
                log.warn("[Application] Ticket match failed for party={} applicant={}",
                        request.getPartyId(), applicantId);
            }
        } else {
            log.warn("[Application] Invalid/expired verification token for party={}", request.getPartyId());
        }
        return isTicketVerified;
    }

    /**
     * 서버 사이드 배지 결정.
     * - 티켓 인증 성공 → VERIFIED
     * - 과거 승인된 신청 3건 이상 → TRUSTED
     * - 그 외 → NEW
     */
    public Party.BadgeType resolveBadge(Long applicantId, boolean isTicketVerified) {
        if (isTicketVerified) {
            return Party.BadgeType.VERIFIED;
        }
        long approvedCount = applicationRepository.countByApplicantIdAndIsApprovedTrue(applicantId);
        if (approvedCount >= 3) {
            return Party.BadgeType.TRUSTED;
        }
        return Party.BadgeType.NEW;
    }

    public Double resolveUserRating(Long applicantId) {
        Double averageRating = partyReviewRepository.calculateAverageRating(applicantId);
        return averageRating != null ? averageRating : 5.0;
    }

    /**
     * OCR 결과와 파티 정보 매칭 검증.
     * TicketTeamNormalizer를 사용하여 팀 이름을 표준 teamId로 정규화 후 비교합니다.
     */
    public boolean validateTicketMatch(TicketInfo ticketInfo, Party party) {
        if (ticketInfo == null) {
            return false;
        }

        boolean dateMatch = false;
        try {
            if (ticketInfo.getDate() != null && !ticketInfo.getDate().isBlank()) {
                if (ticketInfo.getDate().equals(party.getGameDate().toString())) {
                    dateMatch = true;
                } else {
                    LocalDate ticketDate = LocalDate.parse(ticketInfo.getDate());
                    dateMatch = ticketDate.isEqual(party.getGameDate());
                }
            }
        } catch (Exception e) {
            log.warn("[TicketMatch] Date parsing failed for ticket date: {}", ticketInfo.getDate());
            if (ticketInfo.getDate() != null && ticketInfo.getDate().equals(party.getGameDate().toString())) {
                dateMatch = true;
            }
        }

        if (!dateMatch) {
            log.info("[TicketMatch] Date mismatch: ticket={} party={}",
                    ticketInfo.getDate(), party.getGameDate());
            return false;
        }

        String normalizedTicketHome = TicketTeamNormalizer.normalize(ticketInfo.getHomeTeam());
        String normalizedTicketAway = TicketTeamNormalizer.normalize(ticketInfo.getAwayTeam());
        String normalizedPartyHome = TicketTeamNormalizer.normalize(party.getHomeTeam());
        String normalizedPartyAway = TicketTeamNormalizer.normalize(party.getAwayTeam());

        boolean homeMatch = normalizedTicketHome != null && normalizedTicketHome.equalsIgnoreCase(normalizedPartyHome);
        boolean awayMatch = normalizedTicketAway != null && normalizedTicketAway.equalsIgnoreCase(normalizedPartyAway);

        if (!homeMatch || !awayMatch) {
            log.info("[TicketMatch] Team mismatch: ticket home={}/away={} vs party home={}/away={}",
                    normalizedTicketHome, normalizedTicketAway, normalizedPartyHome, normalizedPartyAway);
        }

        return homeMatch && awayMatch;
    }

    public record ApplicationPaymentSnapshot(
            Integer amount,
            PartyApplication.PaymentType paymentType) {
    }
}
