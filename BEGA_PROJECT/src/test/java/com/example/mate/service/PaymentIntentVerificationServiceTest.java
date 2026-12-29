package com.example.mate.service;

import com.example.common.jobs.JobSubmissionGateway;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentIntentReconciliationEvent;
import com.example.mate.entity.PaymentIntentReconciliationEvent.EventType;
import com.example.mate.exception.TossPaymentException;
import com.example.mate.repository.PaymentIntentReconciliationEventRepository;
import com.example.mate.repository.PaymentIntentRepository;
import com.example.mate.service.PaymentIntentService.ProviderVerificationTarget;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PaymentIntentVerificationServiceTest {

    @Mock
    private PaymentIntentRepository paymentIntentRepository;
    @Mock
    private PaymentIntentReconciliationEventRepository reconciliationEventRepository;
    @Mock
    private JobSubmissionGateway jobScheduler;

    private PaymentIntentVerificationService service;

    @BeforeEach
    void setUp() {
        service = new PaymentIntentVerificationService(
                paymentIntentRepository,
                reconciliationEventRepository,
                jobScheduler);
    }

    @Test
    void quarantineUnverifiedConfirmation_rejectsNonPreparedIntent() {
        PaymentIntent intent = PaymentIntent.builder()
                .id(1L)
                .status(PaymentIntent.IntentStatus.CONFIRMED)
                .failureCode("CONFIRM_REQUESTED")
                .build();

        assertThatThrownBy(() -> service.quarantineUnverifiedConfirmation(intent, "pk_req", null))
                .isInstanceOf(TossPaymentException.class)
                .extracting("code")
                .isEqualTo("PAYMENT_INTENT_RECONCILIATION_STATE_CHANGED");
    }

    @Test
    void quarantineUnverifiedConfirmation_persistsMismatchHoldAndTruncatesEvidence() {
        PaymentIntent intent = PaymentIntent.builder()
                .id(2L)
                .status(PaymentIntent.IntentStatus.PREPARED)
                .failureCode("CONFIRM_REQUESTED")
                .build();
        TossPaymentDTO.ConfirmResponse response = new TossPaymentDTO.ConfirmResponse(
                "k".repeat(201), "o".repeat(101), "s".repeat(31), 20000, null);

        service.quarantineUnverifiedConfirmation(intent, "pk_req", response);

        assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED);
        assertThat(intent.getFailureCode()).isEqualTo("PROVIDER_IDENTITY_MISMATCH");
        verify(paymentIntentRepository).saveAndFlush(intent);
        PaymentIntentReconciliationEvent event = savedEvent();
        assertThat(event.getPaymentIntentId()).isEqualTo(2L);
        assertThat(event.getEventType()).isEqualTo(EventType.IDENTITY_MISMATCH_HOLD);
        assertThat(event.getRequestedPaymentKey()).isEqualTo("pk_req");
        assertThat(event.getCandidatePaymentKey()).isEqualTo("k".repeat(197) + "...");
        assertThat(event.getCandidateOrderId()).isEqualTo("o".repeat(97) + "...");
        assertThat(event.getCandidateStatus()).isEqualTo("s".repeat(27) + "...");
        assertThat(event.getCandidateAmount()).isEqualTo(20000);
    }

    @Test
    void recordProviderVerification_bindsExactCompletedPayment() {
        PaymentIntent intent = PaymentIntent.builder()
                .id(3L)
                .orderId("ORDER-OK")
                .expectedAmount(30000)
                .status(PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED)
                .failureCode("PROVIDER_IDENTITY_MISMATCH")
                .build();
        PaymentIntentReconciliationEvent hold = PaymentIntentReconciliationEvent.builder()
                .paymentIntentId(3L)
                .eventType(EventType.IDENTITY_MISMATCH_HOLD)
                .requestedPaymentKey("pk_ok")
                .build();
        ProviderVerificationTarget target = new ProviderVerificationTarget(
                3L, "pk_ok", "ORDER-OK", 30000, false);
        TossPaymentDTO.ConfirmResponse providerPayment = new TossPaymentDTO.ConfirmResponse(
                "pk_ok", "ORDER-OK", "DONE", 30000, null);

        given(paymentIntentRepository.findByIdForUpdate(3L)).willReturn(Optional.of(intent));
        given(reconciliationEventRepository.findByPaymentIntentIdOrderByCreatedAtAscIdAsc(3L))
                .willReturn(List.of(hold));

        ProviderVerificationTarget result = service.recordProviderVerification(target, 99L, providerPayment, false);

        assertThat(result.alreadyVerified()).isTrue();
        assertThat(intent.getPaymentKey()).isEqualTo("pk_ok");
        assertThat(intent.getFailureCode()).isEqualTo("VERIFIED_PAYMENT_PENDING_APPLICATION");
        verify(paymentIntentRepository).saveAndFlush(intent);
        PaymentIntentReconciliationEvent event = savedEvent();
        assertThat(event.getEventType()).isEqualTo(EventType.VERIFIED_PAYMENT_BOUND);
        assertThat(event.getVerifiedPaymentKey()).isEqualTo("pk_ok");
        assertThat(event.getVerifiedOrderId()).isEqualTo("ORDER-OK");
        assertThat(event.getVerifiedAmount()).isEqualTo(30000);
        assertThat(event.getVerifiedStatus()).isEqualTo("DONE");
        assertThat(event.getRecordedBy()).isEqualTo(99L);
    }

    private PaymentIntentReconciliationEvent savedEvent() {
        ArgumentCaptor<PaymentIntentReconciliationEvent> captor =
                ArgumentCaptor.forClass(PaymentIntentReconciliationEvent.class);
        verify(reconciliationEventRepository).save(captor.capture());
        return captor.getValue();
    }
}
