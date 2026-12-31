package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.service.UserService;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.exception.PartyApplicationNotFoundException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PaymentIntentRepository;
import com.example.notification.entity.Notification;
import com.example.notification.service.NotificationService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 파티 신청의 승인·거절·취소 상태 전이와 비관적 잠금, 결제 취소·정산 연동을 담당한다.
 */
@Service
@RequiredArgsConstructor
public class PartyApplicationLifecycleService {

    private record LockedApplicationContext(PartyApplication application, PaymentIntent paymentIntent) {}

    /** 첫 트랜잭션의 결과. result 가 있으면 끝난 것이고, 없으면 refund 를 결제사에 요청해야 한다. */
    private record Phase<T>(T result, PaymentTransactionService.CancellationPlan refund) {}

    private final PartyApplicationRepository applicationRepository;
    private final PartyRepository partyRepository;
    private final PaymentIntentRepository paymentIntentRepository;
    private final PartyService partyService;
    private final NotificationService notificationService;
    private final UserService userService;
    private final PaymentTransactionService paymentTransactionService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Transactional
    public PartyApplicationDTO.Response approveApplication(
            Long applicationId, Long hostId, EntityManager entityManager) {
        PartyApplication observed = requireHostedApplication(applicationId, hostId);
        UserEntity applicant = userService.findUserByIdForUpdate(observed.getApplicantId());
        LockedApplicationContext context = requireHostedApplicationForUpdate(applicationId, hostId, entityManager);
        PartyApplication application = context.application();
        if (!Objects.equals(observed.getApplicantId(), application.getApplicantId())) {
            throw new PartyApplicationNotFoundException(applicationId);
        }
        Party lockedParty = partyRepository.findById(application.getPartyId())
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));

        if (lockedParty.getStatus() != Party.PartyStatus.PENDING
                && lockedParty.getStatus() != Party.PartyStatus.SELLING) {
            throw new InvalidApplicationStatusException("모집 중인 파티의 신청만 승인할 수 있습니다.");
        }

        if (!applicant.isEnabled() || applicant.isPendingDeletion()) {
            throw new InvalidApplicationStatusException("탈퇴 예정이거나 비활성화된 사용자의 신청은 승인할 수 없습니다.");
        }

        if (application.getIsApproved()) {
            throw new InvalidApplicationStatusException("이미 승인된 신청입니다.");
        }

        if (application.getIsRejected()) {
            throw new InvalidApplicationStatusException("거절된 신청은 승인할 수 없습니다.");
        }

        if (Boolean.TRUE.equals(application.getIsPaid())
                && paymentTransactionService.isRefundStarted(application)) {
            throw new InvalidApplicationStatusException("환불이 진행된 신청은 승인할 수 없습니다.");
        }

        application.setIsApproved(true);
        application.setApprovedAt(Instant.now());

        // 파티 참여 인원 증가
        partyService.incrementParticipants(application.getPartyId());

        PartyApplication savedApplication = applicationRepository.save(application);
        paymentTransactionService.requestSettlementOnApproval(savedApplication);

        // 신청자에게 알림 발송
        notificationService.createNotification(
                application.getApplicantId(),
                Notification.NotificationType.APPLICATION_APPROVED,
                "참여 승인 완료",
                "파티 참여 신청이 승인되었습니다!",
                application.getPartyId());

        PartyApplicationDTO.Response response = toResponse(savedApplication);
        paymentTransactionService.enrichResponse(response);
        return response;
    }

    /**
     * 결제사 환불은 트랜잭션 밖에서 호출한다: 검증과 환불 선점 → 환불 → 다시 잠그고 거절 반영.
     */
    public PartyApplicationDTO.Response rejectApplication(
            Long applicationId, Long hostId, EntityManager entityManager) {
        Phase<PartyApplicationDTO.Response> phase = inTransaction(() -> {
            LockedApplicationContext context = requireHostedApplicationForUpdate(applicationId, hostId, entityManager);
            PartyApplication application = context.application();

            if (application.getIsApproved()) {
                throw new InvalidApplicationStatusException("승인된 신청은 거절할 수 없습니다.");
            }

            if (application.getIsRejected()) {
                throw new InvalidApplicationStatusException("이미 거절된 신청입니다.");
            }

            if (!Boolean.TRUE.equals(application.getIsPaid())) {
                return new Phase<>(finishRejection(application), null);
            }

            PaymentTransactionService.CancellationPlan plan = paymentTransactionService.prepareCancellation(
                    application,
                    PartyApplicationDTO.CancelRequest.builder()
                            .cancelReasonType(CancelReasonType.SELLER_CHANGED_MIND)
                            .cancelMemo("호스트 신청 거절")
                            .build());
            return new Phase<>(null, plan);
        });
        if (phase.result() != null) {
            return phase.result();
        }

        PartyApplicationDTO.CancelResponse cancelResponse =
                paymentTransactionService.executeCancellation(phase.refund());
        if (cancelResponse == null || cancelResponse.getPaymentStatus() != PaymentStatus.CANCELED) {
            throw new InvalidApplicationStatusException("환불 완료를 확인할 수 없어 신청을 거절하지 않았습니다.");
        }

        return inTransaction(() -> {
            LockedApplicationContext context = requireHostedApplicationForUpdate(applicationId, hostId, entityManager);
            PartyApplication application = context.application();
            markIntentCanceled(context.paymentIntent());
            application.setIsPaid(false);
            return finishRejection(application);
        });
    }

    private PartyApplicationDTO.Response finishRejection(PartyApplication application) {
        // 환불하는 동안 파티 취소 등으로 이미 거절됐다면 결제 상태만 저장한다.
        boolean alreadyRejected = application.getIsRejected();
        if (!alreadyRejected) {
            application.setIsRejected(true);
            application.setRejectedAt(Instant.now());
        }

        PartyApplication savedApplication = applicationRepository.save(application);
        if (!alreadyRejected) {
            // 신청자에게 알림 발송
            notificationService.createNotification(
                    application.getApplicantId(),
                    Notification.NotificationType.APPLICATION_REJECTED,
                    "참여 신청 거절",
                    "파티 참여 신청이 거절되었습니다.",
                    application.getPartyId());
        }

        PartyApplicationDTO.Response response = toResponse(savedApplication);
        paymentTransactionService.enrichResponse(response);
        return response;
    }

    /**
     * 결제사 환불은 트랜잭션 밖에서 호출한다: 검증과 환불 선점 → 환불 → 다시 잠그고 신청 삭제.
     */
    public PartyApplicationDTO.CancelResponse cancelApplication(
            Long applicationId,
            Long applicantId,
            PartyApplicationDTO.CancelRequest cancelRequest,
            EntityManager entityManager) {
        Phase<PartyApplicationDTO.CancelResponse> phase = inTransaction(() -> {
            LockedApplicationContext context =
                    requireApplicantApplicationForUpdate(applicationId, applicantId, entityManager);
            PartyApplication application = context.application();
            PartyApplicationDTO.CancelRequest applicantCancelRequest = sanitizeApplicantCancelRequest(cancelRequest);

            requireCancellable(application);

            PaymentTransactionService.CancellationPlan plan =
                    paymentTransactionService.prepareCancellation(application, applicantCancelRequest);
            if (plan.completed() != null) {
                return new Phase<>(finishCancellation(context, plan.completed()), null);
            }
            return new Phase<>(null, plan);
        });
        if (phase.result() != null) {
            return phase.result();
        }

        PartyApplicationDTO.CancelResponse cancelResponse =
                paymentTransactionService.executeCancellation(phase.refund());

        return inTransaction(() -> {
            if (applicationRepository.findByIdAndApplicantId(applicationId, applicantId).isEmpty()) {
                return Objects.requireNonNull(cancelResponse);
            }
            return finishCancellation(
                    requireApplicantApplicationForUpdate(applicationId, applicantId, entityManager),
                    cancelResponse);
        });
    }

    private void requireCancellable(PartyApplication application) {
        // 거절된 신청은 취소 불필요
        if (application.getIsRejected()) {
            throw new InvalidApplicationStatusException("이미 거절된 신청입니다.");
        }

        Party party = partyRepository.findById(Objects.requireNonNull(application.getPartyId()))
                .orElseThrow(() -> new PartyNotFoundException(application.getPartyId()));
        boolean verifiedCancellationAlreadyPersisted = Boolean.TRUE.equals(application.getIsPaid())
                && paymentTransactionService.isVerifiedCancellationFor(application);

        // 승인 전: 자유롭게 취소 가능
        if (!application.getIsApproved()) {
            return;
        }

        // 승인 후: 경기 D-1까지만 취소 가능
        LocalDate today = LocalDate.now();
        long daysUntilGame = ChronoUnit.DAYS.between(today, party.getGameDate());

        if (daysUntilGame < 1 && !verifiedCancellationAlreadyPersisted) {
            throw new InvalidApplicationStatusException("경기 하루 전부터는 취소할 수 없습니다.");
        }

        // 체크인 이후에는 취소 불가
        if (!verifiedCancellationAlreadyPersisted && (party.getStatus() == Party.PartyStatus.CHECKED_IN ||
                party.getStatus() == Party.PartyStatus.COMPLETED)) {
            throw new InvalidApplicationStatusException("체크인 이후에는 참여를 취소할 수 없습니다.");
        }
    }

    private PartyApplicationDTO.CancelResponse finishCancellation(
            LockedApplicationContext context,
            PartyApplicationDTO.CancelResponse cancelResponse) {
        PartyApplication application = context.application();
        requireCompletedPaidCancellation(application, cancelResponse);
        markIntentCanceled(context.paymentIntent());

        // 환불하는 동안 파티 취소 등으로 거절됐다면 신청은 남기고 결제 상태만 정리한다.
        if (application.getIsRejected()) {
            application.setIsPaid(false);
            applicationRepository.save(application);
            return Objects.requireNonNull(cancelResponse);
        }

        // 승인된 신청 취소 시 참여 인원 감소
        if (application.getIsApproved()) {
            partyService.decrementParticipants(application.getPartyId());
        }

        // 신청 삭제
        applicationRepository.delete(application);
        return Objects.requireNonNull(cancelResponse);
    }

    private <T> T inTransaction(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }

    private PartyApplicationDTO.CancelRequest sanitizeApplicantCancelRequest(
            PartyApplicationDTO.CancelRequest request) {
        return PartyApplicationDTO.CancelRequest.builder()
                .cancelReasonType(CancelReasonType.BUYER_CHANGED_MIND)
                .cancelMemo(request != null ? request.getCancelMemo() : null)
                .build();
    }

    private PartyApplication requireHostedApplication(Long applicationId, Long hostId) {
        return applicationRepository.findByIdAndPartyHostId(Objects.requireNonNull(applicationId), hostId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
    }

    private LockedApplicationContext requireHostedApplicationForUpdate(
            Long applicationId, Long hostId, EntityManager entityManager) {
        Long requiredApplicationId = Objects.requireNonNull(applicationId);
        PartyApplication candidate = applicationRepository.findByIdAndPartyHostId(requiredApplicationId, hostId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        Long partyId = Objects.requireNonNull(candidate.getPartyId());
        PaymentIntent paymentIntent = lockLinkedIntent(candidate, entityManager);

        partyRepository.findByIdForUpdate(partyId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));

        PartyApplication locked = applicationRepository.findByIdAndPartyHostIdForUpdate(requiredApplicationId, hostId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
        if (!partyId.equals(locked.getPartyId())) {
            throw new PartyApplicationNotFoundException(applicationId);
        }
        requireApplicationIdentityUnchanged(candidate, locked, applicationId);
        return new LockedApplicationContext(locked, paymentIntent);
    }

    private LockedApplicationContext requireApplicantApplicationForUpdate(
            Long applicationId, Long applicantId, EntityManager entityManager) {
        Long requiredApplicationId = Objects.requireNonNull(applicationId);
        PartyApplication candidate = applicationRepository.findByIdAndApplicantId(requiredApplicationId, applicantId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        Long partyId = Objects.requireNonNull(candidate.getPartyId());
        PaymentIntent paymentIntent = lockLinkedIntent(candidate, entityManager);

        partyRepository.findByIdForUpdate(partyId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));

        PartyApplication locked = applicationRepository.findByIdAndApplicantIdForUpdate(
                        requiredApplicationId, applicantId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
        if (!partyId.equals(locked.getPartyId())) {
            throw new PartyApplicationNotFoundException(applicationId);
        }
        requireApplicationIdentityUnchanged(candidate, locked, applicationId);
        return new LockedApplicationContext(locked, paymentIntent);
    }

    private PaymentIntent lockLinkedIntent(PartyApplication application, EntityManager entityManager) {
        String orderId = application.getOrderId();
        if (orderId == null || orderId.isBlank()) {
            return null;
        }
        PaymentIntent observed = paymentIntentRepository.findByOrderId(orderId).orElse(null);
        if (observed == null) {
            return null;
        }
        if (!Objects.equals(observed.getApplicantId(), application.getApplicantId())
                || !Objects.equals(observed.getPartyId(), application.getPartyId())) {
            throw new InvalidApplicationStatusException("결제 요청과 신청 소유자가 일치하지 않습니다.");
        }
        PaymentIntent locked = paymentIntentRepository
                .findByOrderIdAndApplicantIdForUpdate(orderId, application.getApplicantId())
                .orElseThrow(() -> new InvalidApplicationStatusException("연결된 결제 요청을 잠글 수 없습니다."));
        entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
        if (!Objects.equals(locked.getApplicantId(), application.getApplicantId())
                || !Objects.equals(locked.getPartyId(), application.getPartyId())
                || !Objects.equals(locked.getOrderId(), orderId)) {
            throw new InvalidApplicationStatusException("결제 요청과 신청 정보가 일치하지 않습니다.");
        }
        if (Boolean.TRUE.equals(application.getIsPaid())
                && (!Objects.equals(locked.getPaymentKey(), application.getPaymentKey())
                        || !Objects.equals(locked.getExpectedAmount(), application.getDepositAmount()))) {
            throw new InvalidApplicationStatusException("결제 금액 또는 결제 키가 신청 정보와 일치하지 않습니다.");
        }
        return locked;
    }

    private void requireApplicationIdentityUnchanged(
            PartyApplication candidate,
            PartyApplication locked,
            Long applicationId) {
        if (!Objects.equals(candidate.getPartyId(), locked.getPartyId())
                || !Objects.equals(candidate.getApplicantId(), locked.getApplicantId())
                || !Objects.equals(candidate.getOrderId(), locked.getOrderId())
                || !Objects.equals(candidate.getPaymentKey(), locked.getPaymentKey())) {
            throw new PartyApplicationNotFoundException(applicationId);
        }
    }

    private void requireCompletedPaidCancellation(
            PartyApplication application,
            PartyApplicationDTO.CancelResponse response) {
        if (Boolean.TRUE.equals(application.getIsPaid())
                && (response == null || response.getPaymentStatus() != PaymentStatus.CANCELED)) {
            throw new InvalidApplicationStatusException("환불 완료를 확인할 수 없어 신청을 취소하지 않았습니다.");
        }
    }

    private void markIntentCanceled(PaymentIntent paymentIntent) {
        if (paymentIntent == null) {
            return;
        }
        paymentIntent.setStatus(PaymentIntent.IntentStatus.CANCELED);
        paymentIntent.setCanceledAt(Instant.now());
        paymentIntentRepository.save(paymentIntent);
    }

    private PartyApplicationDTO.Response toResponse(PartyApplication application) {
        PartyApplicationDTO.Response response = Objects.requireNonNull(PartyApplicationDTO.Response.from(application));
        if (application.getApplicantId() != null) {
            response.setApplicantHandle(resolveUserHandle(application.getApplicantId()));
        }
        return response;
    }

    private String resolveUserHandle(Long userId) {
        if (userId == null) {
            return null;
        }
        return userService.findUserById(userId).getHandle();
    }
}
