package com.example.mate.service;

import com.example.mate.entity.PaymentTransaction;
import com.example.mate.entity.PayoutTransaction;
import com.example.mate.entity.SettlementStatus;

import java.time.Instant;

class PayoutClaimStateMutator {

    static final String SNAPSHOT_CLAIM_PROTOCOL = "SNAPSHOT_V1";
    static final long PROVIDER_CALL_LEASE_SECONDS = 180;

    PayoutTransaction newPendingPayout(PaymentTransaction payment) {
        return PayoutTransaction.builder()
                .paymentTransactionId(payment.getId())
                .sellerId(payment.getSellerUserId())
                .requestedAmount(payment.getNetAmount())
                .status(SettlementStatus.PENDING)
                .build();
    }

    void applyManualHold(PayoutTransaction payout, String reason) {
        payout.setStatus(SettlementStatus.REQUESTED);
        payout.setFailureCode(PayoutStateService.MANUAL_RECONCILIATION_FAILURE_CODE);
        payout.setFailReason(reason);
        payout.setNextRetryAt(null);
    }

    void applyLegacySnapshotHold(PaymentTransaction payment, PayoutTransaction payout) {
        payout.setFailureCode("PAYOUT_LEGACY_SNAPSHOT_RECONCILIATION_REQUIRED");
        payout.setFailReason("provider snapshot이 없는 레거시 지급 건은 운영자 수동 조정이 필요합니다.");
        payout.setNextRetryAt(null);
        payment.setSettlementStatus(SettlementStatus.REQUESTED);
    }

    void applyRetryExhaustedHold(PaymentTransaction payment, PayoutTransaction payout) {
        payout.setStatus(SettlementStatus.REQUESTED);
        payout.setFailureCode("PAYOUT_MANUAL_RECONCILIATION_REQUIRED");
        payout.setFailReason("지급 결과를 자동 확인하지 못했습니다. 운영자 수동 조정이 필요합니다.");
        payout.setNextRetryAt(null);
        payment.setSettlementStatus(SettlementStatus.REQUESTED);
    }

    void applyPollLease(PayoutTransaction payout, Instant now) {
        payout.setLastRetryAt(now);
        payout.setNextRetryAt(now.plusSeconds(PROVIDER_CALL_LEASE_SECONDS));
    }

    void applyDurableRequestClaim(
            PaymentTransaction payment,
            PayoutTransaction payout,
            int payoutAmount,
            Instant now) {
        payout.setStatus(SettlementStatus.REQUESTED);
        payout.setRequestedAmount(payoutAmount);
        if (payout.getRequestedAt() == null) {
            payout.setRequestedAt(now);
        }
        payout.setCompletedAt(null);
        payout.setFailReason(null);
        payout.setFailureCode(null);
        payout.setClaimProtocol(SNAPSHOT_CLAIM_PROTOCOL);
        payout.setLastRetryAt(now);
        payout.setNextRetryAt(now.plusSeconds(PROVIDER_CALL_LEASE_SECONDS));
        payment.setSettlementStatus(SettlementStatus.REQUESTED);
    }

    void applyRecoveryOffsetCompletion(
            PaymentTransaction payment,
            PayoutTransaction payout,
            Instant now) {
        payout.setStatus(SettlementStatus.COMPLETED);
        payout.setRequestedAmount(0);
        payout.setProviderRef("RECOVERY_OFFSET");
        payout.setClaimProtocol(SNAPSHOT_CLAIM_PROTOCOL);
        payout.setRequestedAt(now);
        payout.setCompletedAt(now);
        payout.setFailReason(null);
        payout.setFailureCode("PAYOUT_COMPLETION_VERIFIED");
        payout.setNextRetryAt(null);
        payment.setSettlementStatus(SettlementStatus.COMPLETED);
    }

    void applySkipped(
            PaymentTransaction payment,
            PayoutTransaction payout,
            String failureCode,
            boolean updatePaymentSettlement,
            Instant now) {
        payout.setRecoveryOffsetAmount(0);
        payout.setRecoveryOffsetReservedAt(null);
        payout.setStatus(SettlementStatus.SKIPPED);
        payout.setRequestedAmount(payment.getNetAmount());
        payout.setRequestedAt(now);
        payout.setLastRetryAt(null);
        payout.setNextRetryAt(null);
        payout.setFailureCode(failureCode);
        payout.setFailReason("paymentStatus=" + payment.getPaymentStatus());
        if (updatePaymentSettlement) {
            payment.setSettlementStatus(SettlementStatus.SKIPPED);
        }
    }
}
