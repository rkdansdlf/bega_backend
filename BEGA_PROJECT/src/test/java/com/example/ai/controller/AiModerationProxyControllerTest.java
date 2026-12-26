package com.example.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.ai.dto.AiModerationSafetyCheckRequest;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
class AiModerationProxyControllerTest {

    @Mock
    private AiProxyService aiProxyService;

    @InjectMocks
    private AiModerationProxyController controller;

    @Test
    @DisplayName("사전 안전 점검 요청은 앞뒤 공백을 제거한 JSON으로 AI 모더레이션 엔드포인트에 전달한다")
    void checkCheerSafety_forwardsTrimmedPayload() {
        byte[] aiBody = "{\"category\":\"SAFE\",\"action\":\"ALLOW\",\"riskLevel\":\"LOW\"}"
                .getBytes(StandardCharsets.UTF_8);
        HttpHeaders aiHeaders = new HttpHeaders();
        aiHeaders.setContentType(MediaType.APPLICATION_JSON);
        when(aiProxyService.forwardJson(
                eq(AiModerationProxyController.AI_MODERATION_PATH),
                eq("{\"content\":\"오늘 잠실 직관 화이팅!\"}")))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, aiHeaders, aiBody));

        ResponseEntity<byte[]> response = controller.checkCheerSafety(
                new AiModerationSafetyCheckRequest("  오늘 잠실 직관 화이팅!  "));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo(aiBody);
        verify(aiProxyService).forwardJson(
                eq(AiModerationProxyController.AI_MODERATION_PATH),
                eq("{\"content\":\"오늘 잠실 직관 화이팅!\"}"));
    }

    @Test
    @DisplayName("빈 본문은 AI 서버를 호출하지 않고 400 Bad Request를 반환한다")
    void checkCheerSafety_rejectsBlankContent() {
        ResponseEntity<byte[]> response = controller.checkCheerSafety(
                new AiModerationSafetyCheckRequest("   "));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).contains("점검할 내용");
        verifyNoInteractions(aiProxyService);
    }

    @Test
    @DisplayName("최대 길이를 초과한 본문은 400 Bad Request를 반환한다")
    void checkCheerSafety_rejectsOversizedContent() {
        String oversized = "가".repeat(AiModerationProxyController.MAX_CONTENT_LENGTH + 1);
        ResponseEntity<byte[]> response = controller.checkCheerSafety(
                new AiModerationSafetyCheckRequest(oversized));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).contains("최대 글자 수");
        verifyNoInteractions(aiProxyService);
    }

    @Test
    @DisplayName("어드민 신고 트리아지 요청도 개행과 따옴표를 이스케이프해 AI 모더레이션으로 프록시한다")
    void triageReportSafety_forwardsEscapedPayload() {
        byte[] aiBody = "{\"category\":\"INAPPROPRIATE\",\"action\":\"BLOCK\",\"riskLevel\":\"HIGH\"}"
                .getBytes(StandardCharsets.UTF_8);
        when(aiProxyService.forwardJson(
                eq(AiModerationProxyController.AI_MODERATION_PATH),
                eq("{\"content\":\"[신고 사유] 욕설\\n\\\"문제 본문\\\"\"}")))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, new HttpHeaders(), aiBody));

        ResponseEntity<byte[]> response = controller.triageReportSafety(
                new AiModerationSafetyCheckRequest("[신고 사유] 욕설\n\"문제 본문\""));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).contains("HIGH");
    }

    @Test
    @DisplayName("게시글 상한인 5,000 code point 본문은 이모지가 섞여도 점검한다")
    void checkCheerSafety_acceptsLongestPost() {
        when(aiProxyService.forwardJson(
                eq(AiModerationProxyController.AI_MODERATION_PATH),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, new HttpHeaders(), new byte[0]));

        ResponseEntity<byte[]> response = controller.checkCheerSafety(
                new AiModerationSafetyCheckRequest("⚾".repeat(2500) + "🔥".repeat(2500)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("트리아지는 최장 게시글에 신고 사유 머리말이 붙어도 받는다")
    void triageReportSafety_acceptsLongestPostWithReasonHeader() {
        when(aiProxyService.forwardJson(
                eq(AiModerationProxyController.AI_MODERATION_PATH),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(new ProxyByteResponse(HttpStatus.OK, new HttpHeaders(), new byte[0]));

        ResponseEntity<byte[]> response = controller.triageReportSafety(new AiModerationSafetyCheckRequest(
                "[신고 사유] INAPPROPRIATE_CONTENT\n[게시물 내용] " + "가".repeat(5000)));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
