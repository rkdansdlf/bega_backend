package com.example.mate.service;

import com.example.auth.service.UserService;
import com.example.auth.repository.UserRepository;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.exception.InvalidApplicationStatusException;
import com.example.mate.exception.TossPaymentException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PaymentIntentRepository;
import com.example.mate.repository.PaymentIntentReconciliationEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jobrunr.jobs.lambdas.JobLambda;
import com.example.common.jobs.JobSubmissionGateway;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.security.Principal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentIntentServiceTest {

        @Mock
        private PaymentIntentRepository paymentIntentRepository;

        @Mock
        private PartyApplicationRepository applicationRepository;

        @Mock
        private PartyRepository partyRepository;

        @Mock
        private PaymentAmountCalculator paymentAmountCalculator;

        @Mock
        private TossPaymentService tossPaymentService;

        @Mock
        private JobSubmissionGateway jobScheduler;

        @Mock
        private PaymentMetricsService paymentMetricsService;

        @Mock
        private UserService userService;

        @Mock
        private UserRepository userRepository;

        @Mock
        private PaymentIntentReconciliationEventRepository reconciliationEventRepository;

        @Mock
        private PaymentIntentReconciliationService paymentIntentReconciliationService;

        private PaymentIntentService paymentIntentService;

        @BeforeEach
        void setUp() {
                PaymentIntentVerificationService verificationService = new PaymentIntentVerificationService(
                                paymentIntentRepository,
                                reconciliationEventRepository,
                                jobScheduler);
                paymentIntentService = new PaymentIntentService(
                                paymentIntentRepository,
                                verificationService,
                                applicationRepository,
                                partyRepository,
                                paymentAmountCalculator,
                                tossPaymentService,
                                jobScheduler,
                                paymentMetricsService,
                                paymentIntentReconciliationService,
                                userService,
                                userRepository);
        }

        @Test
        void reserveConfirmationAttempt_returnsFalseWhenItCreatesTheFirstMarker() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(100L)
                                .orderId("MATE-1-10-reserve-first")
                                .applicantId(10L)
                                .status(PaymentIntent.IntentStatus.PREPARED)
                                .build();
                when(paymentIntentRepository.findByIdAndApplicantIdForUpdate(100L, 10L))
                                .thenReturn(java.util.Optional.of(intent));

                boolean retry = paymentIntentService.reserveConfirmationAttempt(100L, 10L, "synthetic-first-key");

                assertThat(retry).isFalse();
                assertThat(intent.getPaymentKey()).isEqualTo("synthetic-first-key");
                assertThat(intent.getFailureCode()).isEqualTo("CONFIRM_REQUESTED");
                verify(paymentIntentRepository).saveAndFlush(intent);
        }

        @Test
        void reserveConfirmationAttempt_returnsTrueForAnExistingSameKeyMarker() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(101L)
                                .orderId("MATE-1-10-reserve-retry")
                                .applicantId(10L)
                                .status(PaymentIntent.IntentStatus.PREPARED)
                                .paymentKey("synthetic-existing-key")
                                .failureCode("CONFIRM_REQUESTED")
                                .build();
                when(paymentIntentRepository.findByIdAndApplicantIdForUpdate(101L, 10L))
                                .thenReturn(java.util.Optional.of(intent));

                boolean retry = paymentIntentService.reserveConfirmationAttempt(101L, 10L, "synthetic-existing-key");

                assertThat(retry).isTrue();
                verify(paymentIntentRepository, never()).saveAndFlush(any(PaymentIntent.class));
        }

        @Test
        void withApplicantConfirmationSerialized_returnsConflictWhenOwnerLockIsContended() {
                when(userRepository.lockPaymentConfirmationOwnerForWrite(10L))
                                .thenThrow(new PessimisticLockingFailureException("synthetic lock contention"));

                TossPaymentException exception = assertThrows(
                                TossPaymentException.class,
                                () -> paymentIntentService.withApplicantConfirmationSerialized(10L, () -> "unused"));

                assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(exception.getCode()).isEqualTo("PAYMENT_CONFIRMATION_IN_PROGRESS");
        }

        @Test
        void resolveIntentForConfirm_throwsWhenAmountChanged() {
                Principal principal = () -> "test@example.com";
                Long applicantId = 10L;

                TossPaymentDTO.ClientConfirmRequest request = TossPaymentDTO.ClientConfirmRequest.builder()
                                .intentId(100L)
                                .orderId("MATE-1-10-1000")
                                .partyId(1L)
                                .paymentKey("pk_test")
                                .flowType(com.example.mate.entity.PaymentFlowType.DEPOSIT)
                                .build();

                PaymentIntent intent = PaymentIntent.builder()
                                .id(100L)
                                .orderId("MATE-1-10-1000")
                                .partyId(1L)
                                .applicantId(applicantId)
                                .expectedAmount(30000)
                                .flowType(com.example.mate.entity.PaymentFlowType.DEPOSIT)
                                .paymentType(PartyApplication.PaymentType.DEPOSIT)
                                .status(PaymentIntent.IntentStatus.PREPARED)
                                .expiresAt(Instant.now().plusSeconds(300))
                                .build();

                Party party = Party.builder()
                                .id(1L)
                                .status(Party.PartyStatus.PENDING)
                                .maxParticipants(6)
                                .currentParticipants(1)
                                .ticketPrice(10000)
                                .build();

                given(userService.getUserIdByEmail("test@example.com")).willReturn(applicantId);
                when(paymentIntentRepository.findByIdAndApplicantIdForUpdate(100L, applicantId))
                                .thenReturn(java.util.Optional.of(intent));
                given(userService.isSocialVerified(applicantId)).willReturn(true);
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-1000"))
                                .willReturn(java.util.Optional.empty());
                given(applicationRepository.findByPartyIdAndApplicantId(1L, applicantId))
                                .willReturn(java.util.Optional.empty());
                given(applicationRepository.existsByPartyIdAndApplicantIdAndIsRejectedTrue(1L, applicantId))
                                .willReturn(false);
                given(applicationRepository.countByPartyIdAndIsApprovedFalseAndIsRejectedFalse(1L)).willReturn(0L);
                given(partyRepository.findByIdForUpdate(1L)).willReturn(java.util.Optional.of(party));
                given(paymentAmountCalculator.calculateAmount(1L, com.example.mate.entity.PaymentFlowType.DEPOSIT))
                                .willReturn(new PaymentAmountCalculator.AmountInfo(party, 25000, "KRW", "테스트 주문"));

                assertThrows(InvalidApplicationStatusException.class,
                                () -> paymentIntentService.resolveIntentForConfirm(request, principal));
        }

        @Test
        void compensateAfterApplicationFailure_keepsUnprovenAlreadyCancelledExceptionOnRetryPath() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(101L)
                                .orderId("MATE-1-10-2000")
                                .applicantId(10L)
                                .paymentKey("pay_cancel_1")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(101L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-2000"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_cancel_1"), any(), anyInt()))
                                .willThrow(new TossPaymentException("이미 취소된 결제입니다.", HttpStatus.CONFLICT));

                paymentIntentService.compensateAfterApplicationFailure(101L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                assertThat(intent.getCanceledAt()).isNull();
                verify(paymentMetricsService).recordCompensationRequested();
                verify(paymentMetricsService).recordCompensation("fail");
                verify(paymentIntentRepository, times(2)).save(intent);
                verify(tossPaymentService).cancelPayment(eq("pay_cancel_1"), any(), anyInt());
                verify(jobScheduler).schedule(any(Instant.class), any(JobLambda.class));
        }

        @Test
        void compensateAfterApplicationFailure_skipsIfApplicationAlreadyExists() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(108L)
                                .orderId("MATE-1-10-2500")
                                .applicantId(10L)
                                .paymentKey("pay_exist_1")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(108L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-2500"))
                                .willReturn(java.util.Optional.of(PartyApplication.builder().id(3L).build()));

                paymentIntentService.compensateAfterApplicationFailure(108L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.APPLICATION_CREATED);
                verify(paymentIntentRepository).save(intent);
                verify(tossPaymentService, never()).cancelPayment(any(), any(), anyInt());
        }

        @Test
        void compensateAfterApplicationFailure_skipsIfAlreadyCancelRequested() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(109L)
                                .orderId("MATE-1-10-2600")
                                .applicantId(10L)
                                .paymentKey("pay_cancel_requested")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CANCEL_REQUESTED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(109L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-2600"))
                                .willReturn(java.util.Optional.empty());

                paymentIntentService.compensateAfterApplicationFailure(109L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_REQUESTED);
                verify(paymentIntentRepository, never()).save(intent);
                verify(tossPaymentService, never()).cancelPayment(any(), any(), anyInt());
        }

        @Test
        void compensateAfterApplicationFailure_retriesAndRecordsFailureOnCancelFailure() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(102L)
                                .orderId("MATE-1-10-2001")
                                .applicantId(11L)
                                .paymentKey("pay_cancel_2")
                                .expectedAmount(27000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(102L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-2001"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_cancel_2"), any(), anyInt()))
                                .willThrow(new RuntimeException("cancel failed"));

                paymentIntentService.compensateAfterApplicationFailure(102L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                assertThat(intent.getFailureCode()).isEqualTo("RuntimeException");
                assertThat(intent.getFailureMessage()).isEqualTo("cancel failed");
                verify(paymentMetricsService).recordCompensation("fail");
                verify(jobScheduler).schedule(any(Instant.class), any(JobLambda.class));
        }

        @Test
        void retryCompensation_marksApplicationCreatedWhenApplicationAlreadyExists() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(103L)
                                .orderId("MATE-1-10-3000")
                                .applicantId(12L)
                                .paymentKey("pay_retry_1")
                                .expectedAmount(30000)
                                .status(PaymentIntent.IntentStatus.CANCEL_FAILED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(103L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-3000"))
                                .willReturn(java.util.Optional.of(PartyApplication.builder().id(3L).build()));

                paymentIntentService.retryCompensation(103L, 1);

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.APPLICATION_CREATED);
                verify(paymentIntentRepository).save(intent);
                verify(tossPaymentService, never()).cancelPayment(any(), any(), anyInt());
        }

        @Test
        void retryCompensation_marksFailureAfterMaxAttempts() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(104L)
                                .orderId("MATE-1-10-3001")
                                .applicantId(13L)
                                .paymentKey("pay_retry_2")
                                .expectedAmount(31000)
                                .status(PaymentIntent.IntentStatus.CANCEL_FAILED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(104L)).willReturn(java.util.Optional.of(intent));

                paymentIntentService.retryCompensation(104L, 10);

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                assertThat(intent.getFailureCode()).isEqualTo("MAX_RETRY_REACHED");
                verify(paymentMetricsService).recordCompensation("fail");
        }

        // BUG-02 검증: Toss 정확한 에러 코드(ALREADY_CANCELED_PAYMENT)로 이미 취소된 결제를 판별
        @Test
        void compensateAfterApplicationFailure_keepsAlreadyCancelledErrorCodeOnRetryPath() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(105L)
                                .orderId("MATE-1-10-4000")
                                .applicantId(10L)
                                .paymentKey("pay_already_cancelled")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(105L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-4000"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_already_cancelled"), any(), anyInt()))
                                .willThrow(new TossPaymentException(
                                                "결제 취소에 실패했습니다: 409 CONFLICT",
                                                HttpStatus.CONFLICT,
                                                "ALREADY_CANCELED_PAYMENT"));

                paymentIntentService.compensateAfterApplicationFailure(105L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                assertThat(intent.getCanceledAt()).isNull();
                verify(paymentMetricsService).recordCompensationRequested();
                verify(paymentMetricsService).recordCompensation("fail");
                verify(paymentIntentRepository, times(2)).save(intent);
                verify(jobScheduler).schedule(any(Instant.class), any(JobLambda.class));
        }

        // BUG-02 검증: 409이지만 에러 코드가 없고 메시지에 "취소"만 포함된 경우 CANCEL_FAILED로 기록(false
        // positive 방지)
        @Test
        void compensateAfterApplicationFailure_recordsFailureWhenCancelKeywordAloneIn409() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(106L)
                                .orderId("MATE-1-10-5000")
                                .applicantId(10L)
                                .paymentKey("pay_false_cancel")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                // 에러 메시지에 "취소"만 포함되고, tossErrorCode가 없으며 status도 409인 경우
                // → isAlreadyCancelledByProvider가 false를 반환해야 함(false positive 없음)
                given(paymentIntentRepository.findByIdForUpdate(106L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-5000"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_false_cancel"), any(), anyInt()))
                                .willThrow(new TossPaymentException(
                                                "결제 취소에 실패했습니다: 409 CONFLICT",
                                                HttpStatus.CONFLICT));

                paymentIntentService.compensateAfterApplicationFailure(106L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                verify(paymentMetricsService).recordCompensation("fail");
                verify(jobScheduler).schedule(any(Instant.class), any(JobLambda.class));
        }

        // BUG-02 검증: ALREADY_FULLY_CANCELED 에러 코드도 이미 취소된 결제로 판별
        @Test
        void compensateAfterApplicationFailure_keepsAlreadyFullyCanceledErrorCodeOnRetryPath() {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(107L)
                                .orderId("MATE-1-10-6000")
                                .applicantId(10L)
                                .paymentKey("pay_fully_cancelled")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(107L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-6000"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_fully_cancelled"), any(), anyInt()))
                                .willThrow(new TossPaymentException(
                                                "결제 취소에 실패했습니다: 409 CONFLICT",
                                                HttpStatus.CONFLICT,
                                                "ALREADY_FULLY_CANCELED"));

                paymentIntentService.compensateAfterApplicationFailure(107L,
                                new IllegalStateException("payment failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
                assertThat(intent.getCanceledAt()).isNull();
                verify(paymentMetricsService).recordCompensation("fail");
                verify(jobScheduler).schedule(any(Instant.class), any(JobLambda.class));
        }

        @Test
        void reconcileCompensationTargets_delegatesToReconciliationService() {
                PaymentIntent targetA = PaymentIntent.builder()
                                .id(108L)
                                .orderId("MATE-1-10-7000")
                                .build();
                PaymentIntent targetB = PaymentIntent.builder()
                                .id(109L)
                                .orderId("MATE-1-10-7001")
                                .build();

                given(paymentIntentRepository.findByStatusInAndUpdatedAtBefore(
                                anySet(),
                                any(Instant.class)))
                                .willReturn(List.of(targetA, targetB));

                paymentIntentService.reconcileCompensationTargets();

                verify(paymentIntentRepository).findByStatusInAndUpdatedAtBefore(
                                anySet(),
                                any(Instant.class));
                verify(paymentIntentReconciliationService).reconcileSingleIntent(108L);
                verify(paymentIntentReconciliationService).reconcileSingleIntent(109L);
        }

        @Test
        void reconcileCompensationTargets_continuesWhenSingleTargetFails() {
                PaymentIntent targetA = PaymentIntent.builder()
                                .id(110L)
                                .orderId("MATE-1-10-7002")
                                .build();
                PaymentIntent targetB = PaymentIntent.builder()
                                .id(111L)
                                .orderId("MATE-1-10-7003")
                                .build();

                given(paymentIntentRepository.findByStatusInAndUpdatedAtBefore(
                                anySet(),
                                any(Instant.class)))
                                .willReturn(List.of(targetA, targetB));

                doThrow(new RuntimeException("reconcile failed"))
                                .when(paymentIntentReconciliationService).reconcileSingleIntent(110L);

                assertDoesNotThrow(() -> paymentIntentService.reconcileCompensationTargets());

                verify(paymentIntentReconciliationService).reconcileSingleIntent(110L);
                verify(paymentIntentReconciliationService).reconcileSingleIntent(111L);
        }

        @Test
        void prepareIntent_rejectsCompletedPartyBeforePersistingIntent() {
                Party completedParty = Party.builder()
                                .id(1L)
                                .status(Party.PartyStatus.COMPLETED)
                                .build();
                given(partyRepository.findByIdForUpdate(1L))
                                .willReturn(java.util.Optional.of(completedParty));
                TossPaymentDTO.PrepareClientRequest request = TossPaymentDTO.PrepareClientRequest.builder()
                                .partyId(1L)
                                .flowType(com.example.mate.entity.PaymentFlowType.DEPOSIT)
                                .build();

                assertThrows(InvalidApplicationStatusException.class,
                                () -> paymentIntentService.prepareIntent(request, 10L));

                verify(paymentIntentRepository, never()).save(any(PaymentIntent.class));
                verify(paymentAmountCalculator, never()).calculateAmount(
                                1L, com.example.mate.entity.PaymentFlowType.DEPOSIT);
        }

        @Test
        void tossCancelMethods_areNotAnnotatedWithOuterTransactional() throws NoSuchMethodException {
                assertThat(PaymentIntentService.class
                                .getMethod("compensateAfterApplicationFailure", Long.class, RuntimeException.class)
                                .isAnnotationPresent(Transactional.class)).isFalse();
                assertThat(PaymentIntentService.class
                                .getMethod("retryCompensation", Long.class, int.class)
                                .isAnnotationPresent(Transactional.class)).isFalse();
                assertThat(PaymentIntentService.class
                                .getMethod("cancelPaymentIntent", Long.class, Long.class, String.class)
                                .isAnnotationPresent(Transactional.class)).isFalse();
        }

        @Test
        void compensateAfterApplicationFailure_commitsClaimTxBeforeTossHttpCallAndFinalizesInSeparateTx() {
                PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
                given(txManager.getTransaction(any(TransactionDefinition.class)))
                                .willAnswer(inv -> new SimpleTransactionStatus());
                paymentIntentService.setTransactionManagerForTest(txManager);

                PaymentIntent intent = PaymentIntent.builder()
                                .id(199L)
                                .orderId("MATE-1-10-9999")
                                .applicantId(10L)
                                .paymentKey("pay_tx_split_1")
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();

                given(paymentIntentRepository.findByIdForUpdate(199L)).willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate("MATE-1-10-9999"))
                                .willReturn(java.util.Optional.empty());
                given(tossPaymentService.cancelPayment(eq("pay_tx_split_1"), any(), eq(25000)))
                                .willThrow(new RuntimeException("toss timeout"));

                paymentIntentService.compensateAfterApplicationFailure(199L,
                                new IllegalStateException("app failed"));

                var order = inOrder(txManager, tossPaymentService);
                order.verify(txManager).getTransaction(any(TransactionDefinition.class));
                order.verify(txManager).commit(any());
                order.verify(tossPaymentService).cancelPayment(eq("pay_tx_split_1"), any(), eq(25000));
                order.verify(txManager).getTransaction(any(TransactionDefinition.class));
                order.verify(txManager).commit(any());
                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCEL_FAILED);
        }

        private PaymentIntent confirmedIntent(long id) {
                PaymentIntent intent = PaymentIntent.builder()
                                .id(id)
                                .orderId("MATE-1-10-" + id)
                                .applicantId(10L)
                                .paymentKey("pay_guard_" + id)
                                .expectedAmount(25000)
                                .status(PaymentIntent.IntentStatus.CONFIRMED)
                                .build();
                given(paymentIntentRepository.findByIdForUpdate(id)).willReturn(java.util.Optional.of(intent));
                given(paymentIntentRepository.findByIdAndApplicantIdForUpdate(id, 10L))
                                .willReturn(java.util.Optional.of(intent));
                given(applicationRepository.findByOrderIdForUpdate(intent.getOrderId()))
                                .willReturn(java.util.Optional.empty());
                return intent;
        }

        /** Toss 호출이 진행되는 동안 다른 작업이 상태를 확정한 상황. */
        private void failTossCancelAfterConcurrentChange(PaymentIntent intent, PaymentIntent.IntentStatus changedTo) {
                given(tossPaymentService.cancelPayment(eq(intent.getPaymentKey()), any(), eq(25000)))
                                .willAnswer(inv -> {
                                        intent.setStatus(changedTo);
                                        throw new RuntimeException("toss timeout");
                                });
        }

        @Test
        void compensateAfterApplicationFailure_doesNotOverwriteCanceledWhenTossCallFails() {
                PaymentIntent intent = confirmedIntent(201L);
                failTossCancelAfterConcurrentChange(intent, PaymentIntent.IntentStatus.CANCELED);

                paymentIntentService.compensateAfterApplicationFailure(201L, new IllegalStateException("app failed"));

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCELED);
                verify(jobScheduler, never()).schedule(any(Instant.class), any(JobLambda.class));
                verify(paymentMetricsService, never()).recordCompensation("fail");
        }

        @Test
        void retryCompensation_doesNotOverwriteCanceledWhenTossCallFails() {
                PaymentIntent intent = confirmedIntent(202L);
                failTossCancelAfterConcurrentChange(intent, PaymentIntent.IntentStatus.CANCELED);

                paymentIntentService.retryCompensation(202L, 1);

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCELED);
                verify(jobScheduler, never()).schedule(any(Instant.class), any(JobLambda.class));
                verify(paymentMetricsService, never()).recordCompensation("fail");
        }

        @Test
        void cancelPaymentIntent_doesNotOverwriteCanceledWhenTossCallFails() {
                PaymentIntent intent = confirmedIntent(203L);
                failTossCancelAfterConcurrentChange(intent, PaymentIntent.IntentStatus.CANCELED);

                assertThatThrownBy(() -> paymentIntentService.cancelPaymentIntent(203L, 10L, "변심"))
                                .hasMessage("toss timeout");

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.CANCELED);
                verify(paymentMetricsService, never()).recordCompensation("user_cancel_fail");
        }

        @Test
        void retryCompensation_keepsReconciliationHoldWhenTossCallSucceeds() {
                PaymentIntent intent = confirmedIntent(204L);
                given(tossPaymentService.cancelPayment(eq("pay_guard_204"), any(), eq(25000)))
                                .willAnswer(inv -> {
                                        intent.setStatus(PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED);
                                        var response = new com.example.mate.dto.TossPaymentDTO.CancelResponse(
                                                "pay_guard_204", "CANCELED", 25000);
                                        response.setCancels(List.of(new com.example.mate.dto.TossPaymentDTO.CancelDetail(
                                                        25000, "DONE", null, "tx_204")));
                                        return response;
                                });

                paymentIntentService.retryCompensation(204L, 1);

                assertThat(intent.getStatus()).isEqualTo(PaymentIntent.IntentStatus.RECONCILIATION_REQUIRED);
        }
}
