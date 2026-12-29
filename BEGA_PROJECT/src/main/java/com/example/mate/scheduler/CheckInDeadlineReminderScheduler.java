package com.example.mate.scheduler;

import com.example.mate.service.CheckInDeadlineReminderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 경기 당일 체크인 마감 임박 알림 스케줄러. */
@Component
@Slf4j
public class CheckInDeadlineReminderScheduler {

    private final CheckInDeadlineReminderService reminderService;
    private final boolean enabled;
    private final int minLeadMinutes;
    private final int maxLeadMinutes;

    public CheckInDeadlineReminderScheduler(
            CheckInDeadlineReminderService reminderService,
            @Value("${app.mate.checkin-reminder-scheduler.enabled:true}") boolean enabled,
            @Value("${app.mate.checkin-reminder-scheduler.min-lead-minutes:10}") int minLeadMinutes,
            @Value("${app.mate.checkin-reminder-scheduler.max-lead-minutes:60}") int maxLeadMinutes) {
        this.reminderService = reminderService;
        this.enabled = enabled;
        this.minLeadMinutes = minLeadMinutes;
        this.maxLeadMinutes = maxLeadMinutes;
    }

    @Scheduled(cron = "${app.mate.checkin-reminder-scheduler.cron:0 */10 10-20 * * *}", zone = "Asia/Seoul")
    public void dispatchCheckInReminders() {
        if (!enabled) {
            return;
        }
        try {
            int sentCount = reminderService.sendReminders(minLeadMinutes, maxLeadMinutes);
            if (sentCount > 0) {
                log.info("Dispatched {} check-in deadline reminders", sentCount);
            }
        } catch (Exception e) {
            log.error("Error dispatching check-in deadline reminders: {}", e.getMessage(), e);
        }
    }
}
