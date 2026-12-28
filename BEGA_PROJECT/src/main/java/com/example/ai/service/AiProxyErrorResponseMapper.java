package com.example.ai.service;

import com.example.ai.dto.AiStreamHttpErrorResponse;
import com.example.common.dto.ApiResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;

@Slf4j
class AiProxyErrorResponseMapper {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Set<String> PASS_THROUGH_HEADERS = Set.of(
            HttpHeaders.CONTENT_TYPE,
            HttpHeaders.CACHE_CONTROL,
            HttpHeaders.RETRY_AFTER,
            AiProxyService.AI_EVENT_VERSION_HEADER,
            "X-Accel-Buffering");
    private static final Set<String> CANONICAL_STREAM_ERROR_KEYS = Set.of(
            "code",
            "message",
            "detail",
            "retryable",
            "retry_after_seconds",
            "supported_versions");
    private static final Set<String> LEGACY_STREAM_ERROR_KEYS = Set.of("detail");
    private static final Set<String> LEGACY_STREAM_ERROR_DETAIL_KEYS = Set.of("code", "supported_versions");
    private static final List<String> SUPPORTED_EVENT_VERSIONS = List.of("1", "2");

    HttpHeaders filterResponseHeaders(HttpHeaders upstream) {
        HttpHeaders filtered = new HttpHeaders();
        upstream.forEach((name, values) -> {
            if (isPassThroughHeader(name)) {
                filtered.put(name, values);
            }
        });
        return filtered;
    }

    byte[] buildStandardizedErrorBody(HttpStatusCode statusCode) {
        AiUpstreamError error = resolveUpstreamError(statusCode);
        try {
            return OBJECT_MAPPER.writeValueAsBytes(ApiResponse.error(error.code(), error.message()));
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize AI proxy error response. status={}", statusCode.value(), e);
            return fallbackErrorJson(error);
        }
    }

    byte[] buildStandardizedStreamErrorBody(
            HttpStatusCode statusCode,
            MediaType upstreamContentType,
            HttpHeaders headers,
            Long retryAfterSeconds,
            byte[] upstreamBody) {
        if (statusCode.value() == HttpStatus.NOT_ACCEPTABLE.value()
                && isUnsupportedEventVersion(upstreamBody, upstreamContentType)) {
            headers.remove(HttpHeaders.RETRY_AFTER);
            return serializeStreamError(new AiStreamHttpErrorResponse(
                    "AI_EVENT_VERSION_UNSUPPORTED",
                    "지원하지 않는 AI 이벤트 버전입니다.",
                    null,
                    false,
                    null,
                    SUPPORTED_EVENT_VERSIONS));
        }
        return serializeStreamError(resolveStreamError(statusCode, retryAfterSeconds));
    }

    byte[] serializeStreamError(AiStreamHttpErrorResponse error) {
        try {
            return OBJECT_MAPPER.writeValueAsBytes(error);
        } catch (JsonProcessingException exception) {
            log.error("Failed to serialize AI stream error response. code={}", error.code(), exception);
            String fallback = "{\"code\":\"AI_STREAM_REQUEST_FAILED\",\"message\":\"AI 요청을 처리할 수 없습니다. 잠시 후 다시 시도해주세요.\",\"detail\":null,\"retryable\":false,\"retry_after_seconds\":null,\"supported_versions\":[]}";
            return fallback.getBytes(StandardCharsets.UTF_8);
        }
    }

    Long normalizeRetryAfterHeader(HttpHeaders headers) {
        List<String> values = headers.get(HttpHeaders.RETRY_AFTER);
        Long seconds = values != null && values.size() == 1
                ? parseRetryAfterSeconds(values.get(0))
                : null;
        if (seconds == null) {
            headers.remove(HttpHeaders.RETRY_AFTER);
            return null;
        }
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
        return seconds;
    }

    private boolean isPassThroughHeader(String headerName) {
        for (String allowedHeader : PASS_THROUGH_HEADERS) {
            if (allowedHeader.equalsIgnoreCase(headerName)) {
                return true;
            }
        }
        return false;
    }

    private boolean isUnsupportedEventVersion(byte[] upstreamBody, MediaType contentType) {
        if (!isApplicationJson(contentType) || upstreamBody == null || upstreamBody.length == 0) {
            return false;
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(upstreamBody);
            return isCanonicalUnsupportedEventVersion(root) || isLegacyUnsupportedEventVersion(root);
        } catch (IOException ignored) {
            return false;
        }
    }

