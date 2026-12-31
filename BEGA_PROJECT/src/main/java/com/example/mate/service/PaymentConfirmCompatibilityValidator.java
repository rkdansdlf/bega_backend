package com.example.mate.service;

import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentFlowType;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.exception.TossPaymentException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PaymentConfirmCompatibilityValidator {

    private final PartyApplicationService applicationService;
    private final PaymentIntentService paymentIntentService;
    private final PaymentTransactionService paymentTransactionService;

    public PartyApplication.PaymentType resolveRequestedPaymentType(TossPaymentDTO.ClientConfirmRequest request) {
        if (request.getPaymentType() != null) {
            return request.getPaymentType();
        }

        PaymentFlowType flowType = request.getFlowType();
        if (flowType == null) {
            return null;
        }

        return flowType == PaymentFlowType.SELLING_FULL
                ? PartyApplication.PaymentType.FULL
                : PartyApplication.PaymentType.DEPOSIT;
    }

    public PaymentFlowType resolveRequestedFlowType(TossPaymentDTO.ClientConfirmRequest request) {
        if (request.getFlowType() != null) {
            return request.getFlowType();
        }

        PartyApplication.PaymentType paymentType = request.getPaymentType();
        if (paymentType == null) {
            return null;
        }

        return paymentType == PartyApplication.PaymentType.FULL
                ? PaymentFlowType.SELLING_FULL
                : PaymentFlowType.DEPOSIT;
    }

    public PaymentFlowType resolveApplicationFlowType(PartyApplicationDTO.Response application) {
        if (application == null || application.getPaymentType() == null) {
            return null;
        }

        return application.getPaymentType() == PartyApplication.PaymentType.FULL
                ? PaymentFlowType.SELLING_FULL
                : PaymentFlowType.DEPOSIT;
    }

    public void validateRequestCompatibilityWithExisting(
            PartyApplicationDTO.Response application,
            TossPaymentDTO.ClientConfirmRequest request) {
        validateRequestCompatibilityWithExisting(application, request, null);
    }

    public void validateRequestCompatibilityWithExisting(
            PartyApplicationDTO.Response application,
            TossPaymentDTO.ClientConfirmRequest request,
            PaymentIntent intent) {
        PartyApplication.PaymentType requestedPaymentType = resolveRequestedPaymentType(request);
        if (requestedPaymentType != null
                && application.getPaymentType() != null
                && requestedPaymentType != application.getPaymentType()) {
            throw paymentConflict("EXISTING_APPLICATION_PAYMENT_TYPE_MISMATCH", "요청한 결제 타입이 기존 신청과 일치하지 않습니다.");
        }

        PaymentFlowType requestedFlowType = resolveRequestedFlowType(request);
        if (requestedFlowType != null
                && requestedFlowType != resolveApplicationFlowType(application)) {
            throw paymentConflict("EXISTING_APPLICATION_FLOW_MISMATCH", "요청한 결제 흐름이 기존 신청과 일치하지 않습니다.");
        }

        if (request.getIntentId() != null && intent != null
                && !request.getIntentId().equals(intent.getId())) {
            throw paymentConflict("EXISTING_PAYMENT_INTENT_MISMATCH", "요청한 결제 의도와 기존 결제가 일치하지 않습니다.");
        }

        if (request.getOrderId() != null && intent != null
                && !request.getOrderId().equals(intent.getOrderId())) {
            throw paymentConflict("EXISTING_PAYMENT_ORDER_MISMATCH", "요청한 주문과 기존 결제 요청이 일치하지 않습니다.");
        }

        if (intent != null && intent.getPartyId() != null
                && request.getPartyId() != null
                && !request.getPartyId().equals(intent.getPartyId())) {
            throw paymentConflict("EXISTING_PAYMENT_PARTY_MISMATCH", "요청한 파티와 기존 결제 요청이 일치하지 않습니다.");
        }

        if (intent != null && intent.getFlowType() != null
                && requestedFlowType != null
                && requestedFlowType != intent.getFlowType()) {
            throw paymentConflict("PAYMENT_INTENT_FLOW_MISMATCH", "요청한 결제 흐름이 결제 요청 정보와 일치하지 않습니다.");
        }

        if (intent != null && intent.getPaymentType() != null
                && requestedPaymentType != null
                && requestedPaymentType != intent.getPaymentType()) {
            throw paymentConflict("PAYMENT_INTENT_TYPE_MISMATCH", "요청한 결제 타입이 결제 요청 정보와 일치하지 않습니다.");
        }

        if (request.getPartyId() != null && application.getPartyId() != null
                && !request.getPartyId().equals(application.getPartyId())) {
            throw paymentConflict("EXISTING_APPLICATION_PARTY_MISMATCH", "요청한 파티와 기존 신청이 일치하지 않습니다.");
        }
    }

    public void validateTransactionCompatibilityWithExisting(
            String orderId,
            TossPaymentDTO.ClientConfirmRequest request) {
        if (orderId == null || orderId.isBlank()) {
            return;
        }

        PaymentTransaction transaction = paymentTransactionService.findByOrderId(orderId)
                .orElseThrow(this::existingPaymentKeyConflict);
        String requestedPaymentKey = request != null ? request.getPaymentKey() : null;
        PaymentIntent intent = paymentIntentService.findIntentByOrderId(orderId).orElse(null);
        boolean verifiedResolutionRetry = intent != null
                && paymentIntentService.isVerifiedIdentityResolutionRetry(intent.getId(), requestedPaymentKey);
        if (!hasText(requestedPaymentKey)
                || !hasText(transaction.getPaymentKey())
                || (!requestedPaymentKey.equals(transaction.getPaymentKey())
                        && !(verifiedResolutionRetry
                                && intent != null
                                && intent.getPaymentKey().equals(transaction.getPaymentKey())))) {
            throw existingPaymentKeyConflict();
        }

        PaymentFlowType requestedFlowType = resolveRequestedFlowType(request);
        if (requestedFlowType != null && transaction.getFlowType() != requestedFlowType) {
            throw paymentConflict("PAYMENT_TRANSACTION_FLOW_MISMATCH", "요청한 결제 흐름이 기존 결제 트랜잭션과 일치하지 않습니다.");
        }
        if (transaction.getPaymentStatus() == PaymentStatus.CANCELED
                || transaction.getPaymentStatus() == PaymentStatus.REFUND_FAILED) {
            throw paymentConflict("PAYMENT_TRANSACTION_ALREADY_CLOSED", "기존 결제가 종료되어 재요청할 수 없습니다.");
        }
    }

    public void validateExistingPaymentKeyCompatibility(
            PartyApplicationDTO.Response application,
            TossPaymentDTO.ClientConfirmRequest request,
            PaymentIntent intent) {
        String requestedPaymentKey = request != null ? request.getPaymentKey() : null;
        PartyApplication existingApplication = application == null || application.getId() == null
                ? null
                : applicationService.getApplicationEntity(application.getId());
        boolean verifiedResolutionRetry = intent != null
                && paymentIntentService.isVerifiedIdentityResolutionRetry(intent.getId(), requestedPaymentKey);

        if (!hasText(requestedPaymentKey)
                || existingApplication == null
                || !hasText(existingApplication.getPaymentKey())
                || (!requestedPaymentKey.equals(existingApplication.getPaymentKey())
                        && !(verifiedResolutionRetry
                                && intent != null
                                && intent.getPaymentKey().equals(existingApplication.getPaymentKey())))
                || intent == null
                || !hasText(intent.getPaymentKey())
                || (!requestedPaymentKey.equals(intent.getPaymentKey()) && !verifiedResolutionRetry)) {
            throw existingPaymentKeyConflict();
        }
    }

    public void validateIntentAndRequestCompatibility(
            PaymentIntent intent,
            TossPaymentDTO.ClientConfirmRequest request) {
        if (request.getIntentId() != null && !request.getIntentId().equals(intent.getId())) {
            throw paymentConflict("PREPARED_INTENT_ID_MISMATCH", "요청한 결제 의도와 준비 정보가 일치하지 않습니다.");
        }

        if (request.getOrderId() != null && !request.getOrderId().equals(intent.getOrderId())) {
            throw paymentConflict("PREPARED_ORDER_ID_MISMATCH", "요청한 주문과 준비 정보가 일치하지 않습니다.");
        }

        PaymentFlowType requestFlowType = resolveRequestedFlowType(request);
        if (requestFlowType != null
                && intent.getFlowType() != null
                && requestFlowType != intent.getFlowType()) {
            throw paymentConflict("PREPARED_FLOW_TYPE_MISMATCH", "요청한 결제 흐름이 준비 정보와 일치하지 않습니다.");
        }

        PartyApplication.PaymentType requestPaymentType = resolveRequestedPaymentType(request);
        if (requestPaymentType != null
                && intent.getPaymentType() != null
                && requestPaymentType != intent.getPaymentType()) {
            throw paymentConflict("PREPARED_PAYMENT_TYPE_MISMATCH", "요청한 결제 타입이 준비 정보와 일치하지 않습니다.");
        }

        if (request.getPartyId() != null && !request.getPartyId().equals(intent.getPartyId())) {
            throw paymentConflict("PREPARED_PARTY_MISMATCH", "요청한 파티와 결제 준비 정보가 일치하지 않습니다.");
        }

        if ((intent.getStatus() == PaymentIntent.IntentStatus.CONFIRMED
                        || intent.getStatus() == PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED)
                && intent.getPaymentKey() != null
                && request.getPaymentKey() != null
                && !intent.getPaymentKey().equals(request.getPaymentKey())
                && !paymentIntentService.isVerifiedIdentityResolutionRetry(intent.getId(), request.getPaymentKey())) {
            throw paymentConflict("CONFIRMED_PAYMENT_KEY_MISMATCH", "기존 승인된 결제 요청과 결제 키가 일치하지 않습니다.");
        }
    }

    public boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public boolean isClosedIntent(PaymentIntent intent) {
        return intent.getStatus() == PaymentIntent.IntentStatus.CANCELED
                || intent.getStatus() == PaymentIntent.IntentStatus.CANCEL_REQUESTED
                || intent.getStatus() == PaymentIntent.IntentStatus.CANCEL_FAILED
                || intent.getStatus() == PaymentIntent.IntentStatus.EXPIRED;
    }

    public boolean isReconciliationHeld(PaymentIntent intent) {
        return intent != null
                && intent.getStatus() == PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED
                && !paymentIntentService.hasVerifiedIdentityPaymentBinding(intent.getId());
    }

    public boolean isExactCompletedProviderPayment(
            PaymentIntent intent,
            String requestedPaymentKey,
            TossPaymentDTO.ConfirmResponse response) {
        return response != null
                && intent != null
                && requestedPaymentKey != null
                && hasText(response.getPaymentKey())
                && hasText(response.getOrderId())
                && hasText(response.getStatus())
                && requestedPaymentKey.equals(response.getPaymentKey())
                && intent.getOrderId() != null
                && intent.getOrderId().equals(response.getOrderId())
                && "DONE".equals(response.getStatus())
                && intent.getExpectedAmount() != null
                && intent.getExpectedAmount().equals(response.getTotalAmount());
    }

    public TossPaymentException existingPaymentKeyConflict() {
        return paymentConflict(
                "EXISTING_APPLICATION_PAYMENT_KEY_MISMATCH",
                "요청한 결제 키와 기존 신청의 결제 정보가 일치하지 않습니다.");
    }

    public TossPaymentException reconciliationRequiredConflict() {
        return paymentConflict(
                "PAYMENT_INTENT_RECONCILIATION_REQUIRED",
                "결제 승인 응답 대사가 필요합니다. 고객센터에 문의해주세요.");
    }

    public TossPaymentException paymentBadRequest(String code, String message) {
        return new TossPaymentException(code, message, HttpStatus.BAD_REQUEST);
    }

    public TossPaymentException paymentConflict(String code, String message) {
        return new TossPaymentException(code, message, HttpStatus.CONFLICT);
    }

    public TossPaymentException paymentBadGateway(String code, String message) {
        return new TossPaymentException(code, message, HttpStatus.BAD_GATEWAY);
    }
}
