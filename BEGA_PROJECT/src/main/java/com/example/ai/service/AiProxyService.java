package com.example.ai.service;

import com.example.ai.config.AiServiceSettings;
import com.example.ai.dto.AiStreamHttpErrorResponse;
import com.example.ai.exception.AiProxyException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

@Slf4j
@Service
public class AiProxyService {

    public static final String AI_EVENT_VERSION_HEADER = "X-AI-Event-Version";

    private static final String CONNECTION_PROVIDER_NAME = "ai-proxy";
    private static final int DEFAULT_MAX_CONNECTIONS = 40;
    private static final int DEFAULT_PENDING_ACQUIRE_MAX_COUNT = 64;
    private static final Duration DEFAULT_PENDING_ACQUIRE_TIMEOUT = Duration.ofMillis(500);
    private static final Duration DEFAULT_STREAM_HEADER_TIMEOUT = Duration.ofSeconds(30);

    private final AiServiceSettings aiServiceSettings;
    private final WebClient.Builder webClientBuilder;
    private final Duration requestTimeout;
    private final Duration streamHeaderTimeout;
    private final ConnectionProvider connectionProvider;
    private final AiProxyMonitoringMetricsService metricsService;
    private final AiProxyErrorResponseMapper errorResponseMapper;
    private final AiProxyStreamSupport streamSupport;

    private volatile WebClient cachedClient;
    private volatile String cachedClientBaseUrl;

