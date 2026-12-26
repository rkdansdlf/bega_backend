package com.example.ai.controller;

import com.example.ai.dto.AiModerationSafetyCheckRequest;
import com.example.ai.service.AiProxyService;
import com.example.ai.service.AiProxyService.ProxyByteResponse;
import com.example.common.ratelimit.RateLimit;
import java.nio.charset.StandardCharsets;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 응원게시판 사전 안전 점검 및 어드민 신고 AI 트리아지 프록시 컨트롤러.
 * 기존 AiProxyController / AiProxyRequestLimits를 수정하지 않고 독립 구성해 병렬 머지 충돌을 방지한다.
 */
@RestController
@RequestMapping("/api/ai/moderation")
@RequiredArgsConstructor
public class AiModerationProxyController {

    /** 게시글 본문 상한(5,000 Unicode code point)과 같아야 긴 글도 점검됩니다. */
    static final int MAX_CONTENT_LENGTH = 5000;
    /** 트리아지 입력은 본문 앞에 신고 사유 머리말이 붙습니다. */
    static final int MAX_TRIAGE_CONTENT_LENGTH = MAX_CONTENT_LENGTH + 100;
    static final String AI_MODERATION_PATH = "/moderation/safety-check";

    private final AiProxyService aiProxyService;

    @PostMapping("/safety-check")
    @PreAuthorize("isAuthenticated()")
    @RateLimit(limit = 30, window = 60, key = "ai:moderation_safety_check", failClosed = false)
    public ResponseEntity<byte[]> checkCheerSafety(
            @RequestBody(required = false) AiModerationSafetyCheckRequest request) {
        return forwardSafetyCheck(request, MAX_CONTENT_LENGTH);
    }

    @PostMapping("/triage")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<byte[]> triageReportSafety(
            @RequestBody(required = false) AiModerationSafetyCheckRequest request) {
        return forwardSafetyCheck(request, MAX_TRIAGE_CONTENT_LENGTH);
    }

    private ResponseEntity<byte[]> forwardSafetyCheck(
            AiModerationSafetyCheckRequest request, int maxLength) {
        String content = request == null || request.content() == null
                ? ""
                : request.content().trim();
        if (content.isEmpty()) {
            return badRequest("점검할 내용을 입력해 주세요.");
        }
        if (content.codePointCount(0, content.length()) > maxLength) {
            return badRequest("점검 가능한 최대 글자 수(" + maxLength + "자)를 초과했습니다.");
        }

        String payload = "{\"content\":\"" + escapeJson(content) + "\"}";
        ProxyByteResponse proxyResponse = aiProxyService.forwardJson(AI_MODERATION_PATH, payload);
        HttpHeaders headers = new HttpHeaders();
        if (proxyResponse.headers() != null) {
            headers.putAll(proxyResponse.headers());
        }
        return ResponseEntity.status(proxyResponse.status())
                .headers(headers)
                .body(proxyResponse.body());
    }

    private ResponseEntity<byte[]> badRequest(String message) {
        String body = "{\"detail\":\"" + escapeJson(message) + "\"}";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }

    private static String escapeJson(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.toString();
    }
}
