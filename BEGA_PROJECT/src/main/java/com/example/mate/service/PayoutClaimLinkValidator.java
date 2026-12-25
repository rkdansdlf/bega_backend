package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.mate.entity.MateLinkReconciliationReasonCode;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PaymentTransaction;
import com.example.mate.entity.PayoutTransaction;
import com.example.mate.entity.SettlementStatus;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;

class PayoutClaimLinkValidator {

    boolean isDisabledPayoutSkip(PayoutTransaction payout) {
        return payout != null
                && payout.getStatus() == SettlementStatus.SKIPPED
                && PayoutClaimService.PAYOUT_DISABLED_FAILURE_CODE.equals(payout.getFailureCode());
    }

    boolean hasProviderEvidence(PayoutTransaction payout) {
        return payout.getProviderRef() != null && !payout.getProviderRef().isBlank()
                || payout.getProviderDispatchIntentAt() != null
                || payout.getProviderCode() != null && !payout.getProviderCode().isBlank()
                || payout.getProviderSellerId() != null && !payout.getProviderSellerId().isBlank()
                || payout.getClaimProtocol() != null && !payout.getClaimProtocol().isBlank()
                || Objects.requireNonNullElse(payout.getRetryCount(), 0) != 0
                || payout.getRecoveryOffsetReservedAt() != null
                || Objects.requireNonNullElse(payout.getRecoveryOffsetAmount(), 0) != 0;
    }

    boolean isSellerEligible(UserEntity seller) {
        return seller != null && seller.isEnabled() && !seller.isPendingDeletion();
    }

    boolean isResumptionPartyInvalid(Party party) {
        return party == null
                || party.getStatus() == null
                || party.getStatus() == Party.PartyStatus.FAILED
                || party.getGameDate() == null
                || party.getGameDate().isBefore(LocalDate.now());
    }

    boolean isDispatchPartyInvalid(Party party, boolean requireUnexpiredGameDate) {
        return party.getStatus() == Party.PartyStatus.FAILED
                || requireUnexpiredGameDate
                        && (party.getGameDate() == null || party.getGameDate().isBefore(LocalDate.now()));
    }

    boolean isApprovedPaidApplication(PartyApplication application) {
        return application != null
                && Boolean.TRUE.equals(application.getIsApproved())
                && Boolean.TRUE.equals(application.getIsPaid())
                && !Boolean.TRUE.equals(application.getIsRejected());
    }

    String validateAndNormalizeProviderBinding(
            PayoutTransaction payout,
            String providerCode,
            String providerSellerId) {
        String normalizedProviderCode = Objects.toString(providerCode, "")
                .trim()
                .toUpperCase(Locale.ROOT);
        if (normalizedProviderCode.isBlank()) {
            throw new IllegalArgumentException("지급대행 provider가 올바르지 않습니다.");
        }
        if ("TOSS".equals(normalizedProviderCode)
                && (providerSellerId == null || providerSellerId.isBlank())) {
            throw new IllegalArgumentException("TOSS 판매자 지급 식별자가 올바르지 않습니다.");
        }
        if (payout.getProviderCode() != null
                && !payout.getProviderCode().isBlank()
                && !payout.getProviderCode().equals(normalizedProviderCode)) {
            throw new IllegalStateException("이미 고정된 지급대행 provider를 변경할 수 없습니다.");
        }
        if (payout.getProviderSellerId() != null
                && !payout.getProviderSellerId().isBlank()
                && !Objects.equals(payout.getProviderSellerId(), providerSellerId)) {
            throw new IllegalStateException("이미 고정된 판매자 지급 식별자를 변경할 수 없습니다.");
        }
        return normalizedProviderCode;
    }

