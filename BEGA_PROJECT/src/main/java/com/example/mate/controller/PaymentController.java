package com.example.mate.controller;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import com.example.mate.dto.MatePaymentCapabilityDTO;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PaymentIntent;
import com.example.mate.exception.TossPaymentException;
import com.example.mate.service.MatePaymentModeService;
import com.example.mate.service.PartyApplicationService;
import com.example.mate.service.PaymentConfirmationService;
import com.example.mate.service.PaymentIntentService;
import com.example.mate.service.PaymentMetricsService;
import com.example.mate.service.PaymentTransactionService;
import com.example.mate.service.TossPaymentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private final PaymentConfirmationService paymentConfirmationService;
    private final PaymentIntentService paymentIntentService;
    private final MatePaymentModeService matePaymentModeService;

    @Autowired
    public PaymentController(
            PaymentConfirmationService paymentConfirmationService,
            PaymentIntentService paymentIntentService,
            MatePaymentModeService matePaymentModeService) {
        this.paymentConfirmationService = paymentConfirmationService;
        this.paymentIntentService = paymentIntentService;
        this.matePaymentModeService = matePaymentModeService;
    }

    public PaymentController(
            TossPaymentService tossPaymentService,
            PartyApplicationService applicationService,
            PaymentIntentService paymentIntentService,
            PaymentTransactionService paymentTransactionService,
            PaymentMetricsService paymentMetricsService,
            MatePaymentModeService matePaymentModeService) {
        this(
                new PaymentConfirmationService(
                        tossPaymentService,
                        applicationService,
                        paymentIntentService,
                        paymentTransactionService,
                        paymentMetricsService),
                paymentIntentService,
                matePaymentModeService);
    }

    @Operation(summary = "Get Mate payment capability")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200",
            description = "OK",
            content = @Content(schema = @Schema(implementation = MatePaymentCapabilityDTO.Response.class)))
    @GetMapping("/capability")
    public ResponseEntity<MatePaymentCapabilityDTO.Response> getPaymentCapability() {
        return ResponseEntity.ok(new MatePaymentCapabilityDTO.Response(
                matePaymentModeService.paymentMode(),
                matePaymentModeService.businessMode(),
                matePaymentModeService.paymentProvider(),
                matePaymentModeService.paymentEnvironment(),
                matePaymentModeService.isTossPaymentEnabled(),
                matePaymentModeService.isSellingPaymentRequired(),
                matePaymentModeService.isPayoutEnabled(),
                matePaymentModeService.payoutProvider()));
    }

    /**
     * POST /api/payments/toss/prepare
     * 서버가 주문 의도(intent)와 확정 금액을 생성합니다.
     */
    @Operation(summary = "Prepare Mate Toss payment intent")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200",
            description = "OK",
            content = @Content(schema = @Schema(implementation = TossPaymentDTO.PrepareResponse.class)))
    @PostMapping("/toss/prepare")
    public ResponseEntity<TossPaymentDTO.PrepareResponse> prepareTossPayment(
            @RequestBody TossPaymentDTO.PrepareClientRequest request,
            @AuthenticationPrincipal Long userId) {
        ensureTossPaymentEnabled();

        TossPaymentDTO.PrepareResponse response =
                paymentIntentService.prepareIntent(request, AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(response);
    }

    /**
     * POST /api/payments/toss/confirm
     * 1) intent(또는 legacy strict) 조회
     * 2) 서버 계산 금액으로 Toss 승인
     * 3) 결제 승인된 PartyApplication 생성
     */
    @Operation(summary = "Confirm Mate Toss payment")
    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.Response.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "201",
                    description = "Created",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.Response.class)))
    })
    @PostMapping("/toss/confirm")
    public ResponseEntity<PartyApplicationDTO.Response> confirmTossPayment(
            @RequestBody TossPaymentDTO.ClientConfirmRequest request,
            @AuthenticationPrincipal Long userId) {
        ensureTossPaymentEnabled();

        Long applicantId = AuthenticatedUserIds.require(userId);
        PaymentConfirmationService.ConfirmationResult result =
                paymentConfirmationService.confirmTossPayment(request, applicantId);
        return ResponseEntity.status(result.status()).body(result.response());
    }

    /**
     * POST /api/payments/toss/{intentId}/cancel
     * 결제 Intent를 취소합니다.
     *
     * - PREPARED 상태: Toss API 호출 없이 DB 상태만 CANCELED로 변경
     * - 신청 생성된 Intent: 신청 취소 경로 사용을 요구하며 provider 호출 없이 409 반환
     * - CONFIRMED 상태: Toss 결제 취소 API 호출 후 CANCELED로 변경
     * - CANCELED 상태: 멱등 처리 (200 반환)
     * - CANCEL_REQUESTED / CANCEL_FAILED 상태: 409 반환
     *
     * 응답:
     *   200 OK  - 취소 성공 또는 이미 취소된 경우
     *   403 Forbidden - 본인이 아닌 경우
     *   404 Not Found - Intent를 찾을 수 없는 경우
     *   409 Conflict  - 취소 불가 상태 (진행 중, 실패, 만료)
     *   503 Service Unavailable - 직거래 모드에서 호출
     */
    @Operation(summary = "Cancel Mate Toss payment intent")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "OK")
    @PostMapping("/toss/{intentId}/cancel")
    public ResponseEntity<ApiResponse<TossPaymentDTO.CancelIntentResponse>> cancelTossPayment(
            @PathVariable Long intentId,
            @RequestBody(required = false) @Valid TossPaymentDTO.CancelIntentRequest request,
            @AuthenticationPrincipal Long userId) {
        ensureTossPaymentEnabled();

        Long authenticatedUserId = AuthenticatedUserIds.require(userId);
        String reason = request != null ? request.getCancelReason() : null;

        log.info("[Payment] 결제 취소 요청: intentId={}, userId={}", intentId, authenticatedUserId);

        PaymentIntent.IntentStatus resultStatus =
                paymentIntentService.cancelPaymentIntent(intentId, authenticatedUserId, reason);

        TossPaymentDTO.CancelIntentResponse response = TossPaymentDTO.CancelIntentResponse.builder()
                .intentId(intentId)
                .status(resultStatus)
                .build();

        return ResponseEntity.ok(ApiResponse.success(
                "결제가 취소되었습니다.",
                response));
    }

    private void ensureTossPaymentEnabled() {
        if (!matePaymentModeService.isTossPaymentEnabled()) {
            throw new TossPaymentException(
                    "TOSS_PAYMENT_DISABLED",
                    "현재 설정에서는 앱 내 Toss 결제를 지원하지 않습니다.",
                    HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
