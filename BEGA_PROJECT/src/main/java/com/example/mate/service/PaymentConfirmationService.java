package com.example.mate.service;

import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentIntent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Slf4j
@Service
public class PaymentConfirmationService {

    private final TossPaymentService tossPaymentService;
    private final PartyApplicationService applicationService;
    private final PaymentIntentService paymentIntentService;
    private final PaymentTransactionService paymentTransactionService;
    private final PaymentMetricsService paymentMetricsService;
    private final PaymentConfirmCompatibilityValidator compatibilityValidator;

    @Autowired
    public PaymentConfirmationService(
            TossPaymentService tossPaymentService,
            PartyApplicationService applicationService,
            PaymentIntentService paymentIntentService,
            PaymentTransactionService paymentTransactionService,
            PaymentMetricsService paymentMetricsService,
            PaymentConfirmCompatibilityValidator compatibilityValidator) {
        this.tossPaymentService = tossPaymentService;
        this.applicationService = applicationService;
        this.paymentIntentService = paymentIntentService;
        this.paymentTransactionService = paymentTransactionService;
        this.paymentMetricsService = paymentMetricsService;
        this.compatibilityValidator = compatibilityValidator;
    }

    public PaymentConfirmationService(
            TossPaymentService tossPaymentService,
            PartyApplicationService applicationService,
            PaymentIntentService paymentIntentService,
            PaymentTransactionService paymentTransactionService,
            PaymentMetricsService paymentMetricsService) {
        this(
                tossPaymentService,
                applicationService,
                paymentIntentService,
                paymentTransactionService,
                paymentMetricsService,
                new PaymentConfirmCompatibilityValidator(
                        applicationService,
                        paymentIntentService,
                        paymentTransactionService));
    }

    public ConfirmationResult confirmTossPayment(
            TossPaymentDTO.ClientConfirmRequest request,
            Long applicantId) {
        log.info("[Payment] Toss 결제 승인 요청: orderId={}, partyId={}, intentId={}",
                request.getOrderId(), request.getPartyId(), request.getIntentId());

        PartyApplicationDTO.Response existingByOrderId = resolveExistingResponseOrThrow(request, applicantId);
        if (existingByOrderId != null) {
            PaymentIntent existingIntent = paymentIntentService.findIntentByOrderId(request.getOrderId()).orElse(null);
            if (existingIntent != null) {
                return paymentIntentService.withApplicantIntentLocked(
                        existingIntent.getId(),
                        applicantId,
                        lockedIntent -> {
                            if (compatibilityValidator.isReconciliationHeld(lockedIntent)) {
                                throw compatibilityValidator.reconciliationRequiredConflict();
                            }
                            if (compatibilityValidator.isClosedIntent(lockedIntent)) {
                                throw compatibilityValidator.paymentConflict(
                                        "PAYMENT_INTENT_ALREADY_CLOSED",
                                        "이미 종료된 결제 신청은 재사용할 수 없습니다.");
                            }
                            PartyApplicationDTO.Response currentApplication = resolveExistingResponseOrThrow(
                                    lockedIntent.getOrderId(), applicantId, request);
                            if (currentApplication == null) {
                                throw compatibilityValidator.paymentConflict(
                                        "PAYMENT_APPLICATION_ALREADY_CLOSED",
                                        "이미 종료된 신청은 다시 생성할 수 없습니다.");
                            }
                            compatibilityValidator.validateRequestCompatibilityWithExisting(
                                    currentApplication, request, lockedIntent);
                            compatibilityValidator.validateExistingPaymentKeyCompatibility(
                                    currentApplication, request, lockedIntent);
                            paymentTransactionService.enrichResponse(currentApplication);
                            paymentMetricsService.recordConfirm("retry");
                            return new ConfirmationResult(currentApplication, HttpStatus.OK);
                        });
            }
            compatibilityValidator.validateRequestCompatibilityWithExisting(existingByOrderId, request, null);
            compatibilityValidator.validateExistingPaymentKeyCompatibility(existingByOrderId, request, null);
            paymentTransactionService.enrichResponse(existingByOrderId);
            paymentMetricsService.recordConfirm("retry");
            return new ConfirmationResult(existingByOrderId, HttpStatus.OK);
        }

        PaymentIntent intent = paymentIntentService.resolveIntentForConfirm(request, applicantId);

        return confirmResolvedIntent(request, applicantId, intent);
    }

