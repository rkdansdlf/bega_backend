package com.example.ai.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Entity.SeatViewClassificationResult;
import com.example.ai.config.AiServiceSettings;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

class AiSeatViewClassificationAdapterTest {

    @Test
    void classifyUsesCanonicalEndpointAndInternalToken() {
        AiServiceSettings settings = settings();
        List<String> paths = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        ExchangeFunction exchange = request -> {
            paths.add(request.url().getPath());
            tokens.add(request.headers().getFirst("X-Internal-Api-Key"));
            return Mono.just(jsonResponse(HttpStatus.OK));
        };
        AiSeatViewClassificationAdapter adapter = new AiSeatViewClassificationAdapter(
                settings,
                WebClient.builder().exchangeFunction(exchange));

        SeatViewClassificationResult result = adapter.classify(validImage());

        assertThat(result.getLabel()).isEqualTo("CLEAR");
        assertThat(paths).containsExactly("/ai/vision/seat-view-classify");
        assertThat(tokens).containsExactly("internal-token");
    }

    @Test
    void classifyFallsBackToLegacyEndpointOnlyAfterCanonical404() {
        AiServiceSettings settings = settings();
        List<String> paths = new ArrayList<>();
        ExchangeFunction exchange = request -> {
            paths.add(request.url().getPath());
            if (paths.size() == 1) {
                return Mono.just(ClientResponse.create(HttpStatus.NOT_FOUND).build());
            }
            return Mono.just(jsonResponse(HttpStatus.OK));
        };
        AiSeatViewClassificationAdapter adapter = new AiSeatViewClassificationAdapter(
                settings,
                WebClient.builder().exchangeFunction(exchange));

        adapter.classify(validImage());

        assertThat(paths).containsExactly(
                "/ai/vision/seat-view-classify",
                "/vision/seat-view-classify");
    }

    @Test
    void classifyStreamsFileBodyWithOriginalFilenameAndContentType() throws IOException {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ai/vision/seat-view-classify", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] response = "{\"label\":\"CLEAR\",\"confidence\":0.9,\"reason\":\"ok\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            AiServiceSettings settings = settings();
            when(settings.getResolvedServiceUrl())
                    .thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
            AiSeatViewClassificationAdapter adapter =
                    new AiSeatViewClassificationAdapter(settings, WebClient.builder());

            adapter.classify(new MockMultipartFile(
                    "file", "seat.png", MediaType.IMAGE_PNG_VALUE,
                    "PAYLOAD-MARKER".getBytes(StandardCharsets.US_ASCII)));

            assertThat(body.get())
                    .contains("filename=\"seat.png\"")
                    .contains(MediaType.IMAGE_PNG_VALUE)
                    .contains("PAYLOAD-MARKER");
        } finally {
            server.stop(0);
        }
    }

    private AiServiceSettings settings() {
        AiServiceSettings settings = mock(AiServiceSettings.class);
        when(settings.getResolvedServiceUrl()).thenReturn("http://ai.internal");
        when(settings.getResolvedInternalToken()).thenReturn("internal-token");
        return settings;
    }

    private MockMultipartFile validImage() {
        return new MockMultipartFile(
                "file", "seat.jpg", MediaType.IMAGE_JPEG_VALUE, new byte[] {1});
    }

    private ClientResponse jsonResponse(HttpStatus status) {
        return ClientResponse.create(status)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .body("{\"label\":\"CLEAR\",\"confidence\":0.9,\"reason\":\"ok\"}")
                .build();
    }
}
