package com.example.cheerboard.storage.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.cheerboard.storage.validator.ImageValidator;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.ConflictBusinessException;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.common.image.ImageUtil;
import com.example.media.service.DiaryDirectMediaUploadService;
import com.example.media.service.MediaObjectKeyGuard;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import reactor.core.publisher.Mono;

@ExtendWith(MockitoExtension.class)
class DiaryImageStorageServiceTest {

    @Mock
    private StorageStrategy storageStrategy;

    @Mock
    private ImageValidator validator;

    @Mock
    private StorageConfig config;

    @Mock
    private ImageUtil imageUtil;

    @Mock
    private ImageOptimizationMetricsService metricsService;

    @Mock
    private MediaObjectKeyGuard mediaObjectKeyGuard;

    @Mock
    private DiaryDirectMediaUploadService diaryDirectMediaUploadService;

    private DiaryImageStorageService service;

    @BeforeEach
    void setUp() {
        service = new DiaryImageStorageService(
                storageStrategy,
                validator,
                config,
                imageUtil,
                metricsService,
                mediaObjectKeyGuard,
                diaryDirectMediaUploadService);
    }

    @Test
    void uploadDiaryImages_handlesEmptyTooManyInvalidAndSuccess() throws Exception {
        ExecutorService directExecutor = Executors.newSingleThreadExecutor();
        try {
            assertThat(service.uploadDiaryImages(1L, 10L, List.of(), directExecutor).block()).isEmpty();

            MockMultipartFile file = new MockMultipartFile(
                    "images", "a.png", "image/png", "img".getBytes(StandardCharsets.UTF_8));
            when(config.getMaxImagesPerDiary()).thenReturn(1);
            assertThatThrownBy(() -> service.uploadDiaryImages(1L, 10L, List.of(file, file), directExecutor).block())
                    .isInstanceOf(IllegalArgumentException.class);
            verify(metricsService).recordReject("diary", "too_many_files");

            doThrow(new IllegalArgumentException("bad file")).when(validator).validateFile(file);
            assertThatThrownBy(() -> service.uploadDiaryImages(1L, 10L, List.of(file), directExecutor).block())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("bad file");
            verify(metricsService).recordReject("diary", "invalid_diary_image");

            org.mockito.Mockito.reset(validator);
            ImageUtil.ProcessedImage processed = new ImageUtil.ProcessedImage(
                    "webp-bytes".getBytes(StandardCharsets.UTF_8), "image/webp", "webp");
            when(imageUtil.process(file, "diary")).thenReturn(processed);
            when(diaryDirectMediaUploadService.upload(1L, processed)).thenReturn("media/diary/1/a.webp");

            List<String> uploaded = service.uploadDiaryImages(1L, 10L, List.of(file), directExecutor).block();
            assertThat(uploaded).containsExactly("media/diary/1/a.webp");
        } finally {
            directExecutor.shutdownNow();
        }
    }

    @Test
    void deleteDiaryImages_allowsManagedPathsAndHoldsLegacyOrUnverifiedPaths() {
        assertThat(service.deleteDiaryImages(List.of(), 1L, 10L).block()).isNull();

        when(config.getDiaryBucket()).thenReturn("diary-bucket");
        assertThat(service.deleteDiaryImages(List.of("media/diary/1/a.webp"), 1L, 10L).block()).isNull();
        verify(storageStrategy, never()).delete(anyString(), anyString());

        assertThatThrownBy(() -> service.deleteDiaryImages(List.of("diary/1/10/a.webp"), 1L, 10L).block())
                .isInstanceOfSatisfying(ConflictBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("LEGACY_DIARY_MEDIA_DELETE_UNAVAILABLE"));

        assertThatThrownBy(() -> service.deleteDiaryImages(
                List.of("https://cdn.example/diary/1/10/a.webp"), 1L, 10L).block())
                .isInstanceOfSatisfying(ConflictBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("LEGACY_DIARY_MEDIA_DELETE_UNAVAILABLE"));

        assertThatThrownBy(() -> service.deleteDiaryImages(List.of("/"), 1L, 10L).block())
                .isInstanceOfSatisfying(ConflictBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("LEGACY_DIARY_MEDIA_DELETE_UNAVAILABLE"));

        when(config.getDiaryBucket()).thenReturn(null);
        assertThatThrownBy(() -> service.deleteDiaryImages(List.of("media/diary/1/a.webp"), 1L, 10L).block())
                .isInstanceOfSatisfying(ConflictBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("LEGACY_DIARY_MEDIA_DELETE_UNAVAILABLE"));
    }

    @Test
    void sameDiaryStorageObject_matchesOnlyUnambiguousAliases() {
        when(config.getDiaryBucket()).thenReturn("diary-bucket");

        assertThat(service.sameDiaryStorageObject("/diary-bucket/diary/1/10/a.webp", "diary/1/10/a.webp")).isTrue();
        assertThat(service.sameDiaryStorageObject("diary/1/10/a.webp", "diary/1/10/b.webp")).isFalse();
        assertThat(service.sameDiaryStorageObject("https://example.invalid/diary/1/10/a.webp", "diary/1/10/a.webp"))
                .isFalse();
        assertThat(service.sameDiaryStorageObject("diary/1/10/a%2f.webp", "diary/1/10/a.webp")).isFalse();
    }

