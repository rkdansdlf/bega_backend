package com.example.BegaDiary.Config;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class DiaryImageAsyncConfig {

    public static final String DIARY_IMAGE_TASK_EXECUTOR = "diaryImageTaskExecutor";

    @Bean(name = DIARY_IMAGE_TASK_EXECUTOR)
    public TaskExecutor diaryImageTaskExecutor(
            @Value("${app.diary.image-upload.core-pool-size:2}") int corePoolSize,
            @Value("${app.diary.image-upload.max-pool-size:4}") int maxPoolSize,
            @Value("${app.diary.image-upload.queue-capacity:50}") int queueCapacity) {
        int core = Math.max(1, corePoolSize);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("diary-image-");
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(Math.max(core, maxPoolSize));
        executor.setQueueCapacity(Math.max(0, queueCapacity));
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
