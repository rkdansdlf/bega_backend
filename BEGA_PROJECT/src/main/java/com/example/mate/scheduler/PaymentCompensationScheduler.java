package com.example.mate.scheduler;

import org.springframework.beans.factory.annotation.Value;
import com.example.common.readonly.ReadOnlyVerificationPolicy;
import org.springframework.context.annotation.Profile;

import com.example.mate.service.PaymentIntentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.scheduling.JobScheduler;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@Profile("!" + ReadOnlyVerificationPolicy.PROFILE)
@RequiredArgsConstructor
public class PaymentCompensationScheduler implements ApplicationRunner {

    private final JobScheduler jobScheduler;

    /**
     * 이 인스턴스가 배경 작업 서버(워커)인지 여부. 꺼진 노드(API 전용)는 recurring job 을 등록하지 않는다.
     * 등록은 jobs 테이블에 쓰기이므로 워커가 아닌 노드가 기동만으로 DB 를 바꾸는 것을 막는다.
     */
    @Value("${jobrunr.background-job-server.enabled:true}")
    private boolean backgroundJobServerEnabled = true;
    private final PaymentIntentService paymentIntentService;

    @Override
    public void run(ApplicationArguments args) {
        // 워커 노드에서만 recurring job 을 등록한다 (API 전용 노드는 DB 쓰기 없이 건너뜀)
        if (!backgroundJobServerEnabled) {
            return;
        }
        jobScheduler.scheduleRecurrently(
                "payment-intent-reconcile",
                "*/15 * * * *",
                paymentIntentService::reconcileCompensationTargets);
        log.info("Registered payment compensation reconciliation job");
    }
}
