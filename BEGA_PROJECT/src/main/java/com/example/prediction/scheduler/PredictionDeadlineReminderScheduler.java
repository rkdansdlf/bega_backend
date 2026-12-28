package com.example.prediction.scheduler;

import com.example.prediction.PredictionDeadlineReminderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 경기일 승부예측 마감 임박 알림 스케줄러.
 * KBO 경기 시작 시간대(11~19시)에 10분 주기로 미투표 응원팀 팬에게 1일 1회 알림을 발송한다.
 */
@Component
@Slf4j
public class PredictionDeadlineReminderScheduler {

    private final PredictionDeadlineReminderService reminderService;
    private final boolean enabled;
    private final int minLeadMinutes;
    private final int maxLeadMinutes;

    public PredictionDeadlineReminderScheduler(
            PredictionDeadlineReminderService reminderService,
            @Value("${app.prediction.deadline-reminder-scheduler.enabled:true}") boolean enabled,
            @Value("${app.prediction.deadline-reminder-scheduler.min-lead-minutes:15}") int minLeadMinutes,
            @Value("${app.prediction.deadline-reminder-scheduler.max-lead-minutes:45}") int maxLeadMinutes) {
        this.reminderService = reminderService;
        this.enabled = enabled;
        this.minLeadMinutes = minLeadMinutes;
        this.maxLeadMinutes = maxLeadMinutes;
    }

    @Scheduled(cron = "${app.prediction.deadline-reminder-scheduler.cron:0 */10 11-19 * * *}", zone = "Asia/Seoul")
    public void dispatchUpcomingDeadlineReminders() {
        if (!enabled) {
            log.debug("Skipping prediction deadline reminder because scheduler is disabled");
            return;
        }

        try {
            int sentCount = reminderService.sendUpcomingGameReminders(minLeadMinutes, maxLeadMinutes);
            if (sentCount > 0) {
                log.info("Dispatched {} prediction deadline reminders", sentCount);
            }
        } catch (Exception e) {
            log.error("Error dispatching prediction deadline reminders: {}", e.getMessage(), e);
        }
    }
}
