package com.example.mate.service;

import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentFlowType;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;

import java.util.Objects;

class PaymentTransactionValidator {

    PaymentFlowType resolveFlowType(PartyApplication application, PaymentIntent intent) {
        if (intent != null && intent.getFlowType() != null) {
            return intent.getFlowType();
        }
        return inferFlowType(application.getPaymentType());
    }

    void applyTransactionFields(PartyApplicationDTO.Response response, PaymentTransaction tx) {
        response.setFeeAmount(tx.getFeeAmount());
        response.setNetSettlementAmount(tx.getNetAmount());
        response.setPaymentStatus(tx.getPaymentStatus());
        response.setSettlementStatus(tx.getSettlementStatus());
    }

    PartyApplicationDTO.CancelResponse buildCancelResponse(Long applicationId, PaymentTransaction tx) {
        return PartyApplicationDTO.CancelResponse.builder()
                .applicationId(applicationId)
                .refundAmount(tx.getRefundAmount())
                .feeCharged(tx.getFeeAmount())
                .refundPolicyApplied(tx.getRefundPolicyApplied())
                .paymentStatus(tx.getPaymentStatus())
                .settlementStatus(tx.getSettlementStatus())
                .build();
    }

    void requireTransactionMatchesApplication(PaymentTransaction tx, PartyApplication application) {
        if (tx == null
                || application == null
                || (tx.getApplicationId() != null && application.getId() != null
                        && !Objects.equals(tx.getApplicationId(), application.getId()))
                || (tx.getPartyId() != null && application.getPartyId() != null
                        && !Objects.equals(tx.getPartyId(), application.getPartyId()))
                || (tx.getBuyerUserId() != null && application.getApplicantId() != null
                        && !Objects.equals(tx.getBuyerUserId(), application.getApplicantId()))
                || (tx.getOrderId() != null && application.getOrderId() != null
                        && !Objects.equals(tx.getOrderId(), application.getOrderId()))
                || (tx.getPaymentKey() != null && application.getPaymentKey() != null
                        && !Objects.equals(tx.getPaymentKey(), application.getPaymentKey()))
                || (tx.getGrossAmount() != null && application.getDepositAmount() != null
                        && !Objects.equals(tx.getGrossAmount(), application.getDepositAmount()))) {
            throw new IllegalStateException("결제 트랜잭션이 신청의 결제 정보와 일치하지 않습니다.");
        }
    }

    void requireCompleteTransactionMatchesApplication(
            PaymentTransaction tx,
            PartyApplication application) {
        requireTransactionMatchesApplication(tx, application);
        if (application.getId() == null
                || application.getPartyId() == null
                || application.getApplicantId() == null
                || application.getOrderId() == null
                || application.getOrderId().isBlank()
                || application.getPaymentKey() == null
                || application.getPaymentKey().isBlank()
                || application.getDepositAmount() == null
                || tx.getApplicationId() == null
                || tx.getPartyId() == null
                || tx.getBuyerUserId() == null
                || tx.getOrderId() == null
                || tx.getOrderId().isBlank()
                || tx.getPaymentKey() == null
                || tx.getPaymentKey().isBlank()
                || tx.getGrossAmount() == null) {
            throw new IllegalStateException("취소 정리 대상의 결제 연결 정보를 완전히 확인할 수 없습니다.");
        }
    }

    void requirePersistedProviderCancellationProof(PaymentTransaction tx) {
        Integer grossAmount = tx.getGrossAmount();
        Integer refundAmount = tx.getRefundAmount();
        Integer feeAmount = tx.getFeeAmount();
        Integer requestedRefundAmount = tx.getRequestedRefundAmount();
        Integer requestedFeeAmount = tx.getRequestedFeeAmount();
        if (tx.getProviderReconciledAt() == null
                || tx.getCancellationRequestedAt() == null
                || requestedRefundAmount == null
                || requestedFeeAmount == null
                || tx.getRefundPolicyApplied() == null
                || tx.getRefundPolicyApplied().isBlank()
                || grossAmount == null
                || refundAmount == null
                || feeAmount == null
                || requestedRefundAmount < 0
                || requestedFeeAmount < 0
                || (long) requestedRefundAmount + requestedFeeAmount != grossAmount.longValue()
                || refundAmount < requestedRefundAmount
                || refundAmount > grossAmount
                || (long) refundAmount + feeAmount != grossAmount.longValue()) {
            throw new IllegalStateException("결제 취소 완료 증명을 확인할 수 없어 신청 정리를 보류합니다.");
        }
    }

    void validateExistingTransactionForRetry(
            PaymentTransaction tx,
            PartyApplication application,
            PaymentIntent intent,
            String paymentKey) {
        validateExistingTransactionForRetry(tx);

        if (!application.getOrderId().equals(tx.getOrderId())) {
            throw new IllegalStateException("기존 결제 주문 정보가 일치하지 않습니다.");
        }

        if (!paymentKey.equals(tx.getPaymentKey())) {
            throw new IllegalStateException("기존 결제 키가 일치하지 않습니다.");
        }

        PaymentFlowType expectedFlowType = resolveFlowType(application, intent);
        if (tx.getFlowType() != expectedFlowType) {
            throw new IllegalStateException("기존 결제 흐름과 요청 흐름이 일치하지 않습니다.");
        }

        Integer expectedGrossAmount = application.getDepositAmount();
        if (expectedGrossAmount == null) {
            throw new IllegalStateException("결제 금액 정보가 올바르지 않습니다.");
        }

        if (!expectedGrossAmount.equals(tx.getGrossAmount())) {
            throw new IllegalStateException("기존 결제 금액이 변경되어 재시도할 수 없습니다.");
        }
    }

    private void validateExistingTransactionForRetry(PaymentTransaction tx) {
        if (tx.getPaymentStatus() == PaymentStatus.CANCELED) {
            throw new IllegalStateException("기존 결제가 취소되어 재요청할 수 없습니다.");
        }
        if (tx.getPaymentStatus() == PaymentStatus.REFUND_FAILED) {
            throw new IllegalStateException("기존 결제의 환불이 실패되어 재요청할 수 없습니다.");
        }
    }

    private PaymentFlowType inferFlowType(PartyApplication.PaymentType paymentType) {
        if (paymentType == PartyApplication.PaymentType.FULL) {
            return PaymentFlowType.SELLING_FULL;
        }
        return PaymentFlowType.DEPOSIT;
    }
}
