package com.example.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.ai.config.AiServiceSettings;
import com.example.common.service.port.ContentModerationDecision;
import java.io.IOException;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class AiContentModerationAdapterTest {

    @ParameterizedTest
    @MethodSource("invalidModerationResponses")
    void moderateUsesRuleFallbackForIncompleteUnknownOrMalformedSuccessfulResponse(String responseBody) {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        server.expect(requestTo("http://ai/moderation/safety-check"))
                .andRespond(withSuccess(responseBody, MediaType.APPLICATION_JSON));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(settings, restTemplate, new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
        server.verify();
    }

    private static Stream<String> invalidModerationResponses() {
        return Stream.of(
                """
                {"category":"SAFE","reason":"","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"MAYBE","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"UNKNOWN"}
                """,
                """
                {"category":"OTHER","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"INAPPROPRIATE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"BLOCK","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"HIGH"}
                """,
                """
                {"category":"SAFE","reason":"","action":"ALLOW","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"BLOCK","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                """,
                """
                {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"} trailing
                """,
                """
                {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                {"category":"INAPPROPRIATE","reason":"","action":"BLOCK","decisionSource":"MODEL","riskLevel":"HIGH"}
                """,
                "not-json",
                "null"
        );
    }

    @Test
    void moderateSendsInternalTokenAndMapsModelDecision() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        server.expect(requestTo("http://ai/moderation/safety-check"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE))
                .andExpect(header("X-Internal-Api-Key", "expected-token"))
                .andRespond(withSuccess(
                        """
                        {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                        """,
                        MediaType.APPLICATION_JSON));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(settings, restTemplate, new ObjectMapper());

        Optional<ContentModerationDecision> result = adapter.moderate("오늘 경기 정말 재밌었어요!");

        assertThat(result).contains(new ContentModerationDecision(
                "SAFE", "", "ALLOW", "MODEL", "LOW"));
        server.verify();
    }

    @Test
    void moderateReturnsEmptyWhenInternalTokenIsMissing() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("");
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, new RestTemplate(), new ObjectMapper());

        assertThat(adapter.moderate("병신")).isEmpty();
    }

    @Test
    void moderateReturnsEmptyWhenServiceUrlResolutionFails() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenThrow(new IllegalStateException("service configuration unavailable"));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, new RestTemplate(), new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
    }

    @Test
    void moderateReturnsEmptyWhenInternalTokenResolutionFails() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken())
                .thenThrow(new IllegalStateException("internal token resolution unavailable"));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, new RestTemplate(), new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
    }

    @Test
    void moderateReturnsEmptyWhenRequestFails() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        server.expect(requestTo("http://ai/moderation/safety-check"))
                .andRespond(withException(new IOException("connection unavailable")));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(settings, restTemplate, new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
        server.verify();
    }

    @Test
    void moderateDoesNotLogUpstreamErrorBody() {
        String errorBody = "MODERATION_RESPONSE_BODY_SENTINEL";
        AiServiceSettings settings = mock(AiServiceSettings.class);
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai.internal/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        server.expect(requestTo("http://ai.internal/moderation/safety-check"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR)
                        .contentType(MediaType.TEXT_PLAIN)
                        .body(errorBody));

        Logger logger = (Logger) LoggerFactory.getLogger(AiContentModerationAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                    settings, restTemplate, new ObjectMapper());

            assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
            server.verify();

            String loggedOutput = appender.list.stream()
                    .map(event -> event.getFormattedMessage() + "\n"
                            + (event.getThrowableProxy() == null
                                    ? ""
                                    : ThrowableProxyUtil.asString(event.getThrowableProxy())))
                    .collect(Collectors.joining("\n"));
            assertThat(loggedOutput).doesNotContain(errorBody);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }
}
