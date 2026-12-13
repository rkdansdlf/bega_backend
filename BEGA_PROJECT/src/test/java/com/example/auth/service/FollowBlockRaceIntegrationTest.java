package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserBlockRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.config.CurrentUser;
import com.example.notification.service.NotificationService;
import com.example.profile.storage.service.ProfileImageService;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:bega_follow_block_race;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=10000",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "spring.jpa.open-in-view=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({FollowService.class, BlockService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FollowBlockRaceIntegrationTest {

    private static final long LATCH_TIMEOUT_SECONDS = 10;

    @Autowired
    private FollowService followService;

    @MockitoSpyBean
    private FollowService followServiceSpy;

    @Autowired
    private BlockService blockService;

    @MockitoSpyBean
    private UserBlockRepository userBlockRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private CurrentUser currentUser;

    @MockitoBean
    private NotificationService notificationService;

    @MockitoBean
    private ProfileImageService profileImageService;

    @Test
    void concurrentBlockAndFollowCannotLeaveBothRelationshipsCommitted() throws Exception {
        Long[] userIds = new TransactionTemplate(transactionManager).execute(status -> {
            String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            UserEntity blocker = userRepository.saveAndFlush(UserEntity.builder()
                    .uniqueId(UUID.randomUUID())
                    .email("blocker-" + suffix + "@test.invalid")
                    .name("Blocker")
                    .handle("@b" + suffix)
                    .role("ROLE_USER")
                    .build());
            UserEntity target = userRepository.saveAndFlush(UserEntity.builder()
                    .uniqueId(UUID.randomUUID())
                    .email("target-" + suffix + "@test.invalid")
                    .name("Target")
                    .handle("@t" + suffix)
                    .role("ROLE_USER")
                    .build());
            return new Long[] { blocker.getId(), target.getId() };
        });
        assertThat(userIds).isNotNull();
        Long blockerId = userIds[0];
        Long targetId = userIds[1];
        UserEntity currentUserEntity = userRepository.findById(blockerId).orElseThrow();
        when(currentUser.get()).thenReturn(currentUserEntity);
        when(currentUser.getOrNull()).thenReturn(currentUserEntity);

        CountDownLatch followPassedBlockCheck = new CountDownLatch(1);
        CountDownLatch allowFollowToContinue = new CountDownLatch(1);
        CountDownLatch blockFinishedRemovingExistingFollows = new CountDownLatch(1);
        CountDownLatch allowBlockToCommit = new CountDownLatch(1);
        CountDownLatch blockCallStarted = new CountDownLatch(1);
        AtomicReference<Thread> followThread = new AtomicReference<>();
        AtomicReference<Thread> blockThread = new AtomicReference<>();

        doAnswer(invocation -> {
            if (Thread.currentThread() == followThread.get()) {
                followPassedBlockCheck.countDown();
                await(allowFollowToContinue);
            }
            return false;
        }).when(userBlockRepository).existsBidirectionalBlock(blockerId, targetId);

        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (Thread.currentThread() == blockThread.get()) {
                blockFinishedRemovingExistingFollows.countDown();
                await(allowBlockToCommit);
            }
            return result;
        }).when(followServiceSpy).removeBidirectionalFollow(blockerId, targetId);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> follow = null;
        Future<?> block = null;
        try {
            follow = executor.submit(() -> {
                followThread.set(Thread.currentThread());
                followService.toggleFollow(targetId);
            });
            assertThat(followPassedBlockCheck.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

            block = executor.submit(() -> {
                blockThread.set(Thread.currentThread());
                blockCallStarted.countDown();
                blockService.toggleBlock(targetId);
            });
            assertThat(blockCallStarted.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();

            // With no shared lock, the block transaction can delete the currently absent relation
            // while the follow transaction is paused after its block check.
            boolean blockPassedFollowCleanupBeforeResume =
                    blockFinishedRemovingExistingFollows.await(2, TimeUnit.SECONDS);

            allowFollowToContinue.countDown();
            follow.get(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            if (!blockPassedFollowCleanupBeforeResume) {
                assertThat(blockFinishedRemovingExistingFollows.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            }
            allowBlockToCommit.countDown();
            block.get(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            allowFollowToContinue.countDown();
            allowBlockToCommit.countDown();
            executor.shutdownNow();
        }

        assertThat(blockService.isBlocked(blockerId, targetId)).isTrue();
        assertThat(followService.isFollowing(blockerId, targetId)).isFalse();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(LATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for coordinated block/follow race");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while coordinating block/follow race", exception);
        }
    }
}
