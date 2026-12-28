package com.example.mate.service;

import com.example.mate.dto.TossPaymentDTO;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.exception.TossPaymentException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Objects;

class PaymentProviderCancellationVerifier {

    ProviderCancellation resolveProviderCancellation(
            PaymentTransaction tx,
            TossPaymentDTO.CancelResponse response) {
        if (response == null || !Objects.equals(tx.getPaymentKey(), response.getPaymentKey())) {
            return ProviderCancellation.unverified();
        }
        return providerCancellation(
                tx.getGrossAmount(),
                response.getStatus(),
                response.getTotalAmount(),
                response.getBalanceAmount(),
                response.getCancels());
    }

    ProviderCancellation resolveProviderCancellation(
            PaymentTransaction tx,
            TossPaymentDTO.ConfirmResponse response) {
        if (response == null || !Objects.equals(tx.getPaymentKey(), response.getPaymentKey())) {
            return ProviderCancellation.unverified();
        }
        return providerCancellation(
                tx.getGrossAmount(),
                response.getStatus(),
                response.getTotalAmount(),
                response.getBalanceAmount(),
                response.getCancels());
    }

    boolean isAlreadyCancelledByProvider(RuntimeException ex) {
        if (!(ex instanceof TossPaymentException tossEx)) {
            return false;
        }

        String tossErrorCode = tossEx.getTossErrorCode();
        if (tossErrorCode != null) {
            return "ALREADY_CANCELED_PAYMENT".equals(tossErrorCode)
                    || "ALREADY_FULLY_CANCELED".equals(tossErrorCode)
                    || "PAYMENT_ALREADY_CANCELED".equals(tossErrorCode);
        }

        HttpStatus status = tossEx.getStatusCode() instanceof HttpStatus
                ? (HttpStatus) tossEx.getStatusCode()
                : null;
        boolean conflictStatus = status == HttpStatus.CONFLICT || status == HttpStatus.NOT_FOUND;
        String message = tossEx.getMessage() == null ? "" : tossEx.getMessage().toLowerCase();
        return conflictStatus && (message.contains("already") || message.contains("이미 취소된"));
    }

    private ProviderCancellation providerCancellation(
            Integer expectedGrossAmount,
            String paymentStatus,
            Integer totalAmount,
            Integer balanceAmount,
            List<TossPaymentDTO.CancelDetail> cancels) {
        if (expectedGrossAmount == null
                || expectedGrossAmount < 0
                || totalAmount == null
                || !expectedGrossAmount.equals(totalAmount)) {
            return ProviderCancellation.unverified();
        }
        if ("DONE".equalsIgnoreCase(paymentStatus)) {
            if ((balanceAmount != null && !balanceAmount.equals(totalAmount))
                    || (cancels != null && !cancels.isEmpty())) {
                return ProviderCancellation.unverified();
            }
            return new ProviderCancellation(0, true);
        }
        if (!isCanceledProviderStatus(paymentStatus)) {
            return ProviderCancellation.unverified();
        }
        if (cancels != null && !cancels.isEmpty()) {
            long canceledAmount = 0;
            for (TossPaymentDTO.CancelDetail cancel : cancels) {
                if (cancel == null
                        || !isCompletedProviderCancellation(cancel.getCancelStatus())
                        || cancel.getCancelAmount() == null
                        || cancel.getCancelAmount() <= 0) {
                    continue;
                }
                canceledAmount += cancel.getCancelAmount();
                if (canceledAmount > totalAmount) {
                    return ProviderCancellation.unverified();
                }
            }
            if (canceledAmount > 0) {
                return new ProviderCancellation((int) canceledAmount, true);
            }
        }
        if (totalAmount != null && balanceAmount != null
                && totalAmount >= 0 && balanceAmount >= 0 && balanceAmount <= totalAmount) {
            return new ProviderCancellation(totalAmount - balanceAmount, true);
        }
        return ProviderCancellation.unverified();
    }

    private boolean isCanceledProviderStatus(String paymentStatus) {
        return paymentStatus != null
                && ("CANCELED".equalsIgnoreCase(paymentStatus)
                        || "PARTIAL_CANCELED".equalsIgnoreCase(paymentStatus));
    }

    private boolean isCompletedProviderCancellation(String cancelStatus) {
        if (cancelStatus == null || cancelStatus.isBlank()) {
            return false;
        }
        return "DONE".equalsIgnoreCase(cancelStatus)
                || "COMPLETED".equalsIgnoreCase(cancelStatus);
    }

    record ProviderCancellation(int canceledAmount, boolean verified) {
        static ProviderCancellation unverified() {
            return new ProviderCancellation(0, false);
        }

        boolean provesAtLeast(int requestedAmount) {
            return verified && canceledAmount >= requestedAmount;
        }
    }
}