    @Autowired
    public AiProxyService(
            AiServiceSettings aiServiceSettings,
            WebClient.Builder webClientBuilder,
            AiProxyMonitoringMetricsService metricsService,
            @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.request-timeout-seconds:180}") long requestTimeoutSeconds,
            @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.stream-header-timeout-seconds:30}") long streamHeaderTimeoutSeconds,
            @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.max-connections:40}") int maxConnections,
            @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.pending-acquire-timeout-ms:500}") long pendingAcquireTimeoutMs,
            @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.pending-acquire-max-count:64}") int pendingAcquireMaxCount) {
        this(
                aiServiceSettings,
                webClientBuilder,
                metricsService,
                Duration.ofSeconds(Math.max(30L, requestTimeoutSeconds)),
                Duration.ofSeconds(Math.max(5L, streamHeaderTimeoutSeconds)),
                maxConnections,
                Duration.ofMillis(Math.max(1L, pendingAcquireTimeoutMs)),
                pendingAcquireMaxCount);
    }

    AiProxyService(
            AiServiceSettings aiServiceSettings,
            WebClient.Builder webClientBuilder,
            Duration requestTimeout) {
        this(
                aiServiceSettings,
                webClientBuilder,
                AiProxyMonitoringMetricsService.noop(),
                requestTimeout,
                requestTimeout,
                DEFAULT_MAX_CONNECTIONS,
                DEFAULT_PENDING_ACQUIRE_TIMEOUT,
                DEFAULT_PENDING_ACQUIRE_MAX_COUNT);
    }

    AiProxyService(
            AiServiceSettings aiServiceSettings,
            WebClient.Builder webClientBuilder,
            AiProxyMonitoringMetricsService metricsService,
            Duration requestTimeout) {
        this(
                aiServiceSettings,
                webClientBuilder,
                metricsService,
                requestTimeout,
                requestTimeout,
                DEFAULT_MAX_CONNECTIONS,
                DEFAULT_PENDING_ACQUIRE_TIMEOUT,
                DEFAULT_PENDING_ACQUIRE_MAX_COUNT);
    }

    AiProxyService(
            AiServiceSettings aiServiceSettings,
            WebClient.Builder webClientBuilder,
            AiProxyMonitoringMetricsService metricsService,
            Duration requestTimeout,
            Duration streamHeaderTimeout) {
        this(
                aiServiceSettings,
                webClientBuilder,
                metricsService,
                requestTimeout,
                streamHeaderTimeout,
                DEFAULT_MAX_CONNECTIONS,
                DEFAULT_PENDING_ACQUIRE_TIMEOUT,
                DEFAULT_PENDING_ACQUIRE_MAX_COUNT);
    }

    AiProxyService(
            AiServiceSettings aiServiceSettings,
            WebClient.Builder webClientBuilder,
            AiProxyMonitoringMetricsService metricsService,
            Duration requestTimeout,
            Duration streamHeaderTimeout,
            int maxConnections,
            Duration pendingAcquireTimeout,
            int pendingAcquireMaxCount) {
        this.aiServiceSettings = aiServiceSettings;
        this.webClientBuilder = webClientBuilder;
        this.requestTimeout = requestTimeout != null ? requestTimeout : Duration.ofSeconds(30);
        this.streamHeaderTimeout = streamHeaderTimeout != null
                ? streamHeaderTimeout
                : DEFAULT_STREAM_HEADER_TIMEOUT;
        this.metricsService = metricsService != null ? metricsService : AiProxyMonitoringMetricsService.noop();
        this.errorResponseMapper = new AiProxyErrorResponseMapper();
        this.streamSupport = new AiProxyStreamSupport();
        this.connectionProvider = ConnectionProvider.builder(CONNECTION_PROVIDER_NAME)
                .maxConnections(Math.max(1, maxConnections))
                .pendingAcquireTimeout(pendingAcquireTimeout != null
                        ? pendingAcquireTimeout
                        : DEFAULT_PENDING_ACQUIRE_TIMEOUT)
                .pendingAcquireMaxCount(Math.max(0, pendingAcquireMaxCount))
                .metrics(true)
                .build();
    }

    @PreDestroy
    void shutdownConnectionProvider() {
        connectionProvider.disposeLater().block(Duration.ofSeconds(5));
    }

    public ProxyByteResponse forwardJson(String uri, String payload) {
        return executeByteRequest(uri, internalToken -> client().post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> applyInternalAuth(headers, internalToken))
                .bodyValue(payload));
    }

    public ProxyByteResponse forwardGet(String uri) {
        return executeByteRequest(uri, internalToken -> client().get()
                .uri(uri)
                .headers(headers -> applyInternalAuth(headers, internalToken)));
    }

    public ProxyByteResponse forwardMultipart(String uri, MultipartFile file) {
        String filename = StringUtils.hasText(file.getOriginalFilename())
                ? file.getOriginalFilename()
                : "upload.bin";
        Path tempFile = null;
        try {
            // 최대 10MB 업로드를 byte[] 로 힙에 올리지 않고 임시 파일로 옮긴 뒤 청크 단위로 스트리밍한다.
            // 파일 리소스는 401 재시도(tokenCandidates 순회) 때마다 새로 열 수 있어 재시도에도 안전하다.
            tempFile = Files.createTempFile("ai-proxy-upload-", ".tmp");
            file.transferTo(tempFile);

            final Path payloadPath = tempFile;
            final String contentType = file.getContentType();

            // executeByteRequest 가 block(requestTimeout) 으로 동기 완료되므로 finally 에서 지워도 안전하다.
            return executeByteRequest(uri, internalToken -> {
                MultipartBodyBuilder builder = new MultipartBodyBuilder();
                MultipartBodyBuilder.PartBuilder part = builder.part("file", new FileSystemResource(payloadPath))
                        .filename(filename);
                if (StringUtils.hasText(contentType)) {
                    try {
                        part.contentType(MediaType.parseMediaType(contentType));
                    } catch (IllegalArgumentException ignored) {
                        // 잘못된 MIME 문자열이면 기본값으로 전송한다.
                    }
                }
                return client().post()
                        .uri(uri)
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .headers(headers -> applyInternalAuth(headers, internalToken))
                        .body(BodyInserters.fromMultipartData(builder.build()));
            });
        } catch (IOException e) {
            throw new AiProxyException(HttpStatus.BAD_REQUEST, "AI_PROXY_INVALID_UPLOAD_PAYLOAD", "업로드 파일을 읽을 수 없습니다.");
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    log.warn("Failed to delete temporary AI upload file: {}", tempFile, e);
                }
            }
        }
    }

    public ProxyStreamResponse forwardJsonStream(String uri, String payload) {
        return forwardJsonStream(uri, payload, null);
    }

    public ProxyStreamResponse forwardJsonStream(String uri, String payload, String eventVersion) {
        return executeStreamRequest(uri, internalToken -> client().post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    applyInternalAuth(headers, internalToken);
                    if (StringUtils.hasText(eventVersion)) {
                        headers.set(AI_EVENT_VERSION_HEADER, eventVersion.trim());
                    }
                })
                .bodyValue(payload));
    }

    public void writeStream(Flux<DataBuffer> bodyFlux, OutputStream outputStream) throws IOException {
        streamSupport.writeStream(bodyFlux, outputStream);
    }

    public byte[] serializeStreamError(AiStreamHttpErrorResponse error) {
        return errorResponseMapper.serializeStreamError(error);
    }

    private ProxyByteResponse executeByteRequest(
            String uri,
            Function<String, WebClient.RequestHeadersSpec<?>> requestFactory) {
        List<String> tokenCandidates = resolveInternalTokenCandidates();
        ProxyByteResponse lastResponse = null;

        for (int attemptIndex = 0; attemptIndex < tokenCandidates.size(); attemptIndex++) {
            lastResponse = exchangeByteRequest(uri, requestFactory.apply(tokenCandidates.get(attemptIndex)));
            if (lastResponse.status().value() != HttpStatus.UNAUTHORIZED.value() || attemptIndex == tokenCandidates.size() - 1) {
                return lastResponse;
            }
            log.warn("AI upstream rejected primary internal token for uri={}; retrying with local dev fallback token.", uri);
        }

        if (lastResponse == null) {
            throw new AiProxyException(HttpStatus.BAD_GATEWAY, "AI_UPSTREAM_EMPTY_RESPONSE", "AI 응답이 비어 있습니다.");
        }
        return lastResponse;
    }

    private ProxyByteResponse exchangeByteRequest(String uri, WebClient.RequestHeadersSpec<?> request) {
        long startedAtNanos = System.nanoTime();
        Integer statusCodeValue = null;
        String result = "failure";
        try {
            ProxyByteResponse response = request.exchangeToMono(clientResponse -> clientResponse
                    .bodyToMono(byte[].class)
                    .defaultIfEmpty(new byte[0])
                    .map(body -> {
                        HttpStatusCode statusCode = clientResponse.statusCode();
                        HttpHeaders headers = errorResponseMapper.filterResponseHeaders(clientResponse.headers().asHttpHeaders());
                        if (!statusCode.is2xxSuccessful()) {
                            log.warn("AI upstream returned status={} for uri={}", statusCode.value(), uri);
                            headers.setContentType(MediaType.APPLICATION_JSON);
                            body = errorResponseMapper.buildStandardizedErrorBody(statusCode);
                        }
                        return new ProxyByteResponse(statusCode, headers, body);
                    }))
                    .block(requestTimeout);

            if (response == null) {
                throw new AiProxyException(HttpStatus.BAD_GATEWAY, "AI_UPSTREAM_EMPTY_RESPONSE", "AI 응답이 비어 있습니다.");
            }
            statusCodeValue = response.status().value();
            result = streamSupport.resultForStatus(response.status());
            return response;
        } catch (WebClientRequestException e) {
            result = "connection_failure";
            throw streamSupport.mapRequestFailure(uri, aiServiceSettings.sanitizedServiceTarget(), e);
        } catch (IllegalStateException e) {
            RuntimeException mapped = streamSupport.mapBlockingFailure(uri, requestTimeout, e);
            result = streamSupport.resultForBlockingFailure(mapped);
            throw mapped;
        } finally {
            recordUpstreamRequest(uri, "byte", statusCodeValue, result, startedAtNanos);
        }
    }

    private ProxyStreamResponse executeStreamRequest(
            String uri,
            Function<String, WebClient.RequestHeadersSpec<?>> requestFactory) {
        List<String> tokenCandidates = resolveInternalTokenCandidates();
        ProxyStreamResponse lastResponse = null;

        for (int attemptIndex = 0; attemptIndex < tokenCandidates.size(); attemptIndex++) {
            lastResponse = exchangeStreamRequest(uri, requestFactory.apply(tokenCandidates.get(attemptIndex)));
            if (lastResponse.status().value() != HttpStatus.UNAUTHORIZED.value() || attemptIndex == tokenCandidates.size() - 1) {
                return lastResponse;
            }
            log.warn("AI upstream rejected primary internal token for stream uri={}; retrying with local dev fallback token.", uri);
        }

        if (lastResponse == null) {
            throw new AiProxyException(HttpStatus.BAD_GATEWAY, "AI_UPSTREAM_EMPTY_RESPONSE", "AI 응답이 비어 있습니다.");
        }
        return lastResponse;
    }

    private ProxyStreamResponse exchangeStreamRequest(String uri, WebClient.RequestHeadersSpec<?> request) {
        long startedAtNanos = System.nanoTime();
        Integer statusCodeValue = null;
        String result = "failure";
        try {
            ResponseEntity<Flux<DataBuffer>> entityResponse = request.retrieve()
                    .toEntityFlux(DataBuffer.class)
                    .block(streamHeaderTimeout);
            if (entityResponse == null) {
                throw new AiProxyException(HttpStatus.BAD_GATEWAY, "AI_UPSTREAM_EMPTY_RESPONSE", "AI 응답이 비어 있습니다.");
            }

            statusCodeValue = entityResponse.getStatusCode().value();
            result = streamSupport.resultForStatus(entityResponse.getStatusCode());
            HttpHeaders headers = errorResponseMapper.filterResponseHeaders(entityResponse.getHeaders());
            Flux<DataBuffer> bodyFlux = entityResponse.getBody() != null
                    ? entityResponse.getBody()
                    : Flux.empty();
            return new ProxyStreamResponse(
                    entityResponse.getStatusCode(),
                    headers,
                    bodyFlux,
                    null);
        } catch (WebClientResponseException e) {
            statusCodeValue = e.getStatusCode().value();
            result = "upstream_error";
            log.warn("AI upstream returned status={} for stream uri={}", e.getStatusCode().value(), uri);
            MediaType upstreamContentType = e.getHeaders().getContentType();
            HttpHeaders headers = errorResponseMapper.filterResponseHeaders(e.getHeaders());
            Long retryAfterSeconds = errorResponseMapper.normalizeRetryAfterHeader(headers);
            byte[] errorBody = errorResponseMapper.buildStandardizedStreamErrorBody(
                    e.getStatusCode(),
                    upstreamContentType,
                    headers,
                    retryAfterSeconds,
                    e.getResponseBodyAsByteArray());
            headers.setContentType(MediaType.APPLICATION_JSON);
            return new ProxyStreamResponse(
                    e.getStatusCode(),
                    headers,
                    Flux.empty(),
                    errorBody);
        } catch (WebClientRequestException e) {
            result = "connection_failure";
            throw streamSupport.mapRequestFailure(uri, aiServiceSettings.sanitizedServiceTarget(), e);
        } catch (IllegalStateException e) {
            RuntimeException mapped = streamSupport.mapBlockingFailure(uri, streamHeaderTimeout, e);
            result = streamSupport.resultForBlockingFailure(mapped);
            throw mapped;
        } finally {
            recordUpstreamRequest(uri, "stream_header", statusCodeValue, result, startedAtNanos);
        }
    }

    private WebClient client() {
        String aiServiceUrl = aiServiceSettings.getResolvedServiceUrl();
        if (!StringUtils.hasText(aiServiceUrl)) {
            log.error("AI service URL is not configured.");
            throw new AiProxyException(HttpStatus.SERVICE_UNAVAILABLE, "AI_SERVICE_URL_NOT_CONFIGURED", "AI 서비스 주소가 설정되지 않았습니다.");
        }

        WebClient localCached = cachedClient;
        if (localCached != null && aiServiceUrl.equals(cachedClientBaseUrl)) {
            return localCached;
        }

        synchronized (this) {
            if (cachedClient != null && aiServiceUrl.equals(cachedClientBaseUrl)) {
                return cachedClient;
            }
            try {
                WebClient built = webClientBuilder
                        .clientConnector(new ReactorClientHttpConnector(HttpClient.create(connectionProvider)))
                        .baseUrl(aiServiceUrl)
                        .build();
                cachedClient = built;
                cachedClientBaseUrl = aiServiceUrl;
                return built;
            } catch (IllegalArgumentException e) {
                log.error(
                        "AI service URL is invalid. target={} error_type={}",
                        aiServiceSettings.sanitizedServiceTarget(),
                        e.getClass().getSimpleName());
                throw new AiProxyException(HttpStatus.SERVICE_UNAVAILABLE, "AI_SERVICE_URL_INVALID", "AI 서비스 주소 설정이 올바르지 않습니다.");
            }
        }
    }

    private List<String> resolveInternalTokenCandidates() {
        List<String> tokenCandidates = aiServiceSettings.getResolvedInternalTokenCandidates();
        if (!tokenCandidates.isEmpty()) {
            return tokenCandidates;
        }
        return List.of("");
    }

    private void applyInternalAuth(HttpHeaders headers, String aiInternalToken) {
        if (!StringUtils.hasText(aiInternalToken)) {
            log.error("ai.internal-token is not configured.");
            throw new AiProxyException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_INTERNAL_AUTH_MISCONFIGURED",
                    "AI 내부 인증 설정이 누락되었습니다.");
        }
        headers.set("X-Internal-Api-Key", aiInternalToken);
    }

    private void recordUpstreamRequest(
            String uri,
            String mode,
            Integer statusCode,
            String result,
            long startedAtNanos) {
        metricsService.recordUpstreamRequest(uri, mode, statusCode, result, System.nanoTime() - startedAtNanos);
    }

    public record ProxyByteResponse(HttpStatusCode status, HttpHeaders headers, byte[] body) {
    }

    public record ProxyStreamResponse(
            HttpStatusCode status,
            HttpHeaders headers,
            Flux<DataBuffer> bodyFlux,
            byte[] errorBody) {
    }
}
