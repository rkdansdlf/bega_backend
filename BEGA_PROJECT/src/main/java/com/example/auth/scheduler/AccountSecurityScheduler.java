package com.example.auth.scheduler;

import org.springframework.beans.factory.annotation.Value;
import com.example.common.readonly.ReadOnlyVerificationPolicy;
import org.springframework.context.annotation.Profile;

import com.example.auth.service.AccountDeletionService;
import com.example.auth.service.AccountSecurityService;
import com.example.auth.service.AccountContentAnonymizationRetryService;
import com.example.auth.service.AccountDeletionStaleDeferralMonitor;
import com.example.auth.repository.UserRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.jobrunr.scheduling.cron.Cron;
import org.springframework.stereotype.Component;

@Component
@Profile("!" + ReadOnlyVerificationPolicy.PROFILE)
@RequiredArgsConstructor
@Slf4j
public class AccountSecurityScheduler {

    private final JobScheduler jobScheduler;

    /**
     * 이 인스턴스가 배경 작업 서버(워커)인지 여부. 꺼진 노드(API 전용)는 recurring job 을 등록하지 않는다.
     * 등록은 jobs 테이블에 쓰기이므로 워커가 아닌 노드가 기동만으로 DB 를 바꾸는 것을 막는다.
     */
    @Value("${jobrunr.background-job-server.enabled:true}")
    private boolean backgroundJobServerEnabled = true;
    private final AccountSecurityService accountSecurityService;
    private final AccountDeletionService accountDeletionService;
    private final AccountContentAnonymizationRetryService contentRetryService;
    private final UserRepository userRepository;
    private final AccountDeletionStaleDeferralMonitor staleDeferralMonitor;

    @PostConstruct
    void registerJobs() {
        // 워커 노드에서만 recurring job 을 등록한다 (API 전용 노드는 DB 쓰기 없이 건너뜀)
        if (!backgroundJobServerEnabled) {
            return;
        }
        jobScheduler.scheduleRecurrently("account-security-events-cleanup", Cron.daily(3, 30),
                this::cleanupSecurityEvents);
        jobScheduler.scheduleRecurrently("account-deletion-finalizer", Cron.daily(4, 0),
                this::finalizePendingDeletions);
        jobScheduler.scheduleRecurrently("account-recovery-receipts-cleanup", "*/15 * * * *",
                this::cleanupExpiredRecoveryReceipts);
        jobScheduler.scheduleRecurrently("account-deletion-stale-deferral-check", Cron.daily(5, 0),
                this::checkStaleDeferredDeletions);
        jobScheduler.scheduleRecurrently("account-content-anonymization-retry", "*/10 * * * *",
                this::retryContentAnonymization);
    }

    @Job(name = "Cleanup Account Security Events")
    public void cleanupSecurityEvents() {
        accountSecurityService.cleanupOldSecurityEvents();
    }

    @Job(name = "Check Stale Deferred Account Deletions")
    public void checkStaleDeferredDeletions() {
        // Run both checks even if one fails, then rethrow so JobRunr still records and retries the failure.
        RuntimeException failure = null;
        try {
            staleDeferralMonitor.checkStaleDeferrals(java.time.LocalDateTime.now());
        } catch (RuntimeException ex) {
            failure = ex;
        }
        try {
            staleDeferralMonitor.checkStaleContentRetries(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        } catch (RuntimeException ex) {
            if (failure == null) {
                failure = ex;
            } else {
                failure.addSuppressed(ex);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    @Job(name = "Finalize Pending Account Deletions")
    public void finalizePendingDeletions() {
        accountDeletionService.finalizeDueDeletions();
    }

    @Job(name = "Cleanup Expired Account Recovery Receipts")
    public void cleanupExpiredRecoveryReceipts() {
        int deleted = accountDeletionService.cleanupExpiredRecoveryReceipts(java.time.LocalDateTime.now());
        if (deleted > 0) {
            log.info("Cleaned expired account recovery receipts count={}", deleted);
        }
    }

    @Job(name = "Retry Account Content Anonymization")
    public void retryContentAnonymization() {
        var ids = userRepository.findDueContentAnonymizationIds(
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC),
                org.springframework.data.domain.PageRequest.of(0, 100));
        for (Long id : ids) {
            try {
                contentRetryService.retry(id);
            } catch (RuntimeException ex) {
                log.warn("Account content anonymization retry failed: userId={}", id, ex);
                try {
                    contentRetryService.defer(id);
                } catch (RuntimeException deferError) {
                    log.warn("Account content anonymization deferral failed: userId={}", id, deferError);
                }
            }
        }
    }
}
