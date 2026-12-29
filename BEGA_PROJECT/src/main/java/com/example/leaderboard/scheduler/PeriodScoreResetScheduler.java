package com.example.leaderboard.scheduler;

import com.example.leaderboard.service.PeriodScoreRecalculationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * 기간 점수 초기화 스케줄러.
 *
 * 매일 KST 자정 직후와 기동 직후에 재계산한다. 놓친 실행은 다음 실행에서 복구된다.
 * 처음 켜면 기존 누적값을 덮어쓰므로 기본은 비활성이다.
 */
@Component
@Slf4j
public class PeriodScoreResetScheduler {

    private final PeriodScoreRecalculationService recalculationService;
    private final boolean enabled;
    private final Clock clock;

    @Autowired
    public PeriodScoreResetScheduler(
            PeriodScoreRecalculationService recalculationService,
            @Value("${app.leaderboard.period-score-reset.enabled:false}") boolean enabled) {
        this(recalculationService, enabled, Clock.systemUTC());
    }

    PeriodScoreResetScheduler(
            PeriodScoreRecalculationService recalculationService, boolean enabled, Clock clock) {
        this.recalculationService = recalculationService;
        this.enabled = enabled;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(cron = "5 0 0 * * *", zone = "Asia/Seoul")
    public void recalculatePeriodScores() {
        if (!enabled) {
            return;
        }
        try {
            recalculationService.recalculate(clock.instant());
        } catch (Exception e) {
            // 기동 실패로 번지지 않게 한다. 다음 실행에서 다시 계산한다.
            log.error("Failed to recalculate period scores", e);
        }
    }
}
