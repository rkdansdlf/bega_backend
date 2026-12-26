package com.example.notification.dto;

/**
 * 알림 센터 카테고리별 미읽음 건수 요약 DTO.
 */
public record NotificationCategorySummaryDto(
        int totalUnread,
        int mateUnread,
        int cheerUnread,
        int predictionUnread,
        int securityUnread) {
}
