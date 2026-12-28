package com.example.dm.dto;

/**
 * 네비게이션 배지 및 미읽음 퀵 이동을 위한 경량 DM 미읽음 요약 DTO.
 */
public record DmUnreadSummaryDto(
        int unreadRoomCount,
        int totalRoomCount,
        Long latestUnreadRoomId,
        String latestUnreadHandle,
        String latestUnreadSenderName,
        String latestUnreadPreview) {
}
