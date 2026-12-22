package com.example.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.ai.config.AiServiceSettings;
import com.example.common.service.port.ContentModerationDecision;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class AiContentModerationAdapterTest {

    @ParameterizedTest
    @MethodSource("invalidModerationResponses")
    void moderateUsesRuleFallbackForIncompleteUnknownOrMalformedSuccessfulResponse(String responseBody) {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        AtomicInteger calls = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            calls.incrementAndGet();
            assertThat(request.url().toString()).isEqualTo("http://ai/moderation/safety-check");
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(responseBody)
                    .build());
        };
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, WebClient.builder().exchangeFunction(exchange), new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
        assertThat(calls.get()).isEqualTo(1);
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
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        AtomicInteger calls = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            calls.incrementAndGet();
            assertThat(request.url().toString()).isEqualTo("http://ai/moderation/safety-check");
            assertThat(request.method()).isEqualTo(HttpMethod.POST);
            assertThat(request.headers().getFirst(HttpHeaders.CONTENT_TYPE))
                    .isEqualTo(MediaType.APPLICATION_JSON_VALUE);
            assertThat(request.headers().getFirst("X-Internal-Api-Key")).isEqualTo("expected-token");
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body("""
                          {"category":"SAFE","reason":"","action":"ALLOW","decisionSource":"MODEL","riskLevel":"LOW"}
                          """)
                    .build());
        };
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, WebClient.builder().exchangeFunction(exchange), new ObjectMapper());

        Optional<ContentModerationDecision> result = adapter.moderate("오늘 경기 정말 재밌었어요!");

        assertThat(result).contains(new ContentModerationDecision(
                "SAFE", "", "ALLOW", "MODEL", "LOW"));
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void moderateReturnsEmptyWhenInternalTokenIsMissing() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("");
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, WebClient.builder(), new ObjectMapper());

        assertThat(adapter.moderate("병신")).isEmpty();
    }

    @Test
    void moderateReturnsEmptyWhenServiceUrlResolutionFails() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenThrow(new IllegalStateException("service configuration unavailable"));
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, WebClient.builder(), new ObjectMapper());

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
                settings, WebClient.builder(), new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
    }

    @Test
    void moderateReturnsEmptyWhenRequestFails() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        AtomicInteger calls = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            calls.incrementAndGet();
            assertThat(request.url().toString()).isEqualTo("http://ai/moderation/safety-check");
            return Mono.error(new IOException("connection unavailable"));
        };
        AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                settings, WebClient.builder().exchangeFunction(exchange), new ObjectMapper());

        assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void moderateDoesNotLogUpstreamErrorBody() {
        String errorBody = "MODERATION_RESPONSE_BODY_SENTINEL";
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.buildUrl("/moderation/safety-check"))
                .thenReturn("http://ai.internal/moderation/safety-check");
        when(settings.getResolvedInternalToken()).thenReturn("expected-token");
        AtomicInteger calls = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            calls.incrementAndGet();
            assertThat(request.url().toString()).isEqualTo("http://ai.internal/moderation/safety-check");
            return Mono.just(ClientResponse.create(HttpStatus.INTERNAL_SERVER_ERROR)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN_VALUE)
                    .body(errorBody)
                    .build());
        };

        Logger logger = (Logger) LoggerFactory.getLogger(AiContentModerationAdapter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            AiContentModerationAdapter adapter = new AiContentModerationAdapter(
                    settings, WebClient.builder().exchangeFunction(exchange), new ObjectMapper());

            assertThat(adapter.moderate("오늘 경기 정말 재밌었어요!")).isEmpty();
            assertThat(calls.get()).isEqualTo(1);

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
