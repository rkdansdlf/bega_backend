package com.example.mate.dto;

import com.example.mate.entity.PaymentStatus;
import com.example.mate.entity.SettlementStatus;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(name = "MateApplicationCancelPreviewResponse")
public record ApplicationCancelPreviewResponse(
        Long applicationId,
        boolean paid,
        int grossAmount,
        int refundAmount,
        int feeCharged,
        String refundPolicyApplied,
        PaymentStatus paymentStatus,
        SettlementStatus settlementStatus) {
}
