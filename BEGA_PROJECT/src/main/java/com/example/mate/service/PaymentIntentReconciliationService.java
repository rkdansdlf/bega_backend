package com.example.mate.service;

import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentIntent.IntentStatus;
import com.example.mate.exception.TossPaymentException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PaymentIntentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.jobs.annotations.Job;
import com.example.common.jobs.JobSubmissionGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentIntentReconciliationService {

    private final PaymentIntentRepository paymentIntentRepository;
    private final PartyApplicationRepository applicationRepository;
    private final TossPaymentService tossPaymentService;
    private final PaymentMetricsService paymentMetricsService;
    private final JobSubmissionGateway jobScheduler;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    private record CancelClaim(Long intentId, String paymentKey, Integer expectedAmount) {
    }

    public void reconcileSingleIntent(Long intentId) {
        jobScheduler.requireWritable();
        CancelClaim claim = inShortTransaction(() -> paymentIntentRepository.findByIdForUpdate(intentId)
                .filter(intent -> !PaymentIntentService.SETTLED_STATUSES.contains(intent.getStatus()))
                .map(this::claimCancellation)
                .orElse(null));
        if (claim == null) {
            return;
        }

        try {
            cancelAtProvider(claim, "정합성 점검: 미완료 신청 결제 취소");
        } catch (RuntimeException e) {
            if (recordFailure(claim.intentId(), e.getClass().getSimpleName(), e.getMessage())) {
                enqueueCompensationRetry(claim.intentId(), 1);
            }
            return;
        }
        recordCanceled(claim.intentId());
    }

    @Job(name = "Reconcile Toss Payment Intents - Retry Compensation")
    public void retryCompensation(Long intentId, int attempt) {
        jobScheduler.requireWritable();
        CancelClaim claim = inShortTransaction(() -> {
            PaymentIntent intent = paymentIntentRepository.findByIdForUpdate(intentId).orElse(null);
            if (intent == null || PaymentIntentService.SETTLED_STATUSES.contains(intent.getStatus())) {
                return null;
            }
            if (attempt > 5) {
                intent.setStatus(IntentStatus.CANCEL_FAILED);
                intent.setFailureCode("MAX_RETRY_REACHED");
                intent.setFailureMessage("보상 취소 재시도 횟수 초과");
                paymentIntentRepository.save(intent);
                paymentMetricsService.recordCompensation("fail");
                return null;
            }
            return claimCancellation(intent);
        });
        if (claim == null) {
            return;
        }

        try {
            cancelAtProvider(claim, "보상 재시도: 파티 신청 생성 실패 결제 취소");
        } catch (RuntimeException e) {
            String failureCode = e instanceof TossPaymentException tpEx
                    ? String.valueOf(tpEx.getStatusCode())
                    : e.getClass().getSimpleName();
            if (recordFailure(intentId, failureCode, e.getMessage()) && attempt < 5) {
                enqueueCompensationRetry(intentId, attempt + 1);
            }
            log.error("[PaymentIntent] 재시도 취소 실패: intentId={}, attempt={}", intentId, attempt, e);
            return;
        }
        recordCanceled(intentId);
        log.info("[PaymentIntent] 재시도 취소 성공: intentId={}, attempt={}", intentId, attempt);
    }

    /**
     * 잠금을 쥔 트랜잭션 안에서 호출한다. CANCEL_REQUESTED 로 남겨 두면 Toss 호출 중에
     * 같은 결제로 신청이 생성되지 않고, 중간에 중단돼도 다음 정합성 점검이 다시 처리한다.
     */
    private CancelClaim claimCancellation(PaymentIntent intent) {
        if (applicationRepository.findByOrderId(intent.getOrderId()).isPresent()) {
            intent.setStatus(IntentStatus.APPLICATION_CREATED);
            paymentIntentRepository.save(intent);
            return null;
        }
        if (intent.getPaymentKey() == null || intent.getPaymentKey().isBlank()) {
            return null;
        }
        intent.setStatus(IntentStatus.CANCEL_REQUESTED);
        paymentIntentRepository.save(intent);
        return new CancelClaim(intent.getId(), intent.getPaymentKey(), intent.getExpectedAmount());
    }

    private void cancelAtProvider(CancelClaim claim, String reason) {
        PaymentIntentCancellationProof.requireFullCancellation(
                claim.paymentKey(),
                claim.expectedAmount(),
                tossPaymentService.cancelPayment(claim.paymentKey(), reason, claim.expectedAmount()));
    }

    private void recordCanceled(Long intentId) {
        updateUnsettledIntent(intentId, intent -> {
            intent.setStatus(IntentStatus.CANCELED);
            intent.setCanceledAt(Instant.now());
        });
        paymentMetricsService.recordCompensation("success");
    }

    private boolean recordFailure(Long intentId, String failureCode, String failureMessage) {
        boolean recorded = updateUnsettledIntent(intentId, intent -> {
            intent.setStatus(IntentStatus.CANCEL_FAILED);
            intent.setFailureCode(failureCode);
            intent.setFailureMessage(failureMessage);
        });
        if (recorded) {
            paymentMetricsService.recordCompensation("fail");
        }
        return recorded;
    }

    /** Toss 호출 동안 다른 작업이 상태를 확정했다면 덮어쓰지 않는다. */
    private boolean updateUnsettledIntent(Long intentId, Consumer<PaymentIntent> update) {
        return inShortTransaction(() -> {
            PaymentIntent intent = paymentIntentRepository.findByIdForUpdate(intentId).orElse(null);
            if (intent == null || PaymentIntentService.SETTLED_STATUSES.contains(intent.getStatus())) {
                return false;
            }
            update.accept(intent);
            paymentIntentRepository.save(intent);
            return true;
        });
    }

    private <T> T inShortTransaction(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> action.get());
    }

    private void enqueueCompensationRetry(Long intentId, int attempt) {
        long delaySeconds = Math.min(3600L, (long) Math.pow(2, Math.max(0, attempt - 1)) * 60L);
        jobScheduler.schedule(
                Instant.now().plusSeconds(delaySeconds),
                () -> retryCompensation(intentId, attempt));
    }

}