    @Test
    void normalizeDiaryStoragePaths_extractsManagedAndLegacyAndEnforcesWriteGuard() {
        when(config.getDiaryBucket()).thenReturn("diary-bucket");

        assertThat(service.normalizeDiaryStoragePath("https://cdn.example/media/diary/1/a.webp?sig=1"))
                .isEqualTo("media/diary/1/a.webp");
        assertThat(service.normalizeDiaryStoragePath("https://cdn.example/diary/1/10/a.webp?sig=1"))
                .isEqualTo("diary/1/10/a.webp");
        assertThat(service.normalizeDiaryStoragePath("diary-bucket/diary/1/10/b.webp"))
                .isEqualTo("diary/1/10/b.webp");
        assertThat(service.normalizeDiaryStoragePath("/diary/1/10/c.webp"))
                .isEqualTo("diary/1/10/c.webp");

        List<String> written = service.normalizeDiaryStoragePathsForWrite(
                List.of("https://cdn.example/media/diary/1/a.webp?sig=1"), 1L, 10L, false);
        assertThat(written).containsExactly("media/diary/1/a.webp");
        verify(mediaObjectKeyGuard).requireDiaryWriteKey("media/diary/1/a.webp", 1L, 10L, false);
    }

    @Test
    void getDiaryAndSeatViewSignedUrls_resolvesAuthorizedPathsAndHonorsDefaultTtl() {
        when(config.getDiaryBucket()).thenReturn("diary-bucket");
        when(config.getSignedUrlTtlSeconds()).thenReturn(600);

        when(mediaObjectKeyGuard.canReadDiaryKey("media/diary/1/ok.webp", 1L, 10L)).thenReturn(true);
        when(storageStrategy.getUrl("diary-bucket", "media/diary/1/ok.webp", 600))
                .thenReturn(Mono.just("https://signed/ok"));

        List<String> diaryUrls = service.getDiaryImageSignedUrls(
                List.of("media/diary/1/ok.webp", "https://external.example/img.png"),
                1L,
                10L).block();
        assertThat(diaryUrls).containsExactly("https://signed/ok", "https://external.example/img.png");

        // Current behavior: Mono.zip completes empty (block() returns null) if any item resolves to Mono.empty().
        when(mediaObjectKeyGuard.canReadDiaryKey("media/diary/1/denied.webp", 1L, 10L)).thenReturn(false);
        assertThat(service.getDiaryImageSignedUrls(
                List.of("media/diary/1/ok.webp", "media/diary/1/denied.webp"), 1L, 10L).block()).isNull();

        when(mediaObjectKeyGuard.canReadDiaryKey("media/diary/1/fail.webp", 1L, 10L)).thenReturn(true);
        when(storageStrategy.getUrl("diary-bucket", "media/diary/1/fail.webp", 600))
                .thenReturn(Mono.error(new RuntimeException("boom")));
        assertThat(service.getDiaryImageSignedUrls(
                List.of("media/diary/1/ok.webp", "media/diary/1/fail.webp"), 1L, 10L).block()).isNull();

        assertThat(service.getDiaryImageSignedUrls(
                List.of("https://external.example/img.png"), 1L, 10L, 120).block()).isNull();

        when(mediaObjectKeyGuard.canReadSeatViewKey("media/seat-view/1/ok.webp", 1L, 20L)).thenReturn(true);
        when(mediaObjectKeyGuard.canReadSeatViewKey("media/seat-view/1/denied.webp", 1L, 20L)).thenReturn(false);
        when(storageStrategy.getUrl("diary-bucket", "media/seat-view/1/ok.webp", 600))
                .thenReturn(Mono.just("https://signed/seat"));

        List<String> seatUrls = service.getSeatViewImageSignedUrls(
                List.of("media/seat-view/1/ok.webp"), 1L, 20L).block();
        assertThat(seatUrls).containsExactly("https://signed/seat");
        assertThat(service.getSeatViewImageSignedUrls(
                List.of("media/seat-view/1/ok.webp", "media/seat-view/1/denied.webp"), 1L, 20L).block()).isNull();
        verify(storageStrategy, never()).getUrl(anyString(), org.mockito.ArgumentMatchers.contains("denied"), anyInt());
    }

    @Test
    void downloadDiaryImageBytesForUser_enforcesAuthorizationAndReturnsBytes() {
        when(config.getDiaryBucket()).thenReturn("diary-bucket");
        when(mediaObjectKeyGuard.canReadDiaryKey("media/diary/1/denied.webp", 1L, 10L)).thenReturn(false);

        assertThatThrownBy(() -> service.downloadDiaryImageBytesForUser("media/diary/1/denied.webp", 1L, 10L))
                .isInstanceOfSatisfying(BadRequestBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND"));
        assertThatThrownBy(() -> service.downloadDiaryImageBytesForUser("https://external.example/a.png", 1L, 10L))
                .isInstanceOfSatisfying(BadRequestBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND"));
        verify(storageStrategy, never()).download(any(), any());

        byte[] expected = "img-data".getBytes(StandardCharsets.UTF_8);
        when(mediaObjectKeyGuard.canReadDiaryKey("media/diary/1/ok.webp", 1L, 10L)).thenReturn(true);
        when(storageStrategy.download("diary-bucket", "media/diary/1/ok.webp"))
                .thenReturn(Mono.just(new StoredObject(expected, "image/webp")));

        assertThat(service.downloadDiaryImageBytesForUser("media/diary/1/ok.webp", 1L, 10L)).isEqualTo(expected);
    }
}
