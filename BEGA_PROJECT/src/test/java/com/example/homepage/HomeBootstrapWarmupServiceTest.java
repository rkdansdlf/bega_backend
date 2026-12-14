package com.example.homepage;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.example.kbo.validation.ManualBaseballDataMissingItem;
import com.example.kbo.validation.ManualBaseballDataRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

@ExtendWith(MockitoExtension.class)
class HomeBootstrapWarmupServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-05-15T00:00:00Z"), ZoneId.of("Asia/Seoul"));
    private static final Duration WARMUP_SECTION_TIMEOUT = Duration.ofSeconds(3);

    @Mock
    private HomePageFacadeService homePageFacadeService;

    @Mock
    private ScheduledExecutorService retryExecutor;

    private HomeBootstrapWarmupService createService(
            boolean enabled,
            Duration partialRetryDelay,
            boolean rankingWarmupEnabled,
            int maxWarmupAttempts) {
        return new HomeBootstrapWarmupService(
                homePageFacadeService,
                FIXED_CLOCK,
                enabled,
                partialRetryDelay,
                WARMUP_SECTION_TIMEOUT,
                rankingWarmupEnabled,
                maxWarmupAttempts,
                retryExecutor);
    }

    @Test
    @DisplayName("Spring 구성은 warm-up 서비스에 전용 retry executor를 주입한다")
    void springConfigurationProvidesRetryExecutor() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(HomePageFacadeService.class, () -> homePageFacadeService);
            context.register(HomeBootstrapWarmupRetryConfig.class, HomeBootstrapWarmupService.class);
            context.refresh();

            Assertions.assertNotNull(context.getBean(HomeBootstrapWarmupService.class));
            Assertions.assertNotNull(
                    context.getBean("homeBootstrapWarmupRetryExecutor", ScheduledExecutorService.class));
        }
    }

    @Test
    @DisplayName("warm-up이 활성화되면 서버 기준 오늘 bootstrap을 미리 조회한다")
    void warmupTodayBootstrapLoadsTodayWhenEnabled() {
        HomeBootstrapWarmupService service = createService(true, Duration.ofMillis(500), true, 2);
        when(homePageFacadeService.refreshBootstrap(LocalDate.of(2026, 5, 15), WARMUP_SECTION_TIMEOUT))
                .thenReturn(completeBootstrapResponse());

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(LocalDate.of(2026, 5, 15), WARMUP_SECTION_TIMEOUT);
        verify(homePageFacadeService).getRankingSnapshot(LocalDate.of(2026, 5, 15), null);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("warm-up이 비활성화되면 bootstrap을 조회하지 않는다")
    void warmupTodayBootstrapSkipsWhenDisabled() {
        HomeBootstrapWarmupService service = createService(false, Duration.ofMillis(500), true, 2);

        service.warmupTodayBootstrap();

        verifyNoInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("warm-up partial 응답은 설정된 지연 후 재시도하고 complete일 때 ranking을 갱신한다")
    void warmupTodayBootstrapRetriesPartialOnceThenWarmsRankingAfterComplete() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ofMillis(500), true, 2);
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ScheduledFuture<?> scheduledFuture = org.mockito.Mockito.mock(ScheduledFuture.class);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponse(), completeBootstrapResponse());
        when(retryExecutor.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    retry.set(invocation.getArgument(0));
                    return scheduledFuture;
                });

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verify(retryExecutor).schedule(any(Runnable.class), eq(500L), eq(TimeUnit.MILLISECONDS));
        Assertions.assertNotNull(retry.get());

        service.warmupTodayBootstrap();
        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);

        retry.get().run();

        verify(homePageFacadeService, org.mockito.Mockito.times(2))
                .refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verify(homePageFacadeService).getRankingSnapshot(today, null);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("warm-up partial 응답이 반복되면 max-attempts까지만 조회한다")
    void warmupTodayBootstrapStopsAfterMaxAttemptsWhenPartialPersists() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ofMillis(500), true, 2);
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ScheduledFuture<?> scheduledFuture = org.mockito.Mockito.mock(ScheduledFuture.class);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponse(), partialBootstrapResponse());
        when(retryExecutor.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    retry.set(invocation.getArgument(0));
                    return scheduledFuture;
                });

        service.warmupTodayBootstrap();
        retry.get().run();

        verify(homePageFacadeService, org.mockito.Mockito.times(2))
                .refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verify(retryExecutor).schedule(any(Runnable.class), eq(500L), eq(TimeUnit.MILLISECONDS));
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("음수 retry delay는 기본 지연으로 정규화한다")
    void warmupTodayBootstrapNormalizesNegativeRetryDelay() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ofMillis(-1), true, 2);
        AtomicReference<Runnable> retry = new AtomicReference<>();
        ScheduledFuture<?> scheduledFuture = org.mockito.Mockito.mock(ScheduledFuture.class);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponse(), completeBootstrapResponse());
        when(retryExecutor.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS)))
                .thenAnswer(invocation -> {
                    retry.set(invocation.getArgument(0));
                    return scheduledFuture;
                });

        service.warmupTodayBootstrap();

        verify(retryExecutor).schedule(any(Runnable.class), eq(500L), eq(TimeUnit.MILLISECONDS));
        Assertions.assertNotNull(retry.get());
        retry.get().run();

        verify(homePageFacadeService, org.mockito.Mockito.times(2))
                .refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verify(homePageFacadeService).getRankingSnapshot(today, null);
    }

    @Test
    @DisplayName("warm-up은 section 목록이 있으면 fallback/timeout flag가 false여도 partial로 보고 멈춘다")
    void warmupTodayBootstrapStopsWhenSectionListsArePresentEvenIfFlagsAreFalse() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ZERO, true, 1);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponseWithFalseFlags());

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("warm-up은 manual-data metadata가 있으면 section 실패가 없어도 partial로 보고 멈춘다")
    void warmupTodayBootstrapStopsWhenManualDataRequestExistsWithoutFailedSections() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ZERO, true, 2);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponseWithManualDataOnly());

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verifyNoInteractions(retryExecutor);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("ranking snapshot warm-up 실패는 bootstrap warm-up을 실패시키지 않는다")
    void warmupTodayBootstrapDoesNotPropagateRankingSnapshotWarmupFailure() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ZERO, true, 2);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(completeBootstrapResponse());
        when(homePageFacadeService.getRankingSnapshot(today, null))
                .thenThrow(new IllegalStateException("ranking cache unavailable"));

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verify(homePageFacadeService).getRankingSnapshot(today, null);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("ranking warm-up이 비활성화되면 bootstrap cache만 갱신한다")
    void warmupTodayBootstrapSkipsRankingSnapshotWhenRankingWarmupDisabled() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ZERO, false, 2);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(completeBootstrapResponse());

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    @Test
    @DisplayName("max-attempts가 0이면 한 번만 조회하고 재시도하지 않는다")
    void warmupTodayBootstrapClampsMaxAttemptsToOne() {
        LocalDate today = LocalDate.of(2026, 5, 15);
        HomeBootstrapWarmupService service = createService(true, Duration.ZERO, true, 0);
        when(homePageFacadeService.refreshBootstrap(today, WARMUP_SECTION_TIMEOUT))
                .thenReturn(partialBootstrapResponse());

        service.warmupTodayBootstrap();

        verify(homePageFacadeService).refreshBootstrap(today, WARMUP_SECTION_TIMEOUT);
        verifyNoInteractions(retryExecutor);
        verifyNoMoreInteractions(homePageFacadeService);
    }

    private HomeBootstrapResponseDto completeBootstrapResponse() {
        return HomeBootstrapResponseDto.builder()
                .selectedDate("2026-05-15")
                .loadState(HomeBootstrapLoadStateDto.builder()
                        .isFallback(false)
                        .timedOut(false)
                        .timedOutSections(List.of())
                        .failedSections(List.of())
                        .build())
                .build();
    }

    private HomeBootstrapResponseDto partialBootstrapResponse() {
        return HomeBootstrapResponseDto.builder()
                .selectedDate("2026-05-15")
                .loadState(HomeBootstrapLoadStateDto.builder()
                        .isFallback(true)
                        .timedOut(true)
                        .timedOutSections(List.of("scheduledGamesWindow"))
                        .failedSections(List.of("scheduledGamesWindow"))
                        .build())
                .build();
    }

    private HomeBootstrapResponseDto partialBootstrapResponseWithFalseFlags() {
        return HomeBootstrapResponseDto.builder()
                .selectedDate("2026-05-15")
                .loadState(HomeBootstrapLoadStateDto.builder()
                        .isFallback(false)
                        .timedOut(false)
                        .timedOutSections(List.of("scheduledGamesWindow"))
                        .failedSections(List.of("scheduledGamesWindow"))
                        .build())
                .build();
    }

    private HomeBootstrapResponseDto partialBootstrapResponseWithManualDataOnly() {
        return HomeBootstrapResponseDto.builder()
                .selectedDate("2026-05-15")
                .loadState(HomeBootstrapLoadStateDto.builder()
                        .isFallback(false)
                        .timedOut(false)
                        .timedOutSections(List.of())
                        .failedSections(List.of())
                        .failureReason("manual-data-required")
                        .manualDataRequest(new ManualBaseballDataRequest(
                                "home.schedule",
                                List.of(new ManualBaseballDataMissingItem(
                                        "final_score",
                                        "최종 점수",
                                        "과거 경기의 최종 점수가 비어 있습니다.",
                                        "home_score, away_score")),
                                "다음 야구 데이터가 필요합니다: 경기 ID=20260515LGKT0",
                                true))
                        .build())
                .build();
    }
}
