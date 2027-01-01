package com.example.profile.storage.service;

import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 프로필 피드 썸네일의 존재 여부를 백그라운드에서 확인해 캐시한다.
 * 호출부 대부분이 DB 트랜잭션 안이므로 호출 스레드는 스토리지를 기다리지 않는다.
 * 확인 전에는 없는 것으로 답해 원본 이미지를 쓰게 한다.
 */
@Component
@Slf4j
public class ProfileThumbnailPresence {

    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);

    private final StorageStrategy storageStrategy;
    private final Executor executor;
    private final Cache<String, Boolean> results = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .build();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    @Autowired
    public ProfileThumbnailPresence(StorageStrategy storageStrategy) {
        this(storageStrategy, newCheckExecutor());
    }

    ProfileThumbnailPresence(StorageStrategy storageStrategy, Executor executor) {
        this.storageStrategy = storageStrategy;
        this.executor = executor;
    }

    boolean isKnownPresent(String bucket, String path) {
        String key = bucket + "/" + path;
        Boolean cached = results.getIfPresent(key);
        if (cached == null && inFlight.add(key)) {
            try {
                executor.execute(() -> check(key, bucket, path));
            } catch (RejectedExecutionException e) {
                inFlight.remove(key);
            }
            cached = results.getIfPresent(key);
        }
        return Boolean.TRUE.equals(cached);
    }

    private void check(String key, String bucket, String path) {
        try {
            Boolean exists = storageStrategy.exists(bucket, path).block(CHECK_TIMEOUT);
            results.put(key, Boolean.TRUE.equals(exists));
        } catch (Exception e) {
            // 실패는 캐시하지 않고 다음 요청에서 다시 확인한다.
            log.warn("프로필 썸네일 존재 여부 확인 실패: path={}, error={}", path, e.getMessage());
        } finally {
            inFlight.remove(key);
        }
    }

    private static ExecutorService newCheckExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500),
                task -> {
                    Thread thread = new Thread(task, "profile-thumbnail-check");
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    @PreDestroy
    void shutdown() {
        if (executor instanceof ExecutorService service) {
            service.shutdownNow();
        }
    }
}
