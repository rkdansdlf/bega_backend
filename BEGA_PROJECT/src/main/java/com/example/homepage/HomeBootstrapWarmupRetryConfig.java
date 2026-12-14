package com.example.homepage;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class HomeBootstrapWarmupRetryConfig {

    @Bean(name = "homeBootstrapWarmupRetryExecutor", destroyMethod = "shutdown")
    ScheduledExecutorService homeBootstrapWarmupRetryExecutor() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                1,
                task -> new Thread(task, "home-bootstrap-warmup-retry"));
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