    private boolean isCanonicalUnsupportedEventVersion(JsonNode root) {
        return hasExactKeys(root, CANONICAL_STREAM_ERROR_KEYS)
                && isExactUnsupportedVersionCode(root.get("code"))
                && root.get("message").isTextual()
                && StringUtils.hasText(root.get("message").textValue())
                && root.get("detail").isNull()
                && root.get("retryable").isBoolean()
                && !root.get("retryable").booleanValue()
                && root.get("retry_after_seconds").isNull()
                && hasExactSupportedVersions(root.get("supported_versions"));
    }

    private boolean isLegacyUnsupportedEventVersion(JsonNode root) {
        if (!hasExactKeys(root, LEGACY_STREAM_ERROR_KEYS)) {
            return false;
        }
        JsonNode detail = root.get("detail");
        return hasExactKeys(detail, LEGACY_STREAM_ERROR_DETAIL_KEYS)
                && isExactUnsupportedVersionCode(detail.get("code"))
                && hasExactSupportedVersions(detail.get("supported_versions"));
    }

    private boolean hasExactKeys(JsonNode node, Set<String> expectedKeys) {
        if (node == null || !node.isObject() || node.size() != expectedKeys.size()) {
            return false;
        }
        return expectedKeys.stream().allMatch(node::has);
    }

    private boolean isExactUnsupportedVersionCode(JsonNode code) {
        return code != null
                && code.isTextual()
                && "AI_EVENT_VERSION_UNSUPPORTED".equals(code.textValue());
    }

    private boolean hasExactSupportedVersions(JsonNode versions) {
        return versions != null
                && versions.isArray()
                && versions.size() == SUPPORTED_EVENT_VERSIONS.size()
                && versions.get(0).isTextual()
                && SUPPORTED_EVENT_VERSIONS.get(0).equals(versions.get(0).textValue())
                && versions.get(1).isTextual()
                && SUPPORTED_EVENT_VERSIONS.get(1).equals(versions.get(1).textValue());
    }

    private boolean isApplicationJson(MediaType contentType) {
        return contentType != null
                && MediaType.APPLICATION_JSON.getType().equalsIgnoreCase(contentType.getType())
                && MediaType.APPLICATION_JSON.getSubtype().equalsIgnoreCase(contentType.getSubtype());
    }

    private AiStreamHttpErrorResponse resolveStreamError(HttpStatusCode statusCode, Long retryAfterSeconds) {
        AiUpstreamError safe = resolveUpstreamError(statusCode);
        return new AiStreamHttpErrorResponse(
                safe.code(),
                safe.message(),
                null,
                statusCode.value() == HttpStatus.TOO_MANY_REQUESTS.value() || statusCode.is5xxServerError(),
                retryAfterSeconds,
                List.of());
    }

    private Long parseRetryAfterSeconds(String value) {
        if (!StringUtils.hasText(value) || !value.trim().matches("\\d+")) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private AiUpstreamError resolveUpstreamError(HttpStatusCode statusCode) {
        if (statusCode.value() == HttpStatus.UNAUTHORIZED.value()) {
            return new AiUpstreamError("AI_UPSTREAM_UNAUTHORIZED", "AI 서비스 인증에 실패했습니다.");
        }
        if (statusCode.value() == HttpStatus.FORBIDDEN.value()) {
            return new AiUpstreamError("AI_UPSTREAM_FORBIDDEN", "AI 서비스 접근이 거부되었습니다.");
        }
        if (statusCode.value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
            return new AiUpstreamError("AI_UPSTREAM_RATE_LIMITED", "AI 서비스 요청 한도를 초과했습니다.");
        }
        if (statusCode.is4xxClientError()) {
            return new AiUpstreamError("AI_UPSTREAM_BAD_REQUEST", "AI 서비스가 요청을 처리할 수 없습니다.");
        }
        return new AiUpstreamError("AI_UPSTREAM_UNAVAILABLE", "AI 서비스가 현재 사용할 수 없습니다.");
    }

    private byte[] fallbackErrorJson(AiUpstreamError error) {
        String payload = "{\"success\":false,\"code\":\"" + error.code() + "\",\"message\":\"" + error.message() + "\"}";
        return payload.getBytes(StandardCharsets.UTF_8);
    }

    private record AiUpstreamError(String code, String message) {
    }
}
