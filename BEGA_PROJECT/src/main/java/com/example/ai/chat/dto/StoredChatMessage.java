package com.example.ai.chat.dto;

import com.example.ai.chat.entity.AiChatMessageRole;
import com.example.ai.chat.entity.AiChatMessageStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public record StoredChatMessage(
        Long messageId,
        Long sessionId,
        AiChatMessageRole role,
        AiChatMessageStatus status,
        String content,
        Boolean verified,
        Boolean cached,
        String intent,
        String strategy,
        String finishReason,
        boolean cancelled,
        String errorCode,
        String plannerMode,
        Boolean plannerCacheHit,
        String toolExecutionMode,
        String fallbackReason,
        Map<String, Object> metadata,
        List<Map<String, Object>> citations,
        List<Map<String, Object>> toolCalls,
        boolean favorite,
        Instant createdAt,
        Instant updatedAt) {
}
