package com.example.cheerboard.service;

import com.example.common.readonly.ReadOnlyVerificationPolicy;
import org.springframework.context.annotation.Profile;

import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostHotScoreProjection;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.scheduling.JobScheduler;
import org.jobrunr.scheduling.cron.Cron;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import java.util.Objects;
import java.util.Set;

@Slf4j
@Component
@Profile("!" + ReadOnlyVerificationPolicy.PROFILE)
public class PostSyncScheduler implements ApplicationRunner {

    private final RedisPostService redisPostService;
    private final CheerPostViewSyncService viewSyncService;
    private final CheerService cheerService;
    private final JobScheduler jobScheduler;

    /**
     * 이 인스턴스가 배경 작업 서버(워커)인지 여부. 꺼진 노드(API 전용)는 recurring job 을 등록하지 않는다.
     * 등록은 jobs 테이블에 쓰기이므로 워커가 아닌 노드가 기동만으로 DB 를 바꾸는 것을 막는다.
     */
    @Value("${jobrunr.background-job-server.enabled:true}")
    private boolean backgroundJobServerEnabled = true;
    private final boolean schedulerEnabled;

    public PostSyncScheduler(
            RedisPostService redisPostService,
            CheerPostViewSyncService viewSyncService,
            CheerService cheerService,
            JobScheduler jobScheduler,
            @Value("${app.cheer.post-sync.scheduler.enabled:true}") boolean schedulerEnabled) {
        this.redisPostService = redisPostService;
        this.viewSyncService = viewSyncService;
        this.cheerService = cheerService;
        this.jobScheduler = jobScheduler;
        this.schedulerEnabled = schedulerEnabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 워커 노드에서만 recurring job 을 등록한다 (API 전용 노드는 DB 쓰기 없이 건너뜀)
        if (!backgroundJobServerEnabled) {
            return;
        }
        if (!schedulerEnabled) {
            log.info("Skipping post sync recurrent jobs because app.cheer.post-sync.scheduler.enabled=false");
            return;
        }

        // 앱 시작 시 Persistent Recurrent Job 등록
        // 5분마다 실행 (Views Sync)
        jobScheduler.scheduleRecurrently("sync-view-counts", Cron.every5minutes(), this::syncViewCounts);

        // 매일 새벽 4시 실행 (Hot Post Prune)
        jobScheduler.scheduleRecurrently("prune-hot-posts", Cron.daily(4, 0), this::pruneHotPosts);
    }

    /**
     * JobRunr에 의해 실행될 백그라운드 작업
     * Job 어노테이션을 통해 대시보드에서 식별 가능
     */
    @Job(name = "Sync Redis View Counts to DB")
    public void syncViewCounts() {
        Set<Long> dirtyPostIds = redisPostService.getDirtyPostIds();
        if (dirtyPostIds.isEmpty()) {
            return;
        }

        log.info("Starting persistent sync job for {} posts", dirtyPostIds.size());

        for (Long postId : dirtyPostIds) {
            try {
                processPostSync(postId);
            } catch (Exception e) {
                log.error("Failed to sync post {}: {}", postId, e.getMessage());
            }
        }
        log.info("Post sync job completed");
    }

    public void processPostSync(Long postId) {
        Long requiredPostId = Objects.requireNonNull(postId);
        long watermark = viewSyncService.getViewSyncWatermark(requiredPostId);
        var batch = redisPostService.claimViewCountSyncBatch(requiredPostId, watermark);
        if (batch.isEmpty()) {
            redisPostService.clearDirtyPostIfNoSyncWork(requiredPostId);
            return;
        }

        RedisPostService.ViewCountSyncBatch claimedBatch = batch.get();
        var post = viewSyncService.applyBatch(
                requiredPostId, claimedBatch.sequence(), claimedBatch.delta());
        post.ifPresent(projection -> cheerService.updateHotScoreForSync(toHotScorePost(projection, 0)));
        redisPostService.acknowledgeViewCountSyncBatch(requiredPostId, claimedBatch.sequence());
    }

    private CheerPost toHotScorePost(CheerPostHotScoreProjection post, int viewDelta) {
        return CheerPost.builder()
                .id(post.getId())
                .views(post.getViews() + viewDelta)
                .likeCount(post.getLikeCount())
                .commentCount(post.getCommentCount())
                .repostCount(post.getRepostCount())
                .createdAt(post.getCreatedAt())
                .build();
    }

    @Job(name = "Prune Hot Post List")
    public void pruneHotPosts() {
        log.info("Pruning HOT post list in Redis...");
        redisPostService.pruneHotList(1000);
    }
}