    MateLinkReconciliationReasonCode dispatchLinkMismatchReason(
            PaymentTransaction candidate,
            PaymentTransaction payment,
            PayoutTransaction payout) {
        if (!Objects.equals(candidate.getApplicationId(), payment.getApplicationId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_APPLICATION_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getPartyId(), payment.getPartyId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_PARTY_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getOrderId(), payment.getOrderId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_ORDER_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getSellerUserId(), payment.getSellerUserId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_SELLER_LINK_MISMATCH;
        }
        if (!Objects.equals(payout.getPaymentTransactionId(), payment.getId())) {
            return MateLinkReconciliationReasonCode.PAYOUT_PAYMENT_LINK_MISMATCH;
        }
        if (!Objects.equals(payout.getSellerId(), payment.getSellerUserId())) {
            return MateLinkReconciliationReasonCode.PAYOUT_SELLER_LINK_MISMATCH;
        }
        if (payment.getApplicationId() == null
                || payment.getPartyId() == null
                || payment.getBuyerUserId() == null
                || payment.getSellerUserId() == null
                || payment.getOrderId() == null
                || payment.getOrderId().isBlank()) {
            return MateLinkReconciliationReasonCode.PAYMENT_LINK_INCOMPLETE;
        }
        return null;
    }

    MateLinkReconciliationReasonCode initialPayoutLinkMismatchReason(
            PaymentTransaction candidate,
            PaymentTransaction payment,
            PartyApplication application,
            Party party) {
        if (!Objects.equals(candidate.getApplicationId(), payment.getApplicationId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_APPLICATION_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getPartyId(), payment.getPartyId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_PARTY_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getOrderId(), payment.getOrderId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_ORDER_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getSellerUserId(), payment.getSellerUserId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_SELLER_LINK_MISMATCH;
        }
        if (!Objects.equals(candidate.getBuyerUserId(), payment.getBuyerUserId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_BUYER_LINK_MISMATCH;
        }
        if (party == null) {
            return MateLinkReconciliationReasonCode.PARTY_LINK_MISSING;
        }
        MateLinkReconciliationReasonCode applicationReason = applicationLinkMismatchReason(
                application, payment, party);
        if (applicationReason != null) {
            return applicationReason;
        }
        if (application.getPaymentKey() == null
                || application.getPaymentKey().isBlank()
                || application.getDepositAmount() == null) {
            return MateLinkReconciliationReasonCode.APPLICATION_LINK_INCOMPLETE;
        }
        if (payment.getPaymentKey() == null
                || payment.getPaymentKey().isBlank()
                || payment.getGrossAmount() == null) {
            return MateLinkReconciliationReasonCode.PAYMENT_LINK_INCOMPLETE;
        }
        if (!Objects.equals(application.getPaymentKey(), payment.getPaymentKey())
                || !Objects.equals(application.getDepositAmount(), payment.getGrossAmount())) {
            return MateLinkReconciliationReasonCode.PAYMENT_APPLICATION_LINK_MISMATCH;
        }
        return null;
    }

    MateLinkReconciliationReasonCode applicationLinkMismatchReason(
            PartyApplication application,
            PaymentTransaction payment,
            Party party) {
        if (application == null) {
            return payment.getOrderId() == null || payment.getOrderId().isBlank()
                    ? MateLinkReconciliationReasonCode.APPLICATION_LINK_INCOMPLETE
                    : MateLinkReconciliationReasonCode.APPLICATION_LINK_MISSING;
        }
        if (application.getId() == null
                || application.getApplicantId() == null
                || application.getOrderId() == null
                || application.getOrderId().isBlank()) {
            return MateLinkReconciliationReasonCode.APPLICATION_LINK_INCOMPLETE;
        }
        if (!Objects.equals(application.getId(), payment.getApplicationId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_APPLICATION_LINK_MISMATCH;
        }
        if (application.getPartyId() == null || payment.getPartyId() == null) {
            return MateLinkReconciliationReasonCode.PARTY_LINK_MISSING;
        }
        if (!Objects.equals(application.getPartyId(), payment.getPartyId())) {
            return MateLinkReconciliationReasonCode.PARTY_LINK_MISMATCH;
        }
        if (!Objects.equals(application.getApplicantId(), payment.getBuyerUserId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_BUYER_LINK_MISMATCH;
        }
        if (!Objects.equals(application.getOrderId(), payment.getOrderId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_ORDER_LINK_MISMATCH;
        }
        if (!Objects.equals(party.getHostId(), payment.getSellerUserId())) {
            return MateLinkReconciliationReasonCode.PAYMENT_SELLER_LINK_MISMATCH;
        }
        return null;
    }
}
