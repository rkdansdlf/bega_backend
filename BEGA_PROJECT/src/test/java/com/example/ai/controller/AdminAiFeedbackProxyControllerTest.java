package com.example.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.example.ai.service.AiProxyService;
import com.example.ai.service.AiProxyService.ProxyByteResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
class AdminAiFeedbackProxyControllerTest {

    @Mock
    private AiProxyService aiProxyService;

    @InjectMocks
    private AdminAiFeedbackProxyController controller;

    @Test
    @DisplayName("집계 조회는 AI 요약 엔드포인트로 전달하고 응답을 그대로 반환한다")
    void feedbackSummary_forwardsRequest() {
        byte[] aiBody = "{\"total_count\":0}".getBytes(StandardCharsets.UTF_8);
        when(aiProxyService.forwardGet("/ai/chat/feedback/summary?days=14&limit=5"))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, new HttpHeaders(), aiBody));

        ResponseEntity<byte[]> response = controller.feedbackSummary(14, 5);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(aiBody);
    }

    @Test
    @DisplayName("범위를 벗어난 값은 1~90일, 1~50건으로 보정한다")
    void feedbackSummary_clampsParameters() {
        when(aiProxyService.forwardGet("/ai/chat/feedback/summary?days=90&limit=1"))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, new HttpHeaders(), new byte[0]));

        assertThat(controller.feedbackSummary(999, 0).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
