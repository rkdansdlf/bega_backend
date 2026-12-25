package com.example.mate.service;

import com.example.mate.dto.ApplicationCancelPreviewResponse;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.exception.PartyApplicationNotFoundException;
import com.example.mate.exception.UnauthorizedAccessException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PaymentTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class CancelRefundPreviewService {

    private final PartyApplicationRepository partyApplicationRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final CancelPolicyService cancelPolicyService;

    @Transactional(readOnly = true)
    public ApplicationCancelPreviewResponse preview(
            Long applicationId,
            Long userId) {
        PartyApplication application = partyApplicationRepository.findById(applicationId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));

        if (!Objects.equals(application.getApplicantId(), userId)) {
            throw new UnauthorizedAccessException("본인의 신청만 환불 미리보기를 조회할 수 있습니다.");
        }

        if (!Boolean.TRUE.equals(application.getIsPaid())) {
            return new ApplicationCancelPreviewResponse(
                    application.getId(),
                    false,
                    0,
                    0,
                    0,
                    "NO_PAYMENT",
                    null,
                    null);
        }

        PaymentTransaction tx = resolveTransaction(application).orElse(null);
        int grossAmount = tx != null && tx.getGrossAmount() != null
                ? tx.getGrossAmount()
                : Math.max(0, Objects.requireNonNullElse(application.getDepositAmount(), 0));

        if (tx != null && tx.getPaymentStatus() == PaymentStatus.CANCELED) {
            int persistedRefund = Math.max(0, Objects.requireNonNullElse(tx.getRefundAmount(), 0));
            int persistedFee = Math.max(0, Objects.requireNonNullElse(tx.getFeeAmount(), 0));
            String policy = tx.getRefundPolicyApplied() != null ? tx.getRefundPolicyApplied() : "FULL_REFUND";
            return new ApplicationCancelPreviewResponse(
                    application.getId(),
                    true,
                    grossAmount,
                    persistedRefund,
                    persistedFee,
                    policy,
                    tx.getPaymentStatus(),
                    tx.getSettlementStatus());
        }

        // 이미 접수된 환불 요청이 있으면 실제 취소도 그 금액을 그대로 사용한다.
        if (tx != null && tx.getCancellationRequestedAt() != null
                && tx.getRequestedRefundAmount() != null
                && tx.getRequestedFeeAmount() != null
                && tx.getCancelReasonType() != null
                && tx.getRefundPolicyApplied() != null) {
            return new ApplicationCancelPreviewResponse(
                    application.getId(),
                    true,
                    grossAmount,
                    tx.getRequestedRefundAmount(),
                    tx.getRequestedFeeAmount(),
                    tx.getRefundPolicyApplied(),
                    tx.getPaymentStatus(),
                    tx.getSettlementStatus());
        }

        // 신청자 취소는 요청 사유와 무관하게 BUYER_CHANGED_MIND 로 처리된다
        // (PartyApplicationLifecycleService.sanitizeApplicantCancelRequest).
        CancelPolicyService.RefundDecision decision =
                cancelPolicyService.decide(grossAmount, CancelReasonType.BUYER_CHANGED_MIND);

        return new ApplicationCancelPreviewResponse(
                application.getId(),
                true,
                grossAmount,
                decision.refundAmount(),
                decision.feeAmount(),
                decision.policyApplied(),
                tx != null ? tx.getPaymentStatus() : PaymentStatus.PAID,
                tx != null ? tx.getSettlementStatus() : null);
    }

    private Optional<PaymentTransaction> resolveTransaction(PartyApplication application) {
        if (application.getOrderId() != null && !application.getOrderId().isBlank()) {
            Optional<PaymentTransaction> byOrderId = paymentTransactionRepository.findByOrderId(application.getOrderId());
            if (byOrderId.isPresent()) {
                return byOrderId;
            }
        }
        return paymentTransactionRepository.findByApplicationId(application.getId());
    }
}
