package com.example.cheerboard.scheduler;

import org.springframework.beans.factory.annotation.Value;
import com.example.cheerboard.service.CheerModerationCaseStaleMonitor;
import com.example.common.readonly.ReadOnlyVerificationPolicy;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.jobrunr.scheduling.cron.Cron;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("!" + ReadOnlyVerificationPolicy.PROFILE)
@RequiredArgsConstructor
@Slf4j
public class CheerModerationCaseScheduler {

    private final JobScheduler jobScheduler;

    /**
     * 이 인스턴스가 배경 작업 서버(워커)인지 여부. 꺼진 노드(API 전용)는 recurring job 을 등록하지 않는다.
     * 등록은 jobs 테이블에 쓰기이므로 워커가 아닌 노드가 기동만으로 DB 를 바꾸는 것을 막는다.
     */
    @Value("${jobrunr.background-job-server.enabled:true}")
    private boolean backgroundJobServerEnabled = true;
    private final CheerModerationCaseStaleMonitor staleCaseMonitor;

    @PostConstruct
    void registerJobs() {
        // 워커 노드에서만 recurring job 을 등록한다 (API 전용 노드는 DB 쓰기 없이 건너뜀)
        if (!backgroundJobServerEnabled) {
            return;
        }
        jobScheduler.scheduleRecurrently("cheer-moderation-stale-case-check", Cron.daily(5, 30),
                this::checkStaleModerationCases);
    }

    @Job(name = "Check Stale Cheer Moderation Cases")
    public void checkStaleModerationCases() {
        int stale = staleCaseMonitor.checkStaleCases(java.time.LocalDateTime.now());
        log.info("Open cheer moderation cases older than 7 days: count={}", stale);
    }
}
