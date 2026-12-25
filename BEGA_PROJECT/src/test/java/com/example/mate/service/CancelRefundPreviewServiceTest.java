package com.example.mate.service;

import com.example.mate.dto.ApplicationCancelPreviewResponse;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.entity.SettlementStatus;
import com.example.mate.exception.UnauthorizedAccessException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PaymentTransactionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class CancelRefundPreviewServiceTest {

    @Mock
    private PartyApplicationRepository partyApplicationRepository;

    @Mock
    private PaymentTransactionRepository paymentTransactionRepository;

    private CancelPolicyService cancelPolicyService;
    private CancelRefundPreviewService previewService;

    @BeforeEach
    void setUp() {
        cancelPolicyService = new CancelPolicyService();
        ReflectionTestUtils.setField(cancelPolicyService, "feeRate", 0.10);
        previewService = new CancelRefundPreviewService(
                partyApplicationRepository,
                paymentTransactionRepository,
                cancelPolicyService);
    }

    @Test
    @DisplayName("미결제 신청은 NO_PAYMENT 미리보기를 반환한다")
    void previewUnpaidApplication() {
        PartyApplication app = PartyApplication.builder()
                .id(10L)
                .applicantId(100L)
                .isPaid(false)
                .depositAmount(20000)
                .build();
        given(partyApplicationRepository.findById(10L)).willReturn(Optional.of(app));

        ApplicationCancelPreviewResponse result = previewService.preview(10L, 100L);

        assertThat(result.paid()).isFalse();
        assertThat(result.refundAmount()).isZero();
        assertThat(result.feeCharged()).isZero();
        assertThat(result.refundPolicyApplied()).isEqualTo("NO_PAYMENT");
    }

    @Test
    @DisplayName("결제 완료 신청은 수수료 차감 부분환불 미리보기를 반환한다")
    void previewPaidBuyerChangedMind() {
        PartyApplication app = PartyApplication.builder()
                .id(11L)
                .applicantId(100L)
                .orderId("ORDER-11")
                .isPaid(true)
                .depositAmount(20000)
                .build();
        PaymentTransaction tx = PaymentTransaction.builder()
                .applicationId(11L)
                .orderId("ORDER-11")
                .grossAmount(20000)
                .paymentStatus(PaymentStatus.PAID)
                .settlementStatus(SettlementStatus.PENDING)
                .build();
        given(partyApplicationRepository.findById(11L)).willReturn(Optional.of(app));
        given(paymentTransactionRepository.findByOrderId("ORDER-11")).willReturn(Optional.of(tx));

        ApplicationCancelPreviewResponse result = previewService.preview(11L, 100L);

        assertThat(result.paid()).isTrue();
        assertThat(result.grossAmount()).isEqualTo(20000);
        assertThat(result.feeCharged()).isEqualTo(2000);
        assertThat(result.refundAmount()).isEqualTo(18000);
        assertThat(result.refundPolicyApplied()).isEqualTo("PARTIAL_REFUND_WITH_FEE");
    }

    @Test
    @DisplayName("접수된 환불 요청이 있으면 저장된 금액을 미리보기로 반환한다")
    void previewUsesPersistedCancellationIntent() {
        PartyApplication app = PartyApplication.builder()
                .id(12L)
                .applicantId(100L)
                .isPaid(true)
                .depositAmount(20000)
                .build();
        PaymentTransaction tx = PaymentTransaction.builder()
                .applicationId(12L)
                .grossAmount(20000)
                .paymentStatus(PaymentStatus.REFUND_REQUESTED)
                .cancellationRequestedAt(Instant.parse("2026-12-01T00:00:00Z"))
                .requestedRefundAmount(20000)
                .requestedFeeAmount(0)
                .cancelReasonType(CancelReasonType.SELLER_CHANGED_MIND)
                .refundPolicyApplied("FULL_REFUND")
                .build();
        given(partyApplicationRepository.findById(12L)).willReturn(Optional.of(app));
        given(paymentTransactionRepository.findByApplicationId(12L)).willReturn(Optional.of(tx));

        ApplicationCancelPreviewResponse result = previewService.preview(12L, 100L);

        assertThat(result.feeCharged()).isZero();
        assertThat(result.refundAmount()).isEqualTo(20000);
        assertThat(result.refundPolicyApplied()).isEqualTo("FULL_REFUND");
    }

    @Test
    @DisplayName("본인이 아닌 사용자의 환불 미리보기 조회는 거부된다")
    void previewRejectsOtherUser() {
        PartyApplication app = PartyApplication.builder()
                .id(13L)
                .applicantId(100L)
                .isPaid(true)
                .build();
        given(partyApplicationRepository.findById(13L)).willReturn(Optional.of(app));

        assertThatThrownBy(() -> previewService.preview(13L, 999L))
                .isInstanceOf(UnauthorizedAccessException.class);
    }
}
