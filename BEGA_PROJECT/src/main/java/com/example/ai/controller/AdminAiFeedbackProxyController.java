package com.example.ai.controller;

import com.example.ai.service.AiProxyService;
import com.example.ai.service.AiProxyService.ProxyByteResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 챗봇 답변 피드백 품질 집계를 조회하는 어드민 전용 프록시 컨트롤러.
 */
@RestController
@RequestMapping("/api/ai/chat/feedback")
@RequiredArgsConstructor
public class AdminAiFeedbackProxyController {

    static final int MAX_DAYS = 90;
    static final int MAX_LIMIT = 50;

    private final AiProxyService aiProxyService;

    @GetMapping("/summary")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<byte[]> feedbackSummary(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "10") int limit) {
        String uri = "/ai/chat/feedback/summary?days=" + Math.clamp(days, 1, MAX_DAYS)
                + "&limit=" + Math.clamp(limit, 1, MAX_LIMIT);
        ProxyByteResponse proxyResponse = aiProxyService.forwardGet(uri);
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(proxyResponse.headers());
        return ResponseEntity.status(proxyResponse.status())
                .headers(headers)
                .body(proxyResponse.body());
    }
}
