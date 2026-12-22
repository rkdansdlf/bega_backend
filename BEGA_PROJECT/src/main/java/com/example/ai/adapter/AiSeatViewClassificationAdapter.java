package com.example.ai.adapter;

import com.example.BegaDiary.Entity.SeatViewClassificationResult;
import com.example.BegaDiary.Service.port.SeatViewClassificationPort;
import com.example.ai.config.AiServiceSettings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

@Component
@RequiredArgsConstructor
@Slf4j
public class AiSeatViewClassificationAdapter implements SeatViewClassificationPort {

    private static final Duration AI_REQUEST_TIMEOUT = Duration.ofSeconds(20);

    private final AiServiceSettings aiServiceSettings;
    private final WebClient.Builder webClientBuilder;

    @Override
    public SeatViewClassificationResult classify(MultipartFile file) {
        String aiServiceUrl = aiServiceSettings.getResolvedServiceUrl();
        String aiInternalToken = aiServiceSettings.getResolvedInternalToken();

        if (!StringUtils.hasText(aiServiceUrl) || !StringUtils.hasText(aiInternalToken)) {
            throw new IllegalStateException("Seat-view AI classifier is not configured.");
        }

        Path tempFile = null;
        try {
            // 이미지를 byte[]로 힙에 통째 적재하지 않고 임시 파일 스트리밍으로 전송한다.
            tempFile = Files.createTempFile("ai-seat-view-", ".tmp");
            file.transferTo(tempFile);

            String fileName = StringUtils.hasText(file.getOriginalFilename())
                    ? file.getOriginalFilename()
                    : "seat-view.jpg";
            String contentType = file.getContentType();
            WebClient client = webClientBuilder.baseUrl(Objects.requireNonNull(aiServiceUrl)).build();

            try {
                return classifyWithUri(
                        client,
                        tempFile,
                        fileName,
                        contentType,
                        "/ai/vision/seat-view-classify",
                        aiInternalToken);
            } catch (WebClientResponseException exception) {
                if (exception.getStatusCode().value() == HttpStatus.NOT_FOUND.value()) {
                    log.warn("Primary seat-view AI endpoint not found, fallback to legacy path. cause={}",
                            exception.getMessage());
                    return classifyWithUri(
                            client,
                            tempFile,
                            fileName,
                            contentType,
                            "/vision/seat-view-classify",
                            aiInternalToken);
                }
                throw exception;
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("시야 사진 파일을 읽는 중 오류가 발생했습니다.");
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException e) {
                    log.warn("Failed to delete temporary seat-view upload file: {}", tempFile, e);
                }
            }
        }
    }

    private SeatViewClassificationResult classifyWithUri(
            WebClient client,
            Path imagePath,
            String filename,
            String contentType,
            String uri,
            String aiInternalToken) {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        MultipartBodyBuilder.PartBuilder part = builder.part("file", new FileSystemResource(imagePath))
                .filename(filename);
        if (StringUtils.hasText(contentType)) {
            try {
                part.contentType(MediaType.parseMediaType(contentType));
            } catch (IllegalArgumentException ignored) {
                // 잘못된 MIME 문자열이면 기본값으로 전송
            }
        }

        SeatViewClassificationResult result = client.post()
                .uri(uri)
                .header("X-Internal-Api-Key", aiInternalToken)
                .contentType(Objects.requireNonNull(MediaType.MULTIPART_FORM_DATA))
                .body(BodyInserters.fromMultipartData(builder.build()))
                .retrieve()
                .bodyToMono(SeatViewClassificationResult.class)
                .block(AI_REQUEST_TIMEOUT);

        if (result == null) {
            throw new IllegalStateException("Seat-view AI classifier returned empty response.");
        }

        return result;
    }
}
