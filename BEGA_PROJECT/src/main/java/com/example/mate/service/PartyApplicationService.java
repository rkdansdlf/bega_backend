package com.example.mate.service;

import com.example.common.readonly.ReadOnlyVerificationPolicy;

import com.example.auth.entity.UserEntity;
import com.example.auth.service.UserService;
import com.example.common.exception.AuthenticationRequiredException;
import com.example.common.exception.BadRequestBusinessException;
import com.example.kbo.service.TicketVerificationTokenStore;
import com.example.kbo.util.TicketTeamNormalizer;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.entity.PaymentStatus;
import com.example.mate.exception.DuplicateApplicationException;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.exception.PartyApplicationNotFoundException;
import com.example.mate.exception.PartyFullException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PaymentIntentRepository;
import com.example.mate.repository.PartyReviewRepository;
import com.example.notification.service.NotificationService;
import com.example.notification.entity.Notification;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PartyApplicationService {

    private record LockedApplicationContext(PartyApplication application, PaymentIntent paymentIntent) {}

    public record PaymentCreationResult(PartyApplicationDTO.Response response, boolean created) {}

    private final PartyApplicationRepository applicationRepository;
    private final PartyRepository partyRepository;
    private final PaymentIntentRepository paymentIntentRepository;
    private final PartyReviewRepository partyReviewRepository;
    private final PartyService partyService;
    private final NotificationService notificationService;
    private final UserService userService;
    private final TicketVerificationTokenStore ticketVerificationTokenStore;
    private final PaymentTransactionService paymentTransactionService;
    private final MatePaymentModeService matePaymentModeService;
    private final ReadOnlyVerificationPolicy readOnlyVerificationPolicy;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${payment.selling.enforced:true}")
    private boolean sellingPaymentEnforced;

    @Value("${mate.auth.require-social-verification:true}")
    private boolean requireSocialVerification;

    /**
     * 신청 생성 (Principal 기반 legacy adapter)
     */
    @Transactional
    public PartyApplicationDTO.Response createApplication(PartyApplicationDTO.Request request, Principal principal) {
        readOnlyVerificationPolicy.requireWritable();
        return createApplication(request, resolveUserId(principal), principal.getName());
    }

    @Transactional
    public PartyApplicationDTO.Response createApplication(PartyApplicationDTO.Request request, Long userId) {
        readOnlyVerificationPolicy.requireWritable();
        return createApplication(request, userId, null);
    }

    private PartyApplicationDTO.Response createApplication(
            PartyApplicationDTO.Request request,
            Long userId,
            String principalName) {
        try {
            preflightPartyStatus(request, null);
            userService.findUserByIdForUpdate(requireUserId(userId));
            ApplicationCreationContext context = prepareCreationContext(request, userId, null);
            validateFullPaymentPolicy(request, context.party());
            ApplicationPaymentSnapshot paymentSnapshot = resolveApplicationPaymentSnapshot(request, context.party());

            PartyApplication application = PartyApplication.builder()
                    .partyId(request.getPartyId())
                    .applicantId(context.applicantId())
                    .applicantName(context.applicantName())
                    .applicantBadge(context.applicantBadge())
                    .applicantRating(context.applicantRating())
                    .message(request.getMessage())
                    .depositAmount(paymentSnapshot.amount())
                    .paymentType(paymentSnapshot.paymentType())
                    .ticketVerified(context.ticketVerified())
                    .ticketImageUrl(request.getTicketImageUrl())
                    .isPaid(false)
                    .isApproved(false)
                    .isRejected(false)
                    .responseDeadline(context.deadline())
                    .build();

            PartyApplication savedApplication = Objects.requireNonNull(applicationRepository.saveAndFlush(application));
            notifyHostOnApplicationSafely(context.party(), context.applicantName(), savedApplication.getPartyId());
            return toResponse(savedApplication);
        } catch (RuntimeException e) {
            log.error("[Application] createApplication failed: partyId={}, userId={}, paymentType={}",
                    request.getPartyId(),
                    userId,
                    request.getPaymentType(),
                    e);
            throw e;
        }
    }

    /**
     * 하위 호환용 (principal 없이 호출되는 내부 용도)
     */
    @Transactional
    public PartyApplicationDTO.Response createApplication(PartyApplicationDTO.Request request) {
        throw new AuthenticationRequiredException("인증 정보가 없습니다.");
    }

    /**
     * Toss Payments 결제 승인 후 파티 신청 생성.
     * isPaid=true로 저장하며, paymentKey와 orderId를 기록합니다.
     */
    @Transactional
    public PartyApplicationDTO.Response createApplicationWithPayment(
            PartyApplicationDTO.Request request,
            Principal principal,
            String paymentKey,
            String orderId,
            Integer confirmedAmount,
            PartyApplication.PaymentType forcedPaymentType) {
        readOnlyVerificationPolicy.requireWritable();
        return createOrGetApplicationWithPayment(
                request,
                resolveUserId(principal),
                principal.getName(),
                paymentKey,
                orderId,
                confirmedAmount,
                forcedPaymentType).response();
    }

    @Transactional
    public PartyApplicationDTO.Response createApplicationWithPayment(
            PartyApplicationDTO.Request request,
            Long userId,
            String paymentKey,
            String orderId,
            Integer confirmedAmount,
            PartyApplication.PaymentType forcedPaymentType) {
        readOnlyVerificationPolicy.requireWritable();
        return createOrGetApplicationWithPayment(
                request,
                userId,
                paymentKey,
                orderId,
                confirmedAmount,
                forcedPaymentType).response();
    }

    @Transactional
    public PaymentCreationResult createOrGetApplicationWithPayment(
            PartyApplicationDTO.Request request,
            Principal principal,
            String paymentKey,
            String orderId,
            Integer confirmedAmount,
            PartyApplication.PaymentType forcedPaymentType) {
        readOnlyVerificationPolicy.requireWritable();
        return createOrGetApplicationWithPayment(
                request,
                resolveUserId(principal),
                principal.getName(),
                paymentKey,
                orderId,
                confirmedAmount,
                forcedPaymentType);
    }

    @Transactional
    public PaymentCreationResult createOrGetApplicationWithPayment(
            PartyApplicationDTO.Request request,
            Long applicantId,
            String paymentKey,
            String orderId,
            Integer confirmedAmount,
            PartyApplication.PaymentType forcedPaymentType) {
        readOnlyVerificationPolicy.requireWritable();
        return createOrGetApplicationWithPayment(
                request,
                applicantId,
                null,
                paymentKey,
                orderId,
                confirmedAmount,
                forcedPaymentType);
    }

    private PaymentCreationResult createOrGetApplicationWithPayment(
            PartyApplicationDTO.Request request,
            Long applicantId,
            String principalName,
            String paymentKey,
            String orderId,
            Integer confirmedAmount,
            PartyApplication.PaymentType forcedPaymentType) {
        if (orderId == null || orderId.isBlank()) {
            throw new InvalidApplicationStatusException("orderId는 필수입니다.");
        }
        if (paymentKey == null || paymentKey.isBlank()) {
            throw new InvalidApplicationStatusException("paymentKey는 필수입니다.");
        }
        if (confirmedAmount == null || confirmedAmount <= 0) {
            throw new InvalidApplicationStatusException("결제 금액이 올바르지 않습니다.");
        }

        preflightPartyStatus(request, forcedPaymentType);
        requireUserId(applicantId);
        userService.findUserByIdForUpdate(applicantId);
        paymentIntentRepository.findByOrderIdForUpdate(orderId);
        PartyApplication applicantIdExisting = resolveExistingPaymentApplication(orderId, paymentKey, applicantId);
        if (applicantIdExisting != null) {
            return new PaymentCreationResult(
                    toResponse(applicantIdExisting),
                    false);
        }

        if (request.getMessage() == null || request.getMessage().isBlank()) {
            request.setMessage("함께 즐거운 관람 부탁드립니다!");
        }

        ApplicationCreationContext context = prepareCreationContext(request, applicantId, forcedPaymentType);
        PartyApplication contextExisting = resolveExistingPaymentApplication(orderId, paymentKey,
                context.applicantId());
        if (contextExisting != null) {
            return new PaymentCreationResult(
                    toResponse(contextExisting),
                    false);
        }

        PartyApplication application = PartyApplication.builder()
                .partyId(request.getPartyId())
                .applicantId(context.applicantId())
                .applicantName(context.applicantName())
                .applicantBadge(context.applicantBadge())
                .applicantRating(context.applicantRating())
                .message(request.getMessage() != null ? request.getMessage() : "함께 즐거운 관람 부탁드립니다!")
                .depositAmount(confirmedAmount)
                .paymentType(forcedPaymentType)
                .ticketVerified(context.ticketVerified())
                .ticketImageUrl(request.getTicketImageUrl())
                .isPaid(true)
                .isApproved(false)
                .isRejected(false)
                .paymentKey(paymentKey)
                .orderId(orderId)
                .responseDeadline(context.deadline())
                .build();

        if (forcedPaymentType == PartyApplication.PaymentType.FULL) {
            if (sellingPaymentEnforced && context.party().getStatus() != Party.PartyStatus.SELLING) {
                throw new InvalidApplicationStatusException("SELLING 상태가 아닌 파티는 전액 결제를 지원하지 않습니다.");
            }
            application.setIsApproved(true);
            application.setApprovedAt(Instant.now());
            partyService.incrementParticipants(Objects.requireNonNull(request.getPartyId()));
        }

        PartyApplication savedApplication = Objects.requireNonNull(applicationRepository.save(application));
        notifyHostOnApplicationSafely(context.party(), context.applicantName(), savedApplication.getPartyId());
        return new PaymentCreationResult(
                toResponse(savedApplication),
                true);
    }

    // 파티별 신청 목록 조회
    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByPartyId(Long partyId, Principal principal) {
        return getApplicationsByPartyId(partyId, resolveUserId(principal), defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByPartyId(Long partyId, Principal principal, Pageable pageable) {
        return getApplicationsByPartyId(partyId, resolveUserId(principal), pageable);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByPartyId(Long partyId, Long userId) {
        return getApplicationsByPartyId(partyId, userId, defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByPartyId(Long partyId, Long userId, Pageable pageable) {
        Long requesterId = requireUserId(userId);
        Party party = requireHostedParty(partyId, requesterId);

        Page<PartyApplication> applications = applicationRepository.findByPartyId(
                party.getId(), requireBoundedPageable(pageable));
        return toPageResponse(applications, true);
    }

    // 특정 파티에 대한 내 신청 단건 조회
    @Transactional(readOnly = true)
    public PartyApplicationDTO.Response getMyApplicationByPartyId(Long partyId, Principal principal) {
        return getMyApplicationByPartyId(partyId, resolveUserId(principal));
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.Response getMyApplicationByPartyId(Long partyId, Long userId) {
        Long applicantId = requireUserId(userId);
        PartyApplicationDTO.Response response = applicationRepository.findByPartyIdAndApplicantId(partyId, applicantId)
                .map(this::toResponse)
                .orElse(null);
        paymentTransactionService.enrichResponse(response);
        return response;
    }

    // 신청자별 신청 목록 조회
    @Transactional(readOnly = true)
    private PartyApplicationDTO.PageResponse getApplicationsByApplicantId(Long applicantId, Pageable pageable) {
        return toPageResponse(applicationRepository.findByApplicantId(
                applicantId, requireBoundedPageable(pageable)), false);
    }

    // 내 신청 목록 조회 (Principal 기반)
    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getMyApplications(Principal principal) {
        return getMyApplications(resolveUserId(principal), defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getMyApplications(Principal principal, Pageable pageable) {
        return getMyApplications(resolveUserId(principal), pageable);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getMyApplications(Long userId) {
        return getMyApplications(userId, defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getMyApplications(Long userId, Pageable pageable) {
        return getApplicationsByApplicantId(requireUserId(userId), pageable);
    }

    // 대기중인 신청 목록 조회 (호스트 전용)
    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getPendingApplications(Long partyId, Principal principal) {
        return getPendingApplications(partyId, resolveUserId(principal), defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getPendingApplications(Long partyId, Principal principal, Pageable pageable) {
        return getPendingApplications(partyId, resolveUserId(principal), pageable);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getPendingApplications(Long partyId, Long userId) {
        return getPendingApplications(partyId, userId, defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getPendingApplications(Long partyId, Long userId, Pageable pageable) {
        Party party = requireHostedParty(partyId, requireUserId(userId));
        return toPageResponse(applicationRepository.findByPartyIdAndIsApprovedFalseAndIsRejectedFalse(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    // 승인된 신청 목록 조회 (호스트 전용)
    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApprovedApplications(Long partyId, Principal principal) {
        return getApprovedApplications(partyId, resolveUserId(principal), defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApprovedApplications(Long partyId, Principal principal, Pageable pageable) {
        return getApprovedApplications(partyId, resolveUserId(principal), pageable);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApprovedApplications(Long partyId, Long userId) {
        return getApprovedApplications(partyId, userId, defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApprovedApplications(Long partyId, Long userId, Pageable pageable) {
        Party party = requireHostedParty(partyId, requireUserId(userId));
        return toPageResponse(applicationRepository.findByPartyIdAndIsApprovedTrue(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    // 거절된 신청 목록 조회 (호스트 전용)
    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getRejectedApplications(Long partyId, Principal principal) {
        return getRejectedApplications(partyId, resolveUserId(principal), defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getRejectedApplications(Long partyId, Principal principal, Pageable pageable) {
        return getRejectedApplications(partyId, resolveUserId(principal), pageable);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getRejectedApplications(Long partyId, Long userId) {
        return getRejectedApplications(partyId, userId, defaultApplicationPageable());
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getRejectedApplications(Long partyId, Long userId, Pageable pageable) {
        Party party = requireHostedParty(partyId, requireUserId(userId));
        return toPageResponse(applicationRepository.findByPartyIdAndIsRejectedTrue(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    // 신청 승인
    @Transactional
    public PartyApplicationDTO.Response approveApplication(Long applicationId, Principal principal) {
        readOnlyVerificationPolicy.requireWritable();
        return approveApplication(applicationId, resolveUserId(principal));
    }

    @Transactional
    public PartyApplicationDTO.Response approveApplication(Long applicationId, Long userId) {
        readOnlyVerificationPolicy.requireWritable();
        Long hostId = requireUserId(userId);
        PartyApplication observed = requireHostedApplication(applicationId, hostId);
        UserEntity applicant = userService.findUserByIdForUpdate(observed.getApplicantId());
        LockedApplicationContext context = requireHostedApplicationForUpdate(applicationId, hostId);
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

    // 신청 거절
    @Transactional
    public PartyApplicationDTO.Response rejectApplication(Long applicationId, Principal principal) {
        readOnlyVerificationPolicy.requireWritable();
        return rejectApplication(applicationId, resolveUserId(principal));
    }

    @Transactional
    public PartyApplicationDTO.Response rejectApplication(Long applicationId, Long userId) {
        readOnlyVerificationPolicy.requireWritable();
        Long hostId = requireUserId(userId);
        LockedApplicationContext context = requireHostedApplicationForUpdate(applicationId, hostId);
        PartyApplication application = context.application();

        if (application.getIsApproved()) {
            throw new InvalidApplicationStatusException("승인된 신청은 거절할 수 없습니다.");
        }

        if (application.getIsRejected()) {
            throw new InvalidApplicationStatusException("이미 거절된 신청입니다.");
        }

        if (Boolean.TRUE.equals(application.getIsPaid())) {
            PartyApplicationDTO.CancelResponse cancelResponse = paymentTransactionService.processCancellation(
                    application,
                    PartyApplicationDTO.CancelRequest.builder()
                            .cancelReasonType(CancelReasonType.SELLER_CHANGED_MIND)
                            .cancelMemo("호스트 신청 거절")
                            .build());
            if (cancelResponse == null || cancelResponse.getPaymentStatus() != PaymentStatus.CANCELED) {
                throw new InvalidApplicationStatusException("환불 완료를 확인할 수 없어 신청을 거절하지 않았습니다.");
            }
            markIntentCanceled(context.paymentIntent());
            application.setIsPaid(false);
        }

        application.setIsRejected(true);
        application.setRejectedAt(Instant.now());

        PartyApplication savedApplication = applicationRepository.save(application);
        // 신청자에게 알림 발송
        notificationService.createNotification(
                application.getApplicantId(),
                Notification.NotificationType.APPLICATION_REJECTED,
                "참여 신청 거절",
                "파티 참여 신청이 거절되었습니다.",
                application.getPartyId());

        PartyApplicationDTO.Response response = toResponse(savedApplication);
        paymentTransactionService.enrichResponse(response);
        return response;
    }

    // 신청 취소 (신청자가 취소) — Principal 기반
    @Transactional
    public void cancelApplication(Long applicationId, Principal principal) {
        readOnlyVerificationPolicy.requireWritable();
        cancelApplication(applicationId, resolveUserId(principal));
    }

    @Transactional
    public void cancelApplication(Long applicationId, Long userId) {
        readOnlyVerificationPolicy.requireWritable();
        cancelApplication(applicationId, userId, PartyApplicationDTO.CancelRequest.builder()
                .cancelReasonType(CancelReasonType.BUYER_CHANGED_MIND)
                .build());
    }

    @Transactional
    public PartyApplicationDTO.CancelResponse cancelApplication(
            Long applicationId,
            Principal principal,
            PartyApplicationDTO.CancelRequest cancelRequest) {
        readOnlyVerificationPolicy.requireWritable();
        return cancelApplication(applicationId, resolveUserId(principal), cancelRequest);
    }

    @Transactional
    public PartyApplicationDTO.CancelResponse cancelApplication(
            Long applicationId,
            Long userId,
            PartyApplicationDTO.CancelRequest cancelRequest) {
        readOnlyVerificationPolicy.requireWritable();
        Long applicantId = requireUserId(userId);
        LockedApplicationContext context = requireApplicantApplicationForUpdate(applicationId, applicantId);
        PartyApplication application = context.application();
        PartyApplicationDTO.CancelRequest applicantCancelRequest = sanitizeApplicantCancelRequest(cancelRequest);

        // 거절된 신청은 취소 불필요
        if (application.getIsRejected()) {
            throw new InvalidApplicationStatusException("이미 거절된 신청입니다.");
        }

        Party party = partyRepository.findById(java.util.Objects.requireNonNull(application.getPartyId()))
                .orElseThrow(() -> new PartyNotFoundException(application.getPartyId()));
        boolean verifiedCancellationAlreadyPersisted = Boolean.TRUE.equals(application.getIsPaid())
                && paymentTransactionService.isVerifiedCancellationFor(application);

        // 승인 전: 자유롭게 취소 가능
        if (!application.getIsApproved()) {
            PartyApplicationDTO.CancelResponse cancelResponse = paymentTransactionService
                    .processCancellation(application, applicantCancelRequest);
            requireCompletedPaidCancellation(application, cancelResponse);
            markIntentCanceled(context.paymentIntent());
            applicationRepository.delete(application);
            return Objects.requireNonNull(cancelResponse);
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

        PartyApplicationDTO.CancelResponse cancelResponse = paymentTransactionService.processCancellation(
                application,
                applicantCancelRequest);
        requireCompletedPaidCancellation(application, cancelResponse);
        markIntentCanceled(context.paymentIntent());

        // 승인된 신청 취소 시 참여 인원 감소
        partyService.decrementParticipants(application.getPartyId());

        // 신청 삭제
        applicationRepository.delete(application);
        return Objects.requireNonNull(cancelResponse);
    }

    private PartyApplicationDTO.CancelRequest sanitizeApplicantCancelRequest(
            PartyApplicationDTO.CancelRequest request) {
        return PartyApplicationDTO.CancelRequest.builder()
                .cancelReasonType(CancelReasonType.BUYER_CHANGED_MIND)
                .cancelMemo(request != null ? request.getCancelMemo() : null)
                .build();
    }

    @Transactional(readOnly = true)
    public PartyApplication getApplicationEntity(Long applicationId) {
        // Trusted internal use only. User-facing flows must use owner-scoped helpers.
        return Objects.requireNonNull(applicationRepository.findById(java.util.Objects.requireNonNull(applicationId))
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId)));
    }

    private Party requireHostedParty(Long partyId, Long hostId) {
        return partyRepository.findByIdAndHostId(java.util.Objects.requireNonNull(partyId), hostId)
                .orElseThrow(() -> new PartyNotFoundException(partyId));
    }

    private PartyApplication requireHostedApplication(Long applicationId, Long hostId) {
        return applicationRepository.findByIdAndPartyHostId(java.util.Objects.requireNonNull(applicationId), hostId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
    }

    private LockedApplicationContext requireHostedApplicationForUpdate(Long applicationId, Long hostId) {
        Long requiredApplicationId = java.util.Objects.requireNonNull(applicationId);
        PartyApplication candidate = applicationRepository.findByIdAndPartyHostId(requiredApplicationId, hostId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        Long partyId = java.util.Objects.requireNonNull(candidate.getPartyId());
        PaymentIntent paymentIntent = lockLinkedIntent(candidate);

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

    private PartyApplication requireApplicantApplication(Long applicationId, Long applicantId) {
        return applicationRepository.findByIdAndApplicantId(java.util.Objects.requireNonNull(applicationId), applicantId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
    }

    private LockedApplicationContext requireApplicantApplicationForUpdate(Long applicationId, Long applicantId) {
        Long requiredApplicationId = java.util.Objects.requireNonNull(applicationId);
        PartyApplication candidate = applicationRepository.findByIdAndApplicantId(requiredApplicationId, applicantId)
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId));
        Long partyId = java.util.Objects.requireNonNull(candidate.getPartyId());
        PaymentIntent paymentIntent = lockLinkedIntent(candidate);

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

    private PaymentIntent lockLinkedIntent(PartyApplication application) {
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

    private ApplicationCreationContext prepareCreationContext(
            PartyApplicationDTO.Request request,
            Long applicantId,
            PartyApplication.PaymentType confirmedPaymentType) {
        requireUserId(applicantId);
        MateContentPolicyValidator.validateApplicationMessage(request.getMessage());

        Long partyId = java.util.Objects.requireNonNull(request.getPartyId());
        Party party = partyRepository.findByIdForUpdate(partyId)
                .orElseThrow(() -> new PartyNotFoundException(partyId));
        validatePartyStatusForApplication(party, request.getPaymentType(), confirmedPaymentType);
        UserEntity applicant = userService.findUserByIdForUpdate(applicantId);
        if (!applicant.isEnabled() || applicant.isPendingDeletion()) {
            throw new InvalidApplicationStatusException("탈퇴 예정이거나 비활성화된 사용자는 신청할 수 없습니다.");
        }
        String applicantName = applicant.getName();
        log.info("[Application] Resolved applicantId={}", applicantId);

        if (requireSocialVerification && !userService.isSocialVerified(applicantId)) {
            throw new com.example.common.exception.IdentityVerificationRequiredException(
                    "메이트에 신청하려면 카카오 또는 네이버 계정 연동이 필요합니다.");
        }

        applicationRepository.findByPartyIdAndApplicantId(partyId, applicantId)
                .ifPresent(app -> {
                    throw new DuplicateApplicationException(partyId, applicantId);
                });

        if (applicationRepository.existsByPartyIdAndApplicantIdAndIsRejectedTrue(
                partyId, applicantId)) {
            throw new InvalidApplicationStatusException("거절된 파티에 다시 신청할 수 없습니다.");
        }

        long pendingCount = applicationRepository.countByPartyIdAndIsApprovedFalseAndIsRejectedFalse(
                partyId);
        if (pendingCount >= 10) {
            throw new InvalidApplicationStatusException("이 파티의 대기 중인 신청이 최대(10건)에 도달했습니다.");
        }

        if (party.getCurrentParticipants() >= party.getMaxParticipants()) {
            throw new PartyFullException(partyId);
        }

        boolean ticketVerified = consumeAndValidateTicketToken(request, party, applicantId);
        Party.BadgeType badge = resolveBadge(applicantId, ticketVerified);
        Double applicantRating = resolveUserRating(applicantId);
        Instant deadline = Instant.now().plus(48, ChronoUnit.HOURS);
        return new ApplicationCreationContext(
                applicantId,
                applicantName,
                party,
                ticketVerified,
                badge,
                applicantRating,
                deadline);
    }

    private void validatePartyStatusForApplication(
            Party party,
            PartyApplication.PaymentType requestedPaymentType,
            PartyApplication.PaymentType confirmedPaymentType) {
        Party.PartyStatus partyStatus = party.getStatus();
        if (matePaymentModeService.isDirectTrade()) {
            if (partyStatus == Party.PartyStatus.PENDING || partyStatus == Party.PartyStatus.SELLING) {
                return;
            }
            throw new InvalidApplicationStatusException(
                    "모집 중이거나 판매 중인 파티만 신청할 수 있습니다.");
        }

        if (confirmedPaymentType == null
                && requestedPaymentType == PartyApplication.PaymentType.FULL
                && matePaymentModeService.isInAppPayment()
                && sellingPaymentEnforced) {
            throw new InvalidApplicationStatusException("전액 결제 신청은 결제 승인 API를 통해서만 생성할 수 있습니다.");
        }

        PartyApplication.PaymentType paymentType = confirmedPaymentType != null
                ? confirmedPaymentType
                : requestedPaymentType;
        boolean sellingFull = paymentType == PartyApplication.PaymentType.FULL;
        Party.PartyStatus requiredStatus = sellingFull
                ? Party.PartyStatus.SELLING
                : Party.PartyStatus.PENDING;
        if (partyStatus != requiredStatus) {
            throw new InvalidApplicationStatusException(sellingFull
                    ? "SELLING 상태 파티만 전액 결제를 진행할 수 있습니다."
                    : "모집 중인 파티만 예약금 결제를 진행할 수 있습니다.");
        }
    }

    private void preflightPartyStatus(
            PartyApplicationDTO.Request request,
            PartyApplication.PaymentType confirmedPaymentType) {
        Long partyId = Objects.requireNonNull(request.getPartyId());
        Party observedParty = partyRepository.findById(partyId)
                .orElseThrow(() -> new PartyNotFoundException(partyId));
        validatePartyStatusForApplication(observedParty, request.getPaymentType(), confirmedPaymentType);
    }

    private boolean consumeAndValidateTicketToken(
            PartyApplicationDTO.Request request,
            Party party,
            Long applicantId) {
        boolean isTicketVerified = false;
        String token = request.getVerificationToken();
        if (token == null || token.isBlank()) {
            return false;
        }

        com.example.kbo.dto.TicketInfo ticketInfo = ticketVerificationTokenStore.consumeToken(token);
        if (ticketInfo != null) {
            isTicketVerified = validateTicketMatch(ticketInfo, party);
            if (!isTicketVerified) {
                log.warn("[Application] Ticket match failed for party={} applicant={}",
                        request.getPartyId(), applicantId);
            }
        } else {
            log.warn("[Application] Invalid/expired verification token for party={}", request.getPartyId());
        }
        return isTicketVerified;
    }

    private void notifyHostOnApplication(Party party, String applicantName, Long partyId) {
        notificationService.createNotification(
                party.getHostId(),
                Notification.NotificationType.APPLICATION_RECEIVED,
                "새로운 참여 신청",
                applicantName + "님이 파티에 참여 신청했습니다.",
                partyId);
    }

    private void notifyHostOnApplicationSafely(Party party, String applicantName, Long partyId) {
        try {
            notifyHostOnApplication(party, applicantName, partyId);
        } catch (Exception e) {
            log.warn("[Application] Host notification failed but application is kept: partyId={}, hostId={}",
                    partyId, party.getHostId(), e);
        }
    }

    private void validateFullPaymentPolicy(PartyApplicationDTO.Request request, Party party) {
        if (request.getPaymentType() != PartyApplication.PaymentType.FULL) {
            return;
        }

        if (matePaymentModeService.isDirectTrade() && party.getStatus() != Party.PartyStatus.SELLING) {
            throw new InvalidApplicationStatusException("직거래 모드에서는 SELLING 상태에서만 전액 신청이 가능합니다.");
        }

        if (matePaymentModeService.isInAppPayment()) {
            if (sellingPaymentEnforced) {
                throw new InvalidApplicationStatusException("전액 결제 신청은 결제 승인 API를 통해서만 생성할 수 있습니다.");
            }
            return;
        }

        if (party.getStatus() != Party.PartyStatus.SELLING) {
            throw new InvalidApplicationStatusException("직거래 모드에서는 SELLING 상태에서만 전액 신청이 가능합니다.");
        }
    }

    private ApplicationPaymentSnapshot resolveApplicationPaymentSnapshot(PartyApplicationDTO.Request request, Party party) {
        if (!matePaymentModeService.isDirectTrade()) {
            return new ApplicationPaymentSnapshot(
                    request.getDepositAmount() != null ? request.getDepositAmount() : 0,
                    request.getPaymentType());
        }

        if (party.getStatus() == Party.PartyStatus.SELLING) {
            Integer sellingPrice = party.getPrice();
            if (sellingPrice == null || sellingPrice <= 0) {
                throw new InvalidApplicationStatusException("직거래 판매 파티의 거래 기준 금액이 올바르지 않습니다.");
            }
            return new ApplicationPaymentSnapshot(sellingPrice, PartyApplication.PaymentType.FULL);
        }

        Integer reservationDepositAmount = party.getReservationDepositAmount();
        Integer ticketPrice = party.getTicketPrice();
        int baselineAmount = reservationDepositAmount != null && reservationDepositAmount > 0
                ? reservationDepositAmount
                : (ticketPrice != null ? ticketPrice : 0);
        if (baselineAmount < 0) {
            throw new InvalidApplicationStatusException("직거래 파티의 티켓 가격이 올바르지 않습니다.");
        }
        return new ApplicationPaymentSnapshot(baselineAmount, PartyApplication.PaymentType.DEPOSIT);
    }

    private PartyApplication resolveExistingPaymentApplication(String orderId, String paymentKey, Long applicantId) {
        PartyApplication byOrderId = resolveExistingByOrderId(orderId, applicantId);
        if (byOrderId != null) {
            return byOrderId;
        }
        return resolveExistingByPaymentKey(paymentKey, applicantId);
    }

    private PartyApplication resolveExistingByOrderId(String orderId, Long applicantId) {
        if (orderId == null || orderId.isBlank()) {
            return null;
        }
        PartyApplication existing = applicationRepository.findByOrderIdForUpdate(orderId).orElse(null);
        if (existing == null) {
            return null;
        }
        if (existing.getApplicantId().equals(applicantId)) {
            return existing;
        }
        throw new InvalidApplicationStatusException("이미 사용된 orderId 입니다.");
    }

    private PartyApplication resolveExistingByPaymentKey(String paymentKey, Long applicantId) {
        if (paymentKey == null || paymentKey.isBlank()) {
            return null;
        }
        PartyApplication existing = applicationRepository.findByPaymentKeyForUpdate(paymentKey).orElse(null);
        if (existing == null) {
            return null;
        }
        if (existing.getApplicantId().equals(applicantId)) {
            return existing;
        }
        throw new InvalidApplicationStatusException("이미 사용된 paymentKey 입니다.");
    }

    private Long resolveUserId(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new AuthenticationRequiredException("인증 정보가 없습니다.");
        }
        String principalName = principal.getName();
        try {
            return Long.valueOf(principalName);
        } catch (NumberFormatException ignored) {
            return userService.getUserIdByEmail(principalName);
        }
    }

    private Long requireUserId(Long userId) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증 정보가 없습니다.");
        }
        return userId;
    }

    private PartyApplicationDTO.Response toResponse(PartyApplication application) {
        PartyApplicationDTO.Response response = Objects.requireNonNull(PartyApplicationDTO.Response.from(application));
        if (application.getApplicantId() != null) {
            response.setApplicantHandle(resolveUserHandle(application.getApplicantId()));
        }
        return response;
    }

    private Pageable defaultApplicationPageable() {
        return PageRequest.of(0, 30, Sort.by(Sort.Order.desc("id")));
    }

    private Pageable requireBoundedPageable(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()
                || pageable.getPageNumber() < 0
                || pageable.getPageSize() < 1
                || pageable.getPageSize() > 100) {
            throw new BadRequestBusinessException("INVALID_APPLICATION_PAGE", "page는 0 이상, size는 1~100 범위여야 합니다.");
        }
        return PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                Sort.by(Sort.Order.desc("id")));
    }

    private PartyApplicationDTO.PageResponse toPageResponse(
            Page<PartyApplication> applicationPage,
            boolean enrichPayments) {
        List<PartyApplicationDTO.Response> responses = applicationPage.getContent().stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
        if (enrichPayments) {
            paymentTransactionService.enrichResponses(responses);
        }
        return PartyApplicationDTO.PageResponse.builder()
                .content(responses)
                .number(applicationPage.getNumber())
                .size(applicationPage.getSize())
                .totalElements(applicationPage.getTotalElements())
                .totalPages(applicationPage.getTotalPages())
                .last(applicationPage.isLast())
                .build();
    }

    private String resolveUserHandle(Long userId) {
        if (userId == null) {
            return null;
        }
        return userService.findUserById(userId).getHandle();
    }

    // Verify that ticket information matches the party's game details
    /**
     * 서버 사이드 배지 결정.
     * - 티켓 인증 성공 → VERIFIED
     * - 과거 승인된 신청 3건 이상 → TRUSTED
     * - 그 외 → NEW
     */
    private Party.BadgeType resolveBadge(Long applicantId, boolean isTicketVerified) {
        if (isTicketVerified) {
            return Party.BadgeType.VERIFIED;
        }
        // 과거 승인된 신청 수 기반 TRUSTED 부여
        long approvedCount = applicationRepository.countByApplicantIdAndIsApprovedTrue(applicantId);
        if (approvedCount >= 3) {
            return Party.BadgeType.TRUSTED;
        }
        return Party.BadgeType.NEW;
    }

    private Double resolveUserRating(Long applicantId) {
        Double averageRating = partyReviewRepository.calculateAverageRating(applicantId);
        return averageRating != null ? averageRating : 5.0;
    }

    /**
     * OCR 결과와 파티 정보 매칭 검증.
     * TicketTeamNormalizer를 사용하여 팀 이름을 표준 teamId로 정규화 후 비교합니다.
     */
    private boolean validateTicketMatch(com.example.kbo.dto.TicketInfo ticketInfo, Party party) {
        if (ticketInfo == null)
            return false;

        // 날짜 매칭
        boolean dateMatch = false;
        try {
            if (ticketInfo.getDate() != null && !ticketInfo.getDate().isBlank()) {
                if (ticketInfo.getDate().equals(party.getGameDate().toString())) {
                    dateMatch = true;
                } else {
                    LocalDate ticketDate = LocalDate.parse(ticketInfo.getDate());
                    dateMatch = ticketDate.isEqual(party.getGameDate());
                }
            }
        } catch (Exception e) {
            log.warn("[TicketMatch] Date parsing failed for ticket date: {}", ticketInfo.getDate());
            if (ticketInfo.getDate() != null && ticketInfo.getDate().equals(party.getGameDate().toString())) {
                dateMatch = true;
            }
        }

        if (!dateMatch) {
            log.info("[TicketMatch] Date mismatch: ticket={} party={}",
                    ticketInfo.getDate(), party.getGameDate());
            return false;
        }

        // 팀 매칭 (TicketTeamNormalizer로 양쪽 모두 정규화 후 비교)
        String normalizedTicketHome = TicketTeamNormalizer.normalize(ticketInfo.getHomeTeam());
        String normalizedTicketAway = TicketTeamNormalizer.normalize(ticketInfo.getAwayTeam());
        String normalizedPartyHome = TicketTeamNormalizer.normalize(party.getHomeTeam());
        String normalizedPartyAway = TicketTeamNormalizer.normalize(party.getAwayTeam());

        boolean homeMatch = normalizedTicketHome != null && normalizedTicketHome.equalsIgnoreCase(normalizedPartyHome);
        boolean awayMatch = normalizedTicketAway != null && normalizedTicketAway.equalsIgnoreCase(normalizedPartyAway);

        if (!homeMatch || !awayMatch) {
            log.info("[TicketMatch] Team mismatch: ticket home={}/away={} vs party home={}/away={}",
                    normalizedTicketHome, normalizedTicketAway, normalizedPartyHome, normalizedPartyAway);
        }

        return homeMatch && awayMatch;
    }

    private record ApplicationCreationContext(
            Long applicantId,
            String applicantName,
            Party party,
            boolean ticketVerified,
            Party.BadgeType applicantBadge,
            Double applicantRating,
            Instant deadline) {
    }

    private record ApplicationPaymentSnapshot(
            Integer amount,
            PartyApplication.PaymentType paymentType) {
    }

}