    private ConfirmationResult confirmResolvedIntent(
            TossPaymentDTO.ClientConfirmRequest request,
            Long applicantId,
            PaymentIntent intent) {
        compatibilityValidator.validateIntentAndRequestCompatibility(intent, request);

        PartyApplicationDTO.Response existingForIntent =
                resolveExistingResponseOrThrow(intent.getOrderId(), applicantId, request);
        if (existingForIntent != null) {
            return paymentIntentService.withApplicantIntentLocked(
                    intent.getId(),
                    applicantId,
                    lockedIntent -> {
                        if (compatibilityValidator.isReconciliationHeld(lockedIntent)) {
                            throw compatibilityValidator.reconciliationRequiredConflict();
                        }
                        if (compatibilityValidator.isClosedIntent(lockedIntent)) {
                            throw compatibilityValidator.paymentConflict(
                                    "PAYMENT_INTENT_ALREADY_CLOSED",
                                    "이미 종료된 결제 신청은 재사용할 수 없습니다.");
                        }
                        PartyApplicationDTO.Response currentApplication = resolveExistingResponseOrThrow(
                                lockedIntent.getOrderId(), applicantId, request);
                        if (currentApplication == null) {
                            throw compatibilityValidator.paymentConflict(
                                    "PAYMENT_APPLICATION_ALREADY_CLOSED",
                                    "이미 종료된 신청은 다시 생성할 수 없습니다.");
                        }
                        compatibilityValidator.validateRequestCompatibilityWithExisting(
                                currentApplication, request, lockedIntent);
                        compatibilityValidator.validateExistingPaymentKeyCompatibility(
                                currentApplication, request, lockedIntent);
                        paymentIntentService.markApplicationCreated(lockedIntent);
                        paymentTransactionService.enrichResponse(currentApplication);
                        paymentMetricsService.recordConfirm("retry");
                        return new ConfirmationResult(currentApplication, HttpStatus.OK);
                    });
        }

        PartyApplication.PaymentType requestedPaymentType = compatibilityValidator.resolveRequestedPaymentType(request);
        if (requestedPaymentType != null && intent.getPaymentType() != null
                && requestedPaymentType != intent.getPaymentType()) {
            throw compatibilityValidator.paymentConflict(
                    "PAYMENT_TYPE_SERVER_MISMATCH",
                    "요청한 결제 타입이 서버 계산값과 일치하지 않습니다.");
        }

        if (intent.getStatus() == PaymentIntent.IntentStatus.PREPARED
                || intent.getStatus() == PaymentIntent.IntentStatus.CONFIRMED
                || (intent.getStatus() == PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED
                        && paymentIntentService.hasVerifiedIdentityPaymentBinding(intent.getId()))) {
            request.setMessage(PaymentApplicationInputPreflight.validateAndResolveMessage(
                    request.getMessage(), request.getTicketImageUrl()));
        }

        ConfirmationAttempt confirmationAttempt = paymentIntentService.withApplicantConfirmationSerialized(
                applicantId,
                () -> {
                    boolean ambiguousRetry = paymentIntentService.reserveConfirmationAttempt(
                            intent.getId(), applicantId, request.getPaymentKey());
                    return paymentIntentService.withApplicantIntentLocked(
                            intent.getId(),
                            applicantId,
                            lockedIntent -> confirmLockedIntent(
                                    lockedIntent, request, applicantId, ambiguousRetry));
                });

        if (confirmationAttempt.identityMismatch()) {
            throw compatibilityValidator.paymentConflict(
                    "TOSS_CONFIRM_IDENTITY_MISMATCH_RECONCILIATION_REQUIRED",
                    "결제 승인 응답의 주문 정보가 일치하지 않아 확인이 필요합니다. 고객센터에 문의해주세요.");
        }
        if (confirmationAttempt.reconciliationRequired()) {
            throw compatibilityValidator.reconciliationRequiredConflict();
        }
        TossPaymentDTO.ConfirmResponse tossResponse = confirmationAttempt.response();

        try {
            PartyApplicationService.PaymentCreationResult applicationResult =
                    paymentIntentService.withConfirmedIntentForApplicationCreation(
                            intent.getId(),
                            applicantId,
                            tossResponse.getPaymentKey(),
                            lockedIntent -> {
                                PartyApplicationDTO.Request appRequest = PartyApplicationDTO.Request.builder()
                                        .partyId(lockedIntent.getPartyId())
                                        .message(request.getMessage())
                                        .depositAmount(lockedIntent.getExpectedAmount())
                                        .paymentType(lockedIntent.getPaymentType())
                                        .verificationToken(request.getVerificationToken())
                                        .ticketVerified(request.getTicketVerified())
                                        .ticketImageUrl(request.getTicketImageUrl())
                                        .build();
                                PartyApplicationService.PaymentCreationResult created = applicationService
                                        .createOrGetApplicationWithPayment(
                                                appRequest,
                                                applicantId,
                                                tossResponse.getPaymentKey(),
                                                tossResponse.getOrderId(),
                                                lockedIntent.getExpectedAmount(),
                                                lockedIntent.getPaymentType());
                                PartyApplication applicationEntity = applicationService
                                        .getApplicationEntity(created.response().getId());
                                paymentTransactionService.createOrGetOnConfirm(
                                        applicationEntity,
                                        lockedIntent,
                                        tossResponse.getPaymentKey());
                                if (Boolean.TRUE.equals(applicationEntity.getIsApproved())) {
                                    paymentTransactionService.requestSettlementOnApproval(applicationEntity);
                                }
                                paymentTransactionService.enrichResponse(created.response());
                                return created;
                            });
            PartyApplicationDTO.Response application = applicationResult.response();
            paymentMetricsService.recordConfirm("success");
            log.info("[Payment] 파티 신청 완료: applicationId={}, orderId={}", application.getId(), intent.getOrderId());
            HttpStatus responseStatus = applicationResult.created() ? HttpStatus.CREATED : HttpStatus.OK;
            return new ConfirmationResult(application, responseStatus);
        } catch (RuntimeException e) {
            paymentIntentService.compensateAfterApplicationFailure(intent.getId(), e);
            paymentMetricsService.recordConfirm("fail");
            throw e;
        }
    }

