package com.example.mate.service;

import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentFlowType;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.exception.TossPaymentException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class PaymentConfirmCompatibilityValidatorTest {

    @Mock
    private PartyApplicationService applicationService;
    @Mock
    private PaymentIntentService paymentIntentService;
    @Mock
    private PaymentTransactionService paymentTransactionService;

    private PaymentConfirmCompatibilityValidator validator;

    @BeforeEach
    void setUp() {
        validator = new PaymentConfirmCompatibilityValidator(
                applicationService,
                paymentIntentService,
                paymentTransactionService);
    }

    @Test
    void resolveRequestedPaymentType_infersFromFlowTypeWhenPaymentTypeOmitted() {
        TossPaymentDTO.ClientConfirmRequest fullRequest = TossPaymentDTO.ClientConfirmRequest.builder()
                .flowType(PaymentFlowType.SELLING_FULL)
                .build();
        TossPaymentDTO.ClientConfirmRequest depositRequest = TossPaymentDTO.ClientConfirmRequest.builder()
                .flowType(PaymentFlowType.DEPOSIT)
                .build();

        assertThat(validator.resolveRequestedPaymentType(fullRequest))
                .isEqualTo(PartyApplication.PaymentType.FULL);
        assertThat(validator.resolveRequestedPaymentType(depositRequest))
                .isEqualTo(PartyApplication.PaymentType.DEPOSIT);
    }

    @Test
    void validateIntentAndRequestCompatibility_rejectsMismatchedOrderId() {
        PaymentIntent intent = PaymentIntent.builder()
                .id(10L)
                .orderId("ORDER-SERVER-1")
                .partyId(1L)
                .paymentType(PartyApplication.PaymentType.DEPOSIT)
                .status(PaymentIntent.IntentStatus.PREPARED)
                .build();
        TossPaymentDTO.ClientConfirmRequest request = TossPaymentDTO.ClientConfirmRequest.builder()
                .intentId(10L)
                .orderId("ORDER-OTHER-2")
                .partyId(1L)
                .build();

        assertThatThrownBy(() -> validator.validateIntentAndRequestCompatibility(intent, request))
                .isInstanceOf(TossPaymentException.class)
                .extracting("code")
                .isEqualTo("PREPARED_ORDER_ID_MISMATCH");
    }

    @Test
    void validateTransactionCompatibilityWithExisting_rejectsCanceledTransaction() {
        String orderId = "ORDER-CLOSED-1";
        PaymentTransaction transaction = PaymentTransaction.builder()
                .orderId(orderId)
                .paymentKey("pk_123")
                .flowType(PaymentFlowType.DEPOSIT)
                .paymentStatus(PaymentStatus.CANCELED)
                .build();
        TossPaymentDTO.ClientConfirmRequest request = TossPaymentDTO.ClientConfirmRequest.builder()
                .orderId(orderId)
                .paymentKey("pk_123")
                .flowType(PaymentFlowType.DEPOSIT)
                .build();

        given(paymentTransactionService.findByOrderId(orderId)).willReturn(Optional.of(transaction));
        given(paymentIntentService.findIntentByOrderId(orderId)).willReturn(Optional.empty());

        assertThatThrownBy(() -> validator.validateTransactionCompatibilityWithExisting(orderId, request))
                .isInstanceOf(TossPaymentException.class)
                .extracting("code")
                .isEqualTo("PAYMENT_TRANSACTION_ALREADY_CLOSED");
    }

    @Test
    void isExactCompletedProviderPayment_requiresMatchingKeyOrderStatusAndAmount() {
        PaymentIntent intent = PaymentIntent.builder()
                .id(20L)
                .orderId("ORDER-OK-1")
                .expectedAmount(35000)
                .build();
        TossPaymentDTO.ConfirmResponse validResponse =
                new TossPaymentDTO.ConfirmResponse("pk_ok", "ORDER-OK-1", "DONE", 35000, null);
        TossPaymentDTO.ConfirmResponse mismatchAmountResponse =
                new TossPaymentDTO.ConfirmResponse("pk_ok", "ORDER-OK-1", "DONE", 30000, null);

        assertThat(validator.isExactCompletedProviderPayment(intent, "pk_ok", validResponse)).isTrue();
        assertThat(validator.isExactCompletedProviderPayment(intent, "pk_ok", mismatchAmountResponse)).isFalse();
    }
}
