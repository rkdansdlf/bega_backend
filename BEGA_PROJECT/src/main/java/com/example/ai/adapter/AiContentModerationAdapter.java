package com.example.ai.adapter;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.ai.config.AiServiceSettings;
import com.example.common.service.port.ContentModerationDecision;
import com.example.common.service.port.ContentModerationPort;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

@Component
@Slf4j
public class AiContentModerationAdapter implements ContentModerationPort {

    private static final TypeReference<Map<String, Object>> RESPONSE_TYPE = new TypeReference<>() {};
    private static final Set<String> CATEGORIES = Set.of("SAFE", "INAPPROPRIATE", "SPAM", "SPOILER");
    private static final Set<String> ACTIONS = Set.of("ALLOW", "BLOCK");
    private static final Set<String> DECISION_SOURCES = Set.of("RULE", "MODEL", "FALLBACK");
    private static final Set<String> RISK_LEVELS = Set.of("LOW", "MEDIUM", "HIGH");

    private final AiServiceSettings aiServiceSettings;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    public AiContentModerationAdapter(
            AiServiceSettings aiServiceSettings,
            @Qualifier("aiRestTemplate") RestTemplate restTemplate,
            ObjectMapper objectMapper) {
        this.aiServiceSettings = aiServiceSettings;
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public Optional<ContentModerationDecision> moderate(String content) {
        try {
            String url = aiServiceSettings.buildUrl("/moderation/safety-check");
            if (!StringUtils.hasText(url)) {
                log.warn("AI moderation service URL is not configured; using rule fallback.");
                return Optional.empty();
            }

            String aiInternalToken = aiServiceSettings.getResolvedInternalToken();
            if (!StringUtils.hasText(aiInternalToken)) {
                log.warn("AI moderation internal token is not configured; using rule fallback.");
                return Optional.empty();
            }

            Map<String, String> request = Map.of("content", content);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-Internal-Api-Key", aiInternalToken);
            HttpEntity<Map<String, String>> requestEntity = new HttpEntity<>(request, headers);

            String responseBody = restTemplate.postForObject(url, requestEntity, String.class);
            if (!StringUtils.hasText(responseBody)) {
                return invalidResponse();
            }
            Map<String, Object> response;
            try {
                response = objectMapper.readerFor(RESPONSE_TYPE)
                        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(responseBody);
            } catch (JsonProcessingException exception) {
                return invalidResponse();
            }
            if (response == null) {
                return invalidResponse();
            }

            String category = normalizeEnum(response.get("category"), CATEGORIES);
            String action = normalizeEnum(response.get("action"), ACTIONS);
            String decisionSource = normalizeEnum(response.get("decisionSource"), DECISION_SOURCES);
            String riskLevel = normalizeEnum(response.get("riskLevel"), RISK_LEVELS);
            Object reasonValue = response.get("reason");
            if (category == null || action == null || decisionSource == null || riskLevel == null
                    || !(reasonValue instanceof String)) {
                return invalidResponse();
            }
            String reason = (String) reasonValue;
            if (!isDecisionConsistent(category, action, riskLevel)) {
                return invalidResponse();
            }

            return Optional.of(new ContentModerationDecision(
                    category, reason, action, decisionSource, riskLevel));
        } catch (Exception exception) {
            log.error(
                    "AI moderation request failed (target={}, error_type={}). Using rule fallback.",
                    aiServiceSettings.sanitizedServiceTarget(),
                    exception.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private String normalizeEnum(Object value, Set<String> allowedValues) {
        if (value instanceof String stringValue && !stringValue.isBlank()) {
            String normalized = stringValue.trim().toUpperCase(Locale.ROOT);
            return allowedValues.contains(normalized) ? normalized : null;
        }
        return null;
    }

    private boolean isDecisionConsistent(String category, String action, String riskLevel) {
        return !("ALLOW".equals(action)
                        && ("INAPPROPRIATE".equals(category) || "HIGH".equals(riskLevel)))
                && !("SAFE".equals(category) && "BLOCK".equals(action));
    }

    private Optional<ContentModerationDecision> invalidResponse() {
        log.warn("AI moderation response does not match the decision contract; using rule fallback.");
        return Optional.empty();
    }
}
