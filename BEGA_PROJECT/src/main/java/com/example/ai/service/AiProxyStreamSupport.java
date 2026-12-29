package com.example.ai.service;

import com.example.ai.exception.AiProxyException;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Flux;

@Slf4j
class AiProxyStreamSupport {

    void writeStream(Flux<DataBuffer> bodyFlux, OutputStream outputStream) throws IOException {
        try (Stream<byte[]> chunks = bodyFlux.map(dataBuffer -> {
            try {
                byte[] chunk = new byte[dataBuffer.readableByteCount()];
                dataBuffer.read(chunk);
                return chunk;
            } finally {
                DataBufferUtils.release(dataBuffer);
            }
        }).doOnDiscard(DataBuffer.class, DataBufferUtils::release).toStream(1)) {
            var iterator = chunks.iterator();
            while (iterator.hasNext()) {
                byte[] chunk = iterator.next();
                try {
                    outputStream.write(chunk);
                    outputStream.flush();
                } catch (IOException e) {
                    if (isClientDisconnect(e)) {
                        log.debug("Downstream client disconnected while streaming AI response.");
                        return;
                    }
                    throw e;
                }
            }
        }
    }

    AiProxyException mapRequestFailure(String uri, String sanitizedTarget, WebClientRequestException e) {
        Throwable rootCause = rootCause(e);
        log.error(
                "AI upstream connection failed. uri={} target={} causeClass={}",
                uri,
                sanitizedTarget,
                rootCause.getClass().getSimpleName());
        return new AiProxyException(HttpStatus.BAD_GATEWAY, "AI_UPSTREAM_CONNECTION_FAILED", "AI 서비스 연결에 실패했습니다.");
    }

    RuntimeException mapBlockingFailure(String uri, Duration timeout, IllegalStateException e) {
        if (e.getMessage() != null && e.getMessage().contains("Timeout on blocking read")) {
            log.error(
                    "AI upstream request timed out. uri={} timeout={}ms error_type={}",
                    uri,
                    timeout.toMillis(),
                    e.getClass().getSimpleName());
            return new AiProxyException(HttpStatus.GATEWAY_TIMEOUT, "AI_UPSTREAM_TIMEOUT", "AI 응답 시간이 초과되었습니다.");
        }
        return e;
    }

    String resultForStatus(HttpStatusCode statusCode) {
        if (statusCode != null && statusCode.is2xxSuccessful()) {
            return "success";
        }
        return "upstream_error";
    }

    String resultForBlockingFailure(RuntimeException exception) {
        if (exception instanceof AiProxyException aiProxyException
                && "AI_UPSTREAM_TIMEOUT".equals(aiProxyException.getCode())) {
            return "timeout";
        }
        return "failure";
    }

    private Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current != null && current.getCause() != null) {
            current = current.getCause();
        }
        return current == null ? throwable : current;
    }

    private boolean isClientDisconnect(IOException exception) {
        Throwable current = exception;
        while (current != null) {
            String className = current.getClass().getName();
            String message = current.getMessage();
            if ("org.apache.catalina.connector.ClientAbortException".equals(className)
                    || "org.apache.coyote.ClientAbortException".equals(className)) {
                return true;
            }
            if (message != null) {
                String normalized = message.toLowerCase();
                if (normalized.contains("broken pipe")
                        || normalized.contains("connection reset by peer")
                        || normalized.contains("connection reset")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
