package com.example.leaderboard.scheduler;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.leaderboard.service.PeriodScoreRecalculationService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PeriodScoreResetSchedulerTest {

    private final PeriodScoreRecalculationService service = mock(PeriodScoreRecalculationService.class);
    private final Instant now = Instant.parse("2026-12-13T15:00:05Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);

    @Test
    @DisplayName("비활성이면 점수를 건드리지 않는다")
    void disabledDoesNothing() {
        new PeriodScoreResetScheduler(service, false, clock).recalculatePeriodScores();

        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("활성이면 현재 시각으로 재계산하고 실패는 밖으로 던지지 않는다")
    void enabledRecalculatesAndSwallowsFailure() {
        when(service.recalculate(now)).thenThrow(new IllegalStateException("db down"));

        assertThatCode(() -> new PeriodScoreResetScheduler(service, true, clock).recalculatePeriodScores())
                .doesNotThrowAnyException();

        verify(service).recalculate(now);
    }
}
