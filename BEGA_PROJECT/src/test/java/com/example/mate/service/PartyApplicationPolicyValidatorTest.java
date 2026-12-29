package com.example.mate.service;

import com.example.kbo.dto.TicketInfo;
import com.example.kbo.service.TicketVerificationTokenStore;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class PartyApplicationPolicyValidatorTest {

    @Mock
    private PartyApplicationRepository applicationRepository;
    @Mock
    private PartyReviewRepository partyReviewRepository;
    @Mock
    private TicketVerificationTokenStore ticketVerificationTokenStore;
    @Mock
    private MatePaymentModeService matePaymentModeService;

    private PartyApplicationPolicyValidator validator;

    @BeforeEach
    void setUp() {
        validator = new PartyApplicationPolicyValidator(
                applicationRepository,
                partyReviewRepository,
                ticketVerificationTokenStore,
                matePaymentModeService);
    }

    @Test
    void validatePartyStatusForApplication_blocksDirectFullPaymentWhenEnforced() {
        Party sellingParty = Party.builder().status(Party.PartyStatus.SELLING).build();
        given(matePaymentModeService.isDirectTrade()).willReturn(false);
        given(matePaymentModeService.isInAppPayment()).willReturn(true);

        assertThatThrownBy(() -> validator.validatePartyStatusForApplication(
                sellingParty, PartyApplication.PaymentType.FULL, null, true))
                .isInstanceOf(InvalidApplicationStatusException.class);
    }

    @Test
    void resolveApplicationPaymentSnapshot_usesSellingPriceInDirectTrade() {
        Party sellingParty = Party.builder()
                .status(Party.PartyStatus.SELLING)
                .price(28000)
                .build();
        given(matePaymentModeService.isDirectTrade()).willReturn(true);

        PartyApplicationPolicyValidator.ApplicationPaymentSnapshot snapshot =
                validator.resolveApplicationPaymentSnapshot(new PartyApplicationDTO.Request(), sellingParty);

        assertThat(snapshot.amount()).isEqualTo(28000);
        assertThat(snapshot.paymentType()).isEqualTo(PartyApplication.PaymentType.FULL);
    }

    @Test
    void validateTicketMatch_matchesNormalizedTeamsAndDate() {
        Party party = Party.builder()
                .gameDate(LocalDate.of(2026, 8, 20))
                .homeTeam("LG")
                .awayTeam("OB")
                .build();
        TicketInfo matching = TicketInfo.builder()
                .date("2026-08-20")
                .homeTeam("LG 트윈스")
                .awayTeam("두산 베어스")
                .build();
        TicketInfo wrongDate = TicketInfo.builder()
                .date("2026-08-21")
                .homeTeam("LG 트윈스")
                .awayTeam("두산 베어스")
                .build();

        assertThat(validator.validateTicketMatch(matching, party)).isTrue();
        assertThat(validator.validateTicketMatch(wrongDate, party)).isFalse();
    }

    @Test
    void resolveBadge_assignsVerifiedTrustedOrNew() {
        given(applicationRepository.countByApplicantIdAndIsApprovedTrue(2L)).willReturn(3L);
        given(applicationRepository.countByApplicantIdAndIsApprovedTrue(3L)).willReturn(1L);

        assertThat(validator.resolveBadge(1L, true)).isEqualTo(Party.BadgeType.VERIFIED);
        assertThat(validator.resolveBadge(2L, false)).isEqualTo(Party.BadgeType.TRUSTED);
        assertThat(validator.resolveBadge(3L, false)).isEqualTo(Party.BadgeType.NEW);
    }

    @Test
    void resolveUserRating_defaultsToFiveWhenNoReviewsExist() {
        given(partyReviewRepository.calculateAverageRating(10L)).willReturn(null);
        given(partyReviewRepository.calculateAverageRating(11L)).willReturn(4.6);

        assertThat(validator.resolveUserRating(10L)).isEqualTo(5.0);
        assertThat(validator.resolveUserRating(11L)).isEqualTo(4.6);
    }
}