    private ConfirmationAttempt confirmLockedIntent(
            PaymentIntent lockedIntent,
            TossPaymentDTO.ClientConfirmRequest request,
            Long applicantId,
            boolean ambiguousRetry) {
        if (compatibilityValidator.isReconciliationHeld(lockedIntent)) {
            throw compatibilityValidator.reconciliationRequiredConflict();
        }
        compatibilityValidator.validateIntentAndRequestCompatibility(lockedIntent, request);
        if (lockedIntent.getStatus() == PaymentIntent.IntentStatus.CONFIRMED
                || lockedIntent.getStatus() == PaymentIntent.IntentStatus.APPLICATION_CREATED
                || paymentIntentService.hasVerifiedIdentityPaymentBinding(lockedIntent.getId())) {
            if (lockedIntent.getPaymentKey() == null
                    || lockedIntent.getPaymentKey().isBlank()
                    || (!lockedIntent.getPaymentKey().equals(request.getPaymentKey())
                            && !paymentIntentService.isVerifiedIdentityResolutionRetry(
                                    lockedIntent.getId(), request.getPaymentKey()))) {
                throw compatibilityValidator.paymentConflict(
                        "CONFIRMED_PAYMENT_KEY_MISMATCH",
                        "이미 승인된 결제 키와 요청 정보가 일치하지 않습니다.");
            }
            if (lockedIntent.getStatus() == PaymentIntent.IntentStatus.APPLICATION_CREATED) {
                PartyApplicationDTO.Response existingApplication = resolveExistingResponseOrThrow(
                        lockedIntent.getOrderId(), applicantId, request);
                if (existingApplication == null) {
                    throw compatibilityValidator.paymentConflict(
                            "PAYMENT_APPLICATION_ALREADY_CLOSED",
                            "이미 종료된 신청은 다시 생성할 수 없습니다.");
                }
                compatibilityValidator.validateRequestCompatibilityWithExisting(
                        existingApplication, request, lockedIntent);
            }
            return new ConfirmationAttempt(new TossPaymentDTO.ConfirmResponse(
                    lockedIntent.getPaymentKey(),
                    lockedIntent.getOrderId(),
                    "DONE",
                    lockedIntent.getExpectedAmount(),
                    null), false, false);
        }
        if (lockedIntent.getStatus() != PaymentIntent.IntentStatus.PREPARED) {
            throw compatibilityValidator.paymentConflict(
                    "PAYMENT_INTENT_NOT_CONFIRMABLE",
                    "이미 종료되었거나 승인할 수 없는 결제 요청입니다.");
        }

        TossPaymentDTO.ConfirmResponse providerResponse;
        if (ambiguousRetry) {
            try {
                providerResponse = tossPaymentService.getPayment(request.getPaymentKey());
            } catch (RuntimeException lookupFailure) {
                log.warn("[Payment] 모호한 결제 승인 상태 조회 실패: intentId={}, exceptionType={}",
                        lockedIntent.getId(), lookupFailure.getClass().getSimpleName());
                paymentIntentService.quarantineUnverifiedConfirmation(
                        lockedIntent, request.getPaymentKey(), null);
                return new ConfirmationAttempt(null, false, true);
            }
            if (!compatibilityValidator.isExactCompletedProviderPayment(
                    lockedIntent, request.getPaymentKey(), providerResponse)) {
                paymentIntentService.quarantineUnverifiedConfirmation(
                        lockedIntent, request.getPaymentKey(), providerResponse);
                return new ConfirmationAttempt(providerResponse, false, true);
            }
        } else {
            providerResponse = tossPaymentService.confirmPayment(
                    request.getPaymentKey(),
                    lockedIntent.getOrderId(),
                    lockedIntent.getExpectedAmount());
            if (providerResponse == null || providerResponse.getTotalAmount() == null) {
                throw compatibilityValidator.paymentBadGateway(
                        "TOSS_CONFIRM_RESPONSE_INVALID",
                        "결제 승인 응답이 올바르지 않습니다.");
            }
            if (!compatibilityValidator.hasText(providerResponse.getPaymentKey())
                    || !compatibilityValidator.hasText(providerResponse.getOrderId())
                    || !request.getPaymentKey().equals(providerResponse.getPaymentKey())
                    || !lockedIntent.getOrderId().equals(providerResponse.getOrderId())) {
                paymentIntentService.quarantineProviderIdentityMismatch(
                        lockedIntent, request.getPaymentKey(), providerResponse);
                return new ConfirmationAttempt(providerResponse, true, false);
            }
            if (!"DONE".equalsIgnoreCase(providerResponse.getStatus())) {
                throw compatibilityValidator.paymentBadRequest(
                        "TOSS_CONFIRM_NOT_DONE",
                        "결제 승인이 완료되지 않았습니다: " + providerResponse.getStatus());
            }
            if (!lockedIntent.getExpectedAmount().equals(providerResponse.getTotalAmount())) {
                throw compatibilityValidator.paymentConflict(
                        "TOSS_CONFIRM_AMOUNT_MISMATCH",
                        "결제 금액이 서버 계산값과 일치하지 않습니다.");
            }
        }
        paymentIntentService.markConfirmed(lockedIntent, providerResponse.getPaymentKey());
        return new ConfirmationAttempt(providerResponse, false, false);
    }

    private PartyApplicationDTO.Response resolveExistingResponseOrThrow(
            TossPaymentDTO.ClientConfirmRequest request,
            Long applicantId) {
        return resolveExistingResponseOrThrow(request.getOrderId(), applicantId, request);
    }

    private PartyApplicationDTO.Response resolveExistingResponseOrThrow(
            String orderId,
            Long applicantId,
            TossPaymentDTO.ClientConfirmRequest request) {
        if (orderId == null || orderId.isBlank()) {
            return null;
        }

        Optional<PartyApplicationDTO.Response> existing = paymentIntentService
                .findExistingApplicationResponse(orderId, applicantId);
        if (existing.isEmpty()) {
            return null;
        }

        compatibilityValidator.validateRequestCompatibilityWithExisting(existing.get(), request);
        compatibilityValidator.validateTransactionCompatibilityWithExisting(orderId, request);
        return existing.get();
    }

    public record ConfirmationResult(
            PartyApplicationDTO.Response response,
            HttpStatus status) {}

    private record ConfirmationAttempt(
            TossPaymentDTO.ConfirmResponse response,
            boolean identityMismatch,
            boolean reconciliationRequired) {}
}
