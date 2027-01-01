package com.example.mate.service;

import com.example.common.readonly.ReadOnlyVerificationPolicy;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentFlowType;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.entity.PayoutTransaction;
import com.example.mate.entity.SettlementStatus;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.exception.TossPaymentException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PaymentTransactionRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentTransactionService {

    private final PaymentTransactionRepository paymentTransactionRepository;
    private final PartyApplicationRepository partyApplicationRepository;
    private final PartyRepository partyRepository;
    private final TossPaymentService tossPaymentService;
    private final CancelPolicyService cancelPolicyService;
    private final PayoutService payoutService;
    private final PaymentMetricsService metricsService;
    private final MatePaymentModeService matePaymentModeService;
    private final SellerRecoveryService sellerRecoveryService;
    private final PaymentCancellationIntentService cancellationIntentService;
    private final ReadOnlyVerificationPolicy readOnlyVerificationPolicy;

    private final PaymentProviderCancellationVerifier cancellationVerifier = new PaymentProviderCancellationVerifier();
    private final PaymentTransactionValidator validator = new PaymentTransactionValidator();

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional
    public PaymentTransaction createOrGetOnConfirm(PartyApplication application, PaymentIntent intent, String paymentKey) {
        readOnlyVerificationPolicy.requireWritable();
        if (application == null || application.getOrderId() == null || application.getOrderId().isBlank()) {
            throw new IllegalArgumentException("orderId는 필수입니다.");
        }
        if (paymentKey == null || paymentKey.isBlank()) {
            throw new IllegalArgumentException("paymentKey는 필수입니다.");
        }

        partyApplicationRepository.findByOrderIdForUpdate(application.getOrderId());

        try {
            PaymentTransaction existing = findExistingTransaction(application.getOrderId(), paymentKey);
            if (existing != null) {
                validator.validateExistingTransactionForRetry(existing, application, intent, paymentKey);
                return existing;
            }

            return createPaymentTransaction(application, intent, paymentKey);
        } catch (DataIntegrityViolationException ex) {
            if (entityManager != null) {
                entityManager.clear();
            }
            PaymentTransaction existing = findExistingTransaction(application.getOrderId(), paymentKey);
            if (existing != null) {
                validator.validateExistingTransactionForRetry(existing, application, intent, paymentKey);
                return existing;
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findByOrderId(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return Optional.empty();
        }
        return paymentTransactionRepository.findByOrderId(orderId);
    }

    @Transactional(readOnly = true)
    public Optional<PaymentTransaction> findByPaymentId(Long paymentId) {
        return paymentTransactionRepository.findById(paymentId);
    }

    public PayoutTransaction requestManualPayout(Long paymentId) {
        readOnlyVerificationPolicy.requireWritable();
        if (matePaymentModeService.isDirectTrade()) {
            throw new TossPaymentException(
                    "직거래 모드에서는 수동 정산 지급을 요청할 수 없습니다.",
                    HttpStatus.SERVICE_UNAVAILABLE);
        }
        PaymentTransaction tx = paymentTransactionRepository.findById(paymentId)
                .orElseThrow(() -> new IllegalArgumentException("결제 트랜잭션을 찾을 수 없습니다: " + paymentId));
        if (tx.getPaymentStatus() == PaymentStatus.CANCELED) {
            throw new IllegalStateException("취소된 결제는 정산 지급을 요청할 수 없습니다.");
        }
        if (tx.getPaymentStatus() != PaymentStatus.PAID) {
            throw new IllegalStateException("결제 완료 상태에서만 정산 지급을 요청할 수 있습니다.");
        }
        try {
            return payoutService.requestPayout(tx);
        } catch (InvalidApplicationStatusException eligibilityFailure) {
            throw eligibilityFailure;
        } catch (RuntimeException e) {
            return payoutService.findLatestByPaymentTransactionId(tx.getId())
                    .orElseThrow(() -> e);
        }
    }

    @Transactional(readOnly = true)
    public void enrichResponse(PartyApplicationDTO.Response response) {
        if (response == null || response.getId() == null) {
            return;
        }
        paymentTransactionRepository.findByApplicationId(response.getId())
                .ifPresent(tx -> validator.applyTransactionFields(response, tx));
    }

    @Transactional(readOnly = true)
    public void enrichResponses(List<PartyApplicationDTO.Response> responses) {
        if (responses == null || responses.isEmpty()) {
            return;
        }
        List<Long> applicationIds = responses.stream()
                .map(PartyApplicationDTO.Response::getId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (applicationIds.isEmpty()) {
            return;
        }

        Map<Long, PaymentTransaction> byApplicationId = paymentTransactionRepository.findByApplicationIdIn(applicationIds).stream()
                .collect(Collectors.toMap(PaymentTransaction::getApplicationId, tx -> tx, (a, b) -> a, HashMap::new));

        responses.forEach(response -> {
            PaymentTransaction tx = byApplicationId.get(response.getId());
            if (tx != null) {
                validator.applyTransactionFields(response, tx);
            }
        });
    }

    @Transactional
    public void requestSettlementOnApproval(PartyApplication application) {
        readOnlyVerificationPolicy.requireWritable();
        if (application == null || application.getOrderId() == null || application.getOrderId().isBlank()) {
            return;
        }
        Optional<PaymentTransaction> optionalTx = paymentTransactionRepository.findByOrderId(application.getOrderId());
        if (optionalTx.isEmpty()) {
            return;
        }

        PaymentTransaction tx = optionalTx.get();
        if (tx.getPaymentStatus() != PaymentStatus.PAID) {
            return;
        }
        if (tx.getSettlementStatus() == SettlementStatus.COMPLETED
                || tx.getSettlementStatus() == SettlementStatus.REQUESTED) {
            return;
        }

        Runnable requestPayout = () -> requestPayoutAfterCommit(application.getId(), tx);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    requestPayout.run();
                }
            });
        } else {
            requestPayout.run();
        }
    }

    /** 환불이 진행 중이거나 끝난 결제인지 확인한다. */
    @Transactional(readOnly = true)
    public boolean isRefundStarted(PartyApplication application) {
        return findByOrderId(application.getOrderId())
                .map(PaymentTransaction::getPaymentStatus)
                .filter(status -> status == PaymentStatus.REFUND_REQUESTED || status == PaymentStatus.CANCELED)
                .isPresent();
    }

    @Transactional(readOnly = true)
    public boolean isVerifiedCancellationFor(PartyApplication application) {
        if (application == null
                || !Boolean.TRUE.equals(application.getIsPaid())
                || application.getOrderId() == null
                || application.getOrderId().isBlank()) {
            return false;
        }
        PaymentTransaction tx = paymentTransactionRepository.findByOrderId(application.getOrderId()).orElse(null);
        if (tx == null) {
            return false;
        }
        validator.requireCompleteTransactionMatchesApplication(tx, application);
        if (tx.getPaymentStatus() != PaymentStatus.CANCELED) {
            return false;
        }
        validator.requirePersistedProviderCancellationProof(tx);
        return true;
    }

    private void requestPayoutAfterCommit(Long applicationId, PaymentTransaction tx) {
        readOnlyVerificationPolicy.requireWritable();
        try {
            payoutService.requestPayout(tx);
        } catch (RuntimeException e) {
            log.error(
                    "[Payment] 승인 후 정산 요청 처리 중 오류: applicationId={}, paymentTransactionId={}",
                    applicationId,
                    tx.getId(),
                    e);
        }
    }

    /** 호출자가 이미 환불을 선점한 경우(거절 신청 자동 환불)에 사용한다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PartyApplicationDTO.CancelResponse processCancellation(
            PartyApplication application,
            PartyApplicationDTO.CancelRequest request) {
        return executeCancellation(prepare(application, request, cancellationIntentService::prepare));
    }

    /**
     * 환불 요청을 저장하고 REFUND_REQUESTED 로 선점한다. 결제사는 호출하지 않으므로
     * 신청 행을 잠근 트랜잭션 안에서 호출할 수 있다.
     */
    public CancellationPlan prepareCancellation(
            PartyApplication application,
            PartyApplicationDTO.CancelRequest request) {
        return prepare(application, request, cancellationIntentService::claim);
    }

    private CancellationPlan prepare(
            PartyApplication application,
            PartyApplicationDTO.CancelRequest request,
            BiFunction<PaymentTransaction, PaymentCancellationIntentService.CancellationIntent,
                    PaymentCancellationIntentService.PreparedCancellation> persistIntent) {
        readOnlyVerificationPolicy.requireWritable();
        if (application == null || !Boolean.TRUE.equals(application.getIsPaid())) {
            return CancellationPlan.completed(PartyApplicationDTO.CancelResponse.builder()
                    .applicationId(application != null ? application.getId() : null)
                    .refundAmount(0)
                    .feeCharged(0)
                    .refundPolicyApplied("NO_PAYMENT")
                    .paymentStatus(null)
                    .settlementStatus(null)
                    .build());
        }

        if (application.getOrderId() == null || application.getOrderId().isBlank()) {
            throw new IllegalStateException("결제된 신청에 주문 ID가 없어 환불할 수 없습니다.");
        }

        PaymentTransaction tx = paymentTransactionRepository.findByOrderId(application.getOrderId())
                .orElse(null);

        if (tx == null && application.getPaymentKey() != null && !application.getPaymentKey().isBlank()) {
            tx = cancellationIntentService.createFallbackTransaction(application);
        }

        if (tx == null) {
            throw new IllegalStateException("결제된 신청의 결제 트랜잭션을 찾을 수 없어 환불할 수 없습니다.");
        }

        validator.requireTransactionMatchesApplication(tx, application);

        if (tx.getPaymentStatus() == PaymentStatus.CANCELED) {
            validator.requireCompleteTransactionMatchesApplication(tx, application);
            validator.requirePersistedProviderCancellationProof(tx);
            return CancellationPlan.completed(buildExistingCanceledResponse(application.getId(), tx));
        }

        PaymentCancellationIntentService.CancellationIntent proposed = resolveCancellationIntent(tx, request);
        PaymentCancellationIntentService.PreparedCancellation prepared = persistIntent.apply(
                tx,
                proposed);
        tx = prepared.transaction();
        PaymentCancellationIntentService.CancellationIntent intent = prepared.intent();
        validator.requireTransactionMatchesApplication(tx, application);
        if (tx.getPaymentStatus() == PaymentStatus.CANCELED) {
            validator.requireCompleteTransactionMatchesApplication(tx, application);
            validator.requirePersistedProviderCancellationProof(tx);
            return CancellationPlan.completed(buildExistingCanceledResponse(application.getId(), tx));
        }

        return new CancellationPlan(application.getId(), tx, intent, null);
    }

    /** 결제사 환불을 실행한다. 저장 단계는 각자 짧은 트랜잭션을 사용한다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PartyApplicationDTO.CancelResponse executeCancellation(CancellationPlan plan) {
        if (plan.completed() != null) {
            return plan.completed();
        }
        Long applicationId = plan.applicationId();
        PaymentTransaction tx = plan.transaction();
        PaymentCancellationIntentService.CancellationIntent intent = plan.intent();
        try {
            PaymentProviderCancellationVerifier.ProviderCancellation currentCancellation =
                    cancellationVerifier.resolveProviderCancellation(
                            tx,
                            tossPaymentService.getPayment(tx.getPaymentKey()));
            if (!currentCancellation.verified()) {
                throw new IllegalStateException("결제사의 현재 취소 금액을 확인할 수 없습니다.");
            }
            if (currentCancellation.provesAtLeast(intent.refundAmount())) {
                return finalizeReconciledCancellation(
                        applicationId,
                        tx,
                        intent,
                        currentCancellation);
            }
            int cancelAmount = Math.max(
                    0,
                    intent.refundAmount() - currentCancellation.canceledAmount());
            TossPaymentDTO.CancelResponse providerResponse = tossPaymentService.cancelPayment(
                    tx.getPaymentKey(),
                    "메이트 취소 처리: " + intent.reasonType(),
                    cancelAmount);

            PaymentProviderCancellationVerifier.ProviderCancellation cancellation =
                    cancellationVerifier.resolveProviderCancellation(tx, providerResponse);
            if (!cancellation.provesAtLeast(intent.refundAmount())) {
                cancellation = cancellationVerifier.resolveProviderCancellation(
                        tx,
                        tossPaymentService.getPayment(tx.getPaymentKey()));
            }
            return finalizeReconciledCancellation(applicationId, tx, intent, cancellation);
        } catch (RuntimeException e) {
            if (cancellationVerifier.isAlreadyCancelledByProvider(e)) {
                try {
                    PaymentProviderCancellationVerifier.ProviderCancellation cancellation =
                            cancellationVerifier.resolveProviderCancellation(
                                    tx,
                                    tossPaymentService.getPayment(tx.getPaymentKey()));
                    return finalizeReconciledCancellation(applicationId, tx, intent, cancellation);
                } catch (RuntimeException reconciliationFailure) {
                    tx = cancellationIntentService.markRefundFailed(tx);
                    metricsService.recordRefund("failed");
                    throw reconciliationFailure;
                }
            }
            tx = cancellationIntentService.markRefundFailed(tx);
            metricsService.recordRefund("failed");
            throw e;
        }
    }

    private PaymentCancellationIntentService.CancellationIntent resolveCancellationIntent(
            PaymentTransaction tx,
            PartyApplicationDTO.CancelRequest request) {
        if (tx.getCancellationRequestedAt() != null
                && tx.getRequestedRefundAmount() != null
                && tx.getRequestedFeeAmount() != null
                && tx.getCancelReasonType() != null
                && tx.getRefundPolicyApplied() != null) {
            return new PaymentCancellationIntentService.CancellationIntent(
                    tx.getCancelReasonType(),
                    tx.getCancelMemo(),
                    tx.getRequestedRefundAmount(),
                    tx.getRequestedFeeAmount(),
                    tx.getRefundPolicyApplied(),
                    true);
        }

        CancelReasonType reasonType = request != null && request.getCancelReasonType() != null
                ? request.getCancelReasonType()
                : CancelReasonType.BUYER_CHANGED_MIND;
        CancelPolicyService.RefundDecision decision = cancelPolicyService.decide(tx.getGrossAmount(), reasonType);

        return new PaymentCancellationIntentService.CancellationIntent(
                reasonType,
                request != null ? request.getCancelMemo() : null,
                decision.refundAmount(),
                decision.feeAmount(),
                decision.policyApplied(),
                false);
    }

    private PartyApplicationDTO.CancelResponse finalizeReconciledCancellation(
            Long applicationId,
            PaymentTransaction tx,
            PaymentCancellationIntentService.CancellationIntent intent,
            PaymentProviderCancellationVerifier.ProviderCancellation cancellation) {
        if (!cancellation.provesAtLeast(intent.refundAmount())) {
            throw new IllegalStateException("결제사 취소 금액이 요청된 환불 금액보다 작습니다.");
        }

        tx = cancellationIntentService.finalizeReconciledCancellation(
                tx,
                cancellation.canceledAmount());
        metricsService.recordRefund(intent.policyApplied());
        return validator.buildCancelResponse(applicationId, tx);
    }

    private PaymentTransaction createPaymentTransaction(PartyApplication application, PaymentIntent intent, String paymentKey) {
        Party party = partyRepository.findById(application.getPartyId())
                .orElseThrow(() -> new PartyNotFoundException(application.getPartyId()));

        int grossAmount = application.getDepositAmount() != null ? application.getDepositAmount() : 0;
        PaymentFlowType flowType = validator.resolveFlowType(application, intent);

        PaymentTransaction tx = PaymentTransaction.builder()
                .partyId(application.getPartyId())
                .applicationId(application.getId())
                .buyerUserId(application.getApplicantId())
                .sellerUserId(party.getHostId())
                .flowType(flowType)
                .orderId(application.getOrderId())
                .paymentKey(paymentKey)
                .grossAmount(grossAmount)
                .feeAmount(0)
                .refundAmount(0)
                .netAmount(grossAmount)
                .paymentStatus(PaymentStatus.PAID)
                .settlementStatus(SettlementStatus.PENDING)
                .build();

        return paymentTransactionRepository.save(tx);
    }

    private PartyApplicationDTO.CancelResponse buildExistingCanceledResponse(
            Long applicationId,
            PaymentTransaction tx) {
        if (tx.getSettlementStatus() == SettlementStatus.REFUNDED_AFTER_SETTLEMENT) {
            int originalPaidAmount = Math.max(
                    0,
                    Objects.requireNonNullElse(tx.getGrossAmount(), 0));
            sellerRecoveryService.recordSettledRefund(tx, originalPaidAmount);
        }
        return validator.buildCancelResponse(applicationId, tx);
    }

    private PaymentTransaction findExistingTransaction(String orderId, String paymentKey) {
        PaymentTransaction existingByOrderId = paymentTransactionRepository.findByOrderIdForUpdate(orderId)
                .orElse(null);
        if (existingByOrderId != null) {
            return existingByOrderId;
        }

        return paymentTransactionRepository.findByPaymentKeyForUpdate(paymentKey)
                .orElse(null);
    }

    public record CancellationPlan(
            Long applicationId,
            PaymentTransaction transaction,
            PaymentCancellationIntentService.CancellationIntent intent,
            PartyApplicationDTO.CancelResponse completed) {

        static CancellationPlan completed(PartyApplicationDTO.CancelResponse response) {
            return new CancellationPlan(response.getApplicationId(), null, null, response);
        }
    }
}
