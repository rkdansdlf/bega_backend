package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.mate.entity.MateLinkReconciliationReasonCode;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.entity.PayoutTransaction;
import com.example.mate.entity.SettlementStatus;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PaymentTransactionRepository;
import com.example.mate.repository.PayoutTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class PayoutClaimService {

    private static final int MAX_PAYOUT_RETRY_ATTEMPTS = 5;
    static final String PAYOUT_DISABLED_FAILURE_CODE = "PAYMENT_PAYOUT_DISABLED";

    private final PayoutTransactionRepository payoutTransactionRepository;
    private final PaymentTransactionRepository paymentTransactionRepository;
    private final UserRepository userRepository;
    private final PartyRepository partyRepository;
    private final PartyApplicationRepository partyApplicationRepository;
    private final MateLinkReconciliationCaseRecorder reconciliationCaseRecorder;
    private final SellerRecoveryService sellerRecoveryService;
    private final PaymentMetricsService metricsService;

    private final PayoutClaimLinkValidator linkValidator = new PayoutClaimLinkValidator();
    private final PayoutClaimStateMutator stateMutator = new PayoutClaimStateMutator();

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedPayout claimInitial(Long paymentTransactionId, boolean payoutEnabled) {
        PaymentTransaction candidate = paymentTransactionRepository.findById(paymentTransactionId)
                .orElseThrow(() -> new IllegalStateException(
                        "결제 트랜잭션을 찾을 수 없습니다: " + paymentTransactionId));

        // Match the payout/lifecycle lock order so approval and expiry cannot race this eligibility check.
        if (candidate.getSellerUserId() != null) {
            userRepository.findByIdForWrite(candidate.getSellerUserId());
        }
        Party party = candidate.getPartyId() == null
                ? null
                : partyRepository.findByIdForUpdate(candidate.getPartyId()).orElse(null);
        PartyApplication application = candidate.getOrderId() == null || candidate.getOrderId().isBlank()
                ? null
                : partyApplicationRepository.findByOrderIdForUpdate(candidate.getOrderId()).orElse(null);
        PaymentTransaction payment = paymentTransactionRepository.findByIdForUpdate(paymentTransactionId)
                .orElseThrow(() -> new IllegalStateException(
                        "결제 트랜잭션을 찾을 수 없습니다: " + paymentTransactionId));

        if (payment.getPaymentStatus() != PaymentStatus.PAID) {
            PayoutTransaction unpaidPayout = payoutTransactionRepository
                    .findTopByPaymentTransactionIdForUpdateOrderByIdDesc(payment.getId())
                    .orElseGet(() -> stateMutator.newPendingPayout(payment));
            markSkipped(payment, unpaidPayout, "PAYMENT_NOT_PAYABLE", false);
            return new ClaimedPayout(payment, unpaidPayout, ClaimAction.NONE);
        }

        MateLinkReconciliationReasonCode linkReason = linkValidator.initialPayoutLinkMismatchReason(
                candidate, payment, application, party);
        if (linkReason != null) {
            reconciliationCaseRecorder.record(
                    party != null ? party.getId() : payment.getPartyId(),
                    application != null ? application.getId() : payment.getApplicationId(),
                    payment.getId(),
                    linkReason);
            throw new InvalidApplicationStatusException(
                    "결제와 신청 연결을 확인할 수 없어 정산 지급을 요청할 수 없습니다.");
        }
        if (!linkValidator.isApprovedPaidApplication(application)) {
            throw new InvalidApplicationStatusException(
                    "승인·결제된 신청에 대해서만 정산 지급을 요청할 수 있습니다.");
        }

        PayoutTransaction payout = payoutTransactionRepository
                .findTopByPaymentTransactionIdForUpdateOrderByIdDesc(payment.getId())
                .orElseGet(() -> stateMutator.newPendingPayout(payment));

        if (payout.getStatus() == SettlementStatus.COMPLETED
                || payout.getStatus() == SettlementStatus.REQUESTED
                || payout.getStatus() == SettlementStatus.FAILED
                || payout.getStatus() == SettlementStatus.SKIPPED) {
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (!payoutEnabled) {
            markSkipped(payment, payout, PAYOUT_DISABLED_FAILURE_CODE, true);
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }

        if (payout.getId() == null) {
            payout = payoutTransactionRepository.saveAndFlush(payout);
        }
        return claimWithRecoveryOffset(payment, payout);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedPayout resumeDisabledPayout(Long payoutId, boolean payoutEnabled) {
        if (!payoutEnabled || payoutId == null) {
            return ClaimedPayout.none();
        }

        PayoutTransaction candidate = payoutTransactionRepository.findById(payoutId).orElse(null);
        if (!linkValidator.isDisabledPayoutSkip(candidate)) {
            return ClaimedPayout.none();
        }
        PaymentTransaction paymentCandidate = paymentTransactionRepository
                .findById(candidate.getPaymentTransactionId())
                .orElse(null);
        if (paymentCandidate == null) {
            reconciliationCaseRecorder.record(
                    null,
                    null,
                    candidate.getPaymentTransactionId(),
                    MateLinkReconciliationReasonCode.PAYMENT_TRANSACTION_MISSING);
            holdPayoutWithoutPayment(candidate, "결제 연결을 확인할 수 없어 지급 수동 대사가 필요합니다.");
            return new ClaimedPayout(null, candidate, ClaimAction.NONE);
        }

        // Match the lifecycle lock order: seller -> party -> application -> payment -> payout.
        UserEntity seller = paymentCandidate.getSellerUserId() == null
                ? null
                : userRepository.findByIdForWrite(paymentCandidate.getSellerUserId()).orElse(null);
        Party party = paymentCandidate.getPartyId() == null
                ? null
                : partyRepository.findByIdForUpdate(paymentCandidate.getPartyId()).orElse(null);
        PartyApplication application = paymentCandidate.getOrderId() == null
                || paymentCandidate.getOrderId().isBlank()
                        ? null
                        : partyApplicationRepository.findByOrderIdForUpdate(paymentCandidate.getOrderId())
                                .orElse(null);
        PaymentTransaction payment = paymentTransactionRepository
                .findByIdForUpdate(candidate.getPaymentTransactionId())
                .orElse(null);
        PayoutTransaction payout = payoutTransactionRepository.findByIdForUpdate(payoutId).orElse(null);
        if (!linkValidator.isDisabledPayoutSkip(payout)) {
            return ClaimedPayout.none();
        }
        if (payment == null) {
            reconciliationCaseRecorder.record(
                    paymentCandidate.getPartyId(),
                    paymentCandidate.getApplicationId(),
                    paymentCandidate.getId(),
                    MateLinkReconciliationReasonCode.PAYMENT_TRANSACTION_MISSING);
            holdPayoutWithoutPayment(payout, "결제 연결을 확인할 수 없어 지급 수동 대사가 필요합니다.");
            return new ClaimedPayout(null, payout, ClaimAction.NONE);
        }

        MateLinkReconciliationReasonCode paymentLinkReason = linkValidator.dispatchLinkMismatchReason(
                paymentCandidate, payment, payout);
        if (paymentLinkReason != null) {
            reconciliationCaseRecorder.record(
                    party != null ? party.getId() : payment.getPartyId(),
                    application != null ? application.getId() : payment.getApplicationId(),
                    payment.getId(),
                    paymentLinkReason);
            return manualHoldForResumption(payment, payout,
                    "지급과 결제·판매자 연결 정보가 일치하지 않아 재개를 보류합니다.");
        }
        MateLinkReconciliationReasonCode applicationLinkReason = party == null
                ? MateLinkReconciliationReasonCode.PARTY_LINK_MISSING
                : linkValidator.applicationLinkMismatchReason(application, payment, party);
        if (applicationLinkReason != null) {
            reconciliationCaseRecorder.record(
                    party != null ? party.getId() : payment.getPartyId(),
                    application != null ? application.getId() : payment.getApplicationId(),
                    payment.getId(),
                    applicationLinkReason);
        }

        if (!linkValidator.isSellerEligible(seller)) {
            return manualHoldForResumption(payment, payout,
                    "판매자 계정 상태를 검증할 수 없어 재개를 보류합니다.");
        }
        if (linkValidator.isResumptionPartyInvalid(party)) {
            return manualHoldForResumption(payment, payout,
                    "파티가 만료되었거나 기한을 확인할 수 없어 재개를 보류합니다.");
        }
        if (applicationLinkReason != null || !linkValidator.isApprovedPaidApplication(application)) {
            return manualHoldForResumption(payment, payout,
                    "승인·결제된 신청을 검증할 수 없어 재개를 보류합니다.");
        }
        if (payment.getPaymentStatus() != PaymentStatus.PAID
                || payment.getSettlementStatus() != SettlementStatus.SKIPPED
                || !Objects.equals(payout.getRequestedAmount(), payment.getNetAmount())) {
            return manualHoldForResumption(payment, payout,
                    "결제 금액 또는 지급 상태가 예상과 달라 재개를 보류합니다.");
        }
        if (linkValidator.hasProviderEvidence(payout)) {
            return manualHoldForResumption(payment, payout,
                    "provider 흔적이 있는 지급 건은 중복 요청 위험으로 수동 대사를 유지합니다.");
        }

        return claimWithRecoveryOffset(payment, payout);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimedPayout claimRetry(Long payoutId, boolean payoutEnabled) {
        PayoutTransaction candidate = payoutTransactionRepository.findById(payoutId).orElse(null);
        if (candidate == null) {
            return ClaimedPayout.none();
        }
        PaymentTransaction payment = paymentTransactionRepository
                .findByIdForUpdate(candidate.getPaymentTransactionId())
                .orElse(null);
        PayoutTransaction payout = payoutTransactionRepository.findByIdForUpdate(payoutId).orElse(null);
        if (payout == null || payout.getStatus() != SettlementStatus.REQUESTED) {
            return ClaimedPayout.none();
        }
        if (payment == null) {
            reconciliationCaseRecorder.record(
                    null,
                    null,
                    candidate.getPaymentTransactionId(),
                    MateLinkReconciliationReasonCode.PAYMENT_TRANSACTION_MISSING);
            holdPayoutWithoutPayment(payout, "원 결제 트랜잭션을 찾을 수 없어 지급 수동 대사가 필요합니다.");
            return new ClaimedPayout(null, payout, ClaimAction.NONE);
        }
        if (PayoutStateService.MANUAL_RECONCILIATION_FAILURE_CODE.equals(payout.getFailureCode())) {
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (!PayoutClaimStateMutator.SNAPSHOT_CLAIM_PROTOCOL.equals(payout.getClaimProtocol())) {
            stateMutator.applyLegacySnapshotHold(payment, payout);
            payoutTransactionRepository.saveAndFlush(payout);
            paymentTransactionRepository.save(payment);
            metricsService.recordPayout("manual_reconciliation");
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (Objects.requireNonNullElse(payout.getRetryCount(), 0) >= MAX_PAYOUT_RETRY_ATTEMPTS) {
            stateMutator.applyRetryExhaustedHold(payment, payout);
            payoutTransactionRepository.save(payout);
            paymentTransactionRepository.save(payment);
            metricsService.recordPayout("manual_reconciliation");
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (!payoutEnabled) {
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (payout.getNextRetryAt() != null && payout.getNextRetryAt().isAfter(Instant.now())) {
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        if (payout.getStatus() == SettlementStatus.REQUESTED
                && payout.getProviderRef() != null
                && !payout.getProviderRef().isBlank()) {
            stateMutator.applyPollLease(payout, Instant.now());
            payoutTransactionRepository.saveAndFlush(payout);
            return new ClaimedPayout(payment, payout, ClaimAction.POLL_PROVIDER);
        }
        if (payment.getPaymentStatus() != PaymentStatus.PAID) {
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }

        Party party = payment.getPartyId() == null
                ? null
                : partyRepository.findById(payment.getPartyId()).orElse(null);
        if (party == null) {
            reconciliationCaseRecorder.record(
                    payment.getPartyId(),
                    payment.getApplicationId(),
                    payment.getId(),
                    MateLinkReconciliationReasonCode.PARTY_LINK_MISSING);
        }
        if (party == null || party.getStatus() == Party.PartyStatus.FAILED) {
            holdForManualReconciliation(payment, payout,
                    "파티가 없거나 만료 또는 실패 상태여서 지급 결과 수동 대사가 필요합니다.");
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }

        return claimWithRecoveryOffset(payment, payout);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimProviderDispatchIntent(Long paymentTransactionId, Long payoutId) {
        return claimProviderDispatchIntentLocked(paymentTransactionId, payoutId, false);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimResumedPayoutDispatchIntent(Long paymentTransactionId, Long payoutId) {
        return claimProviderDispatchIntentLocked(paymentTransactionId, payoutId, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PayoutTransaction bindProviderPayload(
            Long paymentTransactionId,
            Long payoutId,
            String providerCode,
            String providerSellerId) {
        lockPayment(paymentTransactionId);
        PayoutTransaction payout = payoutTransactionRepository.findByIdForUpdate(payoutId)
                .orElseThrow(() -> new IllegalStateException(
                        "지급 트랜잭션을 찾을 수 없습니다: " + payoutId));
        String normalizedProviderCode = linkValidator.validateAndNormalizeProviderBinding(
                payout, providerCode, providerSellerId);
        payout.setProviderCode(normalizedProviderCode);
        if (payout.getProviderSellerId() == null || payout.getProviderSellerId().isBlank()) {
            payout.setProviderSellerId(providerSellerId);
        }
        return payoutTransactionRepository.saveAndFlush(payout);
    }

    private boolean claimProviderDispatchIntentLocked(
            Long paymentTransactionId,
            Long payoutId,
            boolean requireUnexpiredGameDate) {
        PaymentTransaction candidate = paymentTransactionRepository.findById(paymentTransactionId).orElse(null);
        if (candidate == null) {
            reconciliationCaseRecorder.record(
                    null,
                    null,
                    paymentTransactionId,
                    MateLinkReconciliationReasonCode.PAYMENT_TRANSACTION_MISSING);
            return false;
        }

        // Keep the lock order aligned with account finalization and party expiry:
        // seller -> party -> application -> payment -> payout.
        UserEntity seller = candidate.getSellerUserId() == null
                ? null
                : userRepository.findByIdForWrite(candidate.getSellerUserId()).orElse(null);
        Party party = candidate.getPartyId() == null
                ? null
                : partyRepository.findByIdForUpdate(candidate.getPartyId()).orElse(null);
        PartyApplication application = candidate.getOrderId() == null || candidate.getOrderId().isBlank()
                ? null
                : partyApplicationRepository.findByOrderIdForUpdate(candidate.getOrderId()).orElse(null);
        PaymentTransaction payment = paymentTransactionRepository.findByIdForUpdate(paymentTransactionId)
                .orElse(null);
        PayoutTransaction payout = payoutTransactionRepository.findByIdForUpdate(payoutId).orElse(null);

        if (payment == null) {
            reconciliationCaseRecorder.record(
                    candidate.getPartyId(),
                    candidate.getApplicationId(),
                    paymentTransactionId,
                    MateLinkReconciliationReasonCode.PAYMENT_TRANSACTION_MISSING);
            return false;
        }
        if (payout == null) {
            reconciliationCaseRecorder.record(
                    payment.getPartyId(),
                    payment.getApplicationId(),
                    payment.getId(),
                    MateLinkReconciliationReasonCode.PAYOUT_TRANSACTION_MISSING);
            return false;
        }
        if (payout.getStatus() != SettlementStatus.REQUESTED
                || PayoutStateService.MANUAL_RECONCILIATION_FAILURE_CODE.equals(payout.getFailureCode())) {
            return false;
        }
        MateLinkReconciliationReasonCode paymentLinkReason = linkValidator.dispatchLinkMismatchReason(
                candidate, payment, payout);
        if (paymentLinkReason != null) {
            reconciliationCaseRecorder.record(
                    party != null ? party.getId() : payment.getPartyId(),
                    application != null ? application.getId() : payment.getApplicationId(),
                    payment.getId(),
                    paymentLinkReason);
            return holdForManualReconciliation(payment, payout,
                    "지급과 결제·판매자 연결 정보가 일치하지 않아 자동 디스패치를 보류합니다.");
        }
        if (!linkValidator.isSellerEligible(seller)) {
            return holdForManualReconciliation(payment, payout,
                    "판매자 계정이 비활성 또는 탈퇴 처리 중이어서 자동 디스패치를 보류합니다.");
        }
        if (party == null) {
            reconciliationCaseRecorder.record(
                    payment.getPartyId(),
                    payment.getApplicationId(),
                    payment.getId(),
                    MateLinkReconciliationReasonCode.PARTY_LINK_MISSING);
            return holdForManualReconciliation(payment, payout,
                    "파티 연결을 확인할 수 없어 지급 결과 수동 대사가 필요합니다.");
        }
        if (linkValidator.isDispatchPartyInvalid(party, requireUnexpiredGameDate)) {
            return holdForManualReconciliation(payment, payout,
                    "파티가 만료 또는 실패 상태여서 지급 디스패치를 보류합니다.");
        }
        MateLinkReconciliationReasonCode applicationLinkReason = linkValidator.applicationLinkMismatchReason(
                application, payment, party);
        if (applicationLinkReason != null) {
            reconciliationCaseRecorder.record(
                    party.getId(),
                    application != null ? application.getId() : payment.getApplicationId(),
                    payment.getId(),
                    applicationLinkReason);
        }
        if (applicationLinkReason != null || !linkValidator.isApprovedPaidApplication(application)) {
            return holdForManualReconciliation(payment, payout,
                    "승인·결제된 신청과 지급 연결을 검증할 수 없어 자동 디스패치를 보류합니다.");
        }
        if (payment.getPaymentStatus() != PaymentStatus.PAID) {
            return false;
        }

        if (payout.getProviderDispatchIntentAt() != null) {
            if (payout.getProviderRef() == null || payout.getProviderRef().isBlank()) {
                return holdForManualReconciliation(payment, payout,
                        "지급 요청 intent는 기록됐지만 provider 결과 식별자가 없어 재요청을 보류합니다.");
            }
            return false;
        }

        payout.setProviderDispatchIntentAt(Instant.now());
        payoutTransactionRepository.saveAndFlush(payout);
        return true;
    }

    private ClaimedPayout claimWithRecoveryOffset(PaymentTransaction payment, PayoutTransaction payout) {
        int payoutAmount = reserveRecoveryOffset(payment, payout);
        if (payoutAmount == 0) {
            completeWithRecoveryOffset(payment, payout);
            return new ClaimedPayout(payment, payout, ClaimAction.NONE);
        }
        persistDurableRequestClaim(payment, payout, payoutAmount);
        return new ClaimedPayout(payment, payout, ClaimAction.CALL_PROVIDER);
    }

    private ClaimedPayout manualHoldForResumption(
            PaymentTransaction payment,
            PayoutTransaction payout,
            String reason) {
        holdForManualReconciliation(payment, payout, reason);
        return new ClaimedPayout(payment, payout, ClaimAction.NONE);
    }

    private void holdPayoutWithoutPayment(PayoutTransaction payout, String reason) {
        stateMutator.applyManualHold(payout, reason);
        payoutTransactionRepository.saveAndFlush(payout);
        metricsService.recordPayout("manual_reconciliation");
    }

    private PaymentTransaction lockPayment(Long paymentTransactionId) {
        return paymentTransactionRepository.findByIdForUpdate(paymentTransactionId)
                .orElseThrow(() -> new IllegalStateException(
                        "결제 트랜잭션을 찾을 수 없습니다: " + paymentTransactionId));
    }

    private boolean holdForManualReconciliation(
            PaymentTransaction payment,
            PayoutTransaction payout,
            String reason) {
        stateMutator.applyManualHold(payout, reason);
        payoutTransactionRepository.saveAndFlush(payout);
        payment.setSettlementStatus(SettlementStatus.REQUESTED);
        paymentTransactionRepository.saveAndFlush(payment);
        metricsService.recordPayout("manual_reconciliation");
        return false;
    }

    private int reserveRecoveryOffset(PaymentTransaction payment, PayoutTransaction payout) {
        int netAmount = Math.max(0, Objects.requireNonNullElse(payment.getNetAmount(), 0));
        if (payout.getRecoveryOffsetReservedAt() == null) {
            SellerRecoveryService.RecoveryOffsetResult result = sellerRecoveryService.reserveOffset(
                    payout,
                    payment.getSellerUserId(),
                    netAmount);
            int offsetAmount = result != null ? result.offsetAmount() : 0;
            payout.setRecoveryOffsetAmount(Math.min(netAmount, Math.max(0, offsetAmount)));
            payout.setRecoveryOffsetReservedAt(Instant.now());
            payoutTransactionRepository.save(payout);
        }
        int reservedOffset = Math.min(
                netAmount,
                Math.max(0, Objects.requireNonNullElse(payout.getRecoveryOffsetAmount(), 0)));
        return netAmount - reservedOffset;
    }

    private void persistDurableRequestClaim(
            PaymentTransaction payment,
            PayoutTransaction payout,
            int payoutAmount) {
        stateMutator.applyDurableRequestClaim(payment, payout, payoutAmount, Instant.now());
        payoutTransactionRepository.saveAndFlush(payout);
        paymentTransactionRepository.saveAndFlush(payment);
    }

    private void completeWithRecoveryOffset(PaymentTransaction payment, PayoutTransaction payout) {
        sellerRecoveryService.applyReservedOffset(payout);
        stateMutator.applyRecoveryOffsetCompletion(payment, payout, Instant.now());
        payoutTransactionRepository.save(payout);
        paymentTransactionRepository.save(payment);
        metricsService.recordPayout("recovery_offset");
    }

    private void markSkipped(
            PaymentTransaction payment,
            PayoutTransaction payout,
            String failureCode,
            boolean updatePaymentSettlement) {
        sellerRecoveryService.releaseReservedOffset(payout);
        stateMutator.applySkipped(payment, payout, failureCode, updatePaymentSettlement, Instant.now());
        payoutTransactionRepository.save(payout);
        if (updatePaymentSettlement) {
            paymentTransactionRepository.save(payment);
        }
        metricsService.recordPayout("skip");
    }

    public enum ClaimAction {
        NONE,
        CALL_PROVIDER,
        POLL_PROVIDER
    }

    public record ClaimedPayout(
            PaymentTransaction payment,
            PayoutTransaction payout,
            ClaimAction action) {

        static ClaimedPayout none() {
            return new ClaimedPayout(null, null, ClaimAction.NONE);
        }
    }
}
