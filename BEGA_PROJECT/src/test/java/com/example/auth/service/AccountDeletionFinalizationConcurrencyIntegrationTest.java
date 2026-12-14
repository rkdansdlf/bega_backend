package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.example.admin.repository.AuditLogRepository;
import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Entity.SeatViewPhoto;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.auth.entity.AccountDeletionToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.AccountDeletionTokenRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostLike;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.repo.CheerPostLikeRepo;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.common.exception.BadRequestBusinessException;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.TeamRepository;
import com.example.leaderboard.entity.ScoreEvent;
import com.example.leaderboard.repository.ScoreEventRepository;
import com.example.mate.service.PartyService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@Import({AccountDeletionService.class, AccountDeletionFinalizationService.class, ModerationHoldAlertService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccountDeletionFinalizationConcurrencyIntegrationTest {

    /** Lock-wait detection differs per engine: H2 exposes SESSIONS, PostgreSQL exposes pg_blocking_pids. */
    private boolean isPostgres() {
        return Boolean.TRUE.equals(jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c ->
                "PostgreSQL".equals(c.getMetaData().getDatabaseProductName())));
    }

    private String sessionIdSql() {
        return isPostgres() ? "SELECT pg_backend_pid()" : "SELECT SESSION_ID()";
    }

    private boolean isBlockedBy(long waiterSession, long ownerSession) {
        if (isPostgres()) {
            return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                    "SELECT CAST(? AS integer) = ANY(pg_blocking_pids(CAST(? AS integer)))",
                    Boolean.class, ownerSession, waiterSession));
        }
        Long blocker = jdbcTemplate.query("SELECT BLOCKER_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ?",
                rows -> rows.next() && rows.getObject(1) != null ? ((Number) rows.getObject(1)).longValue() : null,
                waiterSession);
        return blocker != null && blocker == ownerSession;
    }

    @Autowired
    private AccountDeletionService accountDeletionService;

    @Autowired
    private AccountDeletionFinalizationService accountDeletionFinalizationService;

    @Autowired
    private UserRepository userRepository;

    @MockitoSpyBean
    private AccountDeletionTokenRepository accountDeletionTokenRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CheerPostLikeRepo likeRepository;

    @Autowired
    private CheerPostRepo cheerPostRepository;

    @Autowired
    private TeamRepository teamRepository;

    @Autowired
    private GameRepository gameRepository;

    @Autowired
    private BegaDiaryRepository diaryRepository;

    @Autowired
    private SeatViewPhotoRepository seatViewPhotoRepository;

    @Autowired
    private ScoreEventRepository scoreEventRepository;

    @MockitoBean
    private ModerationHoldAlertService moderationHoldAlerts;

    @MockitoBean
    private PartyService partyService;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private EmailService emailService;

    @MockitoBean
    private AccountSecurityService accountSecurityService;

    @MockitoBean
    private AccountDeletionContentService contentService;

    @MockitoBean
    private AccountDeletionReviewService reviewService;

    @MockitoBean
    private AccountDeletionFinancialService financialService;

    @MockitoBean
    private AccountDeletionIdentityService identityService;

    @Test
    void deletionSchedulingWaitsForEvidenceClaimAndRejectsAfterCommit() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder().uniqueId(UUID.randomUUID())
                .handle("@ev" + suffix).name("Synthetic").email(suffix + "@example.test")
                .role("ROLE_USER").enabled(true).provider("LOCAL").password("encoded").build());
        org.mockito.Mockito.when(passwordEncoder.matches("password", "encoded")).thenReturn(true);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var ownerSession = new java.util.concurrent.atomic.AtomicLong();
        var scheduleSession = new java.util.concurrent.atomic.AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var claim = workers.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                ownerSession.set(jdbcTemplate.queryForObject(sessionIdSql(), Long.class));
                userRepository.findByIdForWrite(user.getId()).orElseThrow();
                LocalDateTime now = LocalDateTime.now();
                jdbcTemplate.update("INSERT INTO report_evidence_media_retention (post_image_id, post_id, owner_user_id, storage_path, status, delete_started_at, attempt_count, created_at, updated_at, version) VALUES (?, ?, ?, ?, 'DELETE_PENDING', ?, 0, ?, ?, 0)",
                        Long.MAX_VALUE - user.getId(), Long.MAX_VALUE - user.getId(), user.getId(),
                        "synthetic/" + UUID.randomUUID(), now, now, now);
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            var scheduling = workers.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                scheduleSession.set(jdbcTemplate.queryForObject(sessionIdSql(), Long.class));
                started.countDown();
                return accountDeletionService.scheduleAccountDeletion(user.getId(), "password");
            }));
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean blocked;
            do {
                blocked = isBlockedBy(scheduleSession.get(), ownerSession.get());
                if (!blocked) Thread.sleep(10);
            } while (!blocked && System.nanoTime() < deadline);
            assertThat(blocked).isTrue();
            release.countDown();
            claim.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> scheduling.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(com.example.common.exception.ConflictBusinessException.class);
            assertThat(userRepository.findById(user.getId()).orElseThrow().isEnabled()).isTrue();
            verify(emailService, org.mockito.Mockito.never()).sendAccountDeletionRecoveryEmail(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void hashedAndLegacyRecoveryTokensReturnIdempotentSuccessForFifteenMinutes() throws Exception {
        for (boolean hashed : new boolean[] {true, false}) {
            LocalDateTime expiry = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MICROS);
            UserEntity user = savePendingUser(expiry);
            String raw = UUID.randomUUID().toString();
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            String stored = hashed ? digest : raw;
            accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                    .token(stored).user(user).expiryDate(expiry).build());

            if (hashed) {
                assertThatThrownBy(() -> accountDeletionService.recoverAccount(stored))
                        .isInstanceOf(BadRequestBusinessException.class);
            }
            accountDeletionService.recoverAccount(raw);
            assertThat(userRepository.findById(user.getId()).orElseThrow().isEnabled()).isTrue();
            AccountDeletionToken receipt = accountDeletionTokenRepository.findByToken(digest).orElseThrow();
            assertThat(receipt.isUsed()).isTrue();
            assertThat(accountDeletionTokenRepository.findByToken(raw)).isEmpty();
            assertThat(receipt.getExpiryDate()).isAfter(LocalDateTime.now())
                    .isBefore(LocalDateTime.now().plusMinutes(16));

            int tokenVersionAfterRecovery = userRepository.findById(user.getId()).orElseThrow().getTokenVersion();
            var recoveryInfo = accountDeletionService.getRecoveryInfo(raw);
            assertThat(recoveryInfo.isAlreadyRecovered()).isTrue();
            assertThat(recoveryInfo.getScheduledFor()).isNull();

            accountDeletionService.recoverAccount(raw);
            assertThat(userRepository.findById(user.getId()).orElseThrow().getTokenVersion())
                    .isEqualTo(tokenVersionAfterRecovery);
            assertThat(accountDeletionTokenRepository.findByToken(digest)).get().extracting(AccountDeletionToken::isUsed)
                    .isEqualTo(true);
        }
    }

    @Test
    void expiredRecoveryReceiptsAreCleanedWithoutDeletingActiveOrUnusedTokens() {
        UserEntity user = savePendingUser(LocalDateTime.now().plusDays(1));
        LocalDateTime cutoff = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        AccountDeletionToken expiredReceipt = AccountDeletionToken.builder()
                .token(UUID.randomUUID().toString()).user(user).expiryDate(cutoff.minusMinutes(1)).used(true).build();
        AccountDeletionToken activeReceipt = AccountDeletionToken.builder()
                .token(UUID.randomUUID().toString()).user(user).expiryDate(cutoff.plusMinutes(10)).used(true).build();
        AccountDeletionToken unusedToken = AccountDeletionToken.builder()
                .token(UUID.randomUUID().toString()).user(user).expiryDate(cutoff.minusMinutes(1)).used(false).build();
        accountDeletionTokenRepository.saveAllAndFlush(java.util.List.of(expiredReceipt, activeReceipt, unusedToken));

        assertThat(accountDeletionService.cleanupExpiredRecoveryReceipts(cutoff)).isEqualTo(1);
        assertThat(accountDeletionTokenRepository.findByToken(expiredReceipt.getToken())).isEmpty();
        assertThat(accountDeletionTokenRepository.findByToken(activeReceipt.getToken())).isPresent();
        assertThat(accountDeletionTokenRepository.findByToken(unusedToken.getToken())).isPresent();
    }

    @Test
    void expiredRecoveryTokenDoesNotRestoreAccountWhenReceiptClaimFails() {
        UserEntity user = savePendingUser(LocalDateTime.now().plusDays(1));
        String raw = UUID.randomUUID().toString();
        LocalDateTime expiredAt = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS);
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(raw).user(user).expiryDate(expiredAt).build());

        assertThatThrownBy(() -> accountDeletionService.recoverAccount(raw))
                .isInstanceOf(BadRequestBusinessException.class);

        UserEntity unchanged = userRepository.findById(user.getId()).orElseThrow();
        assertThat(unchanged.isPendingDeletion()).isTrue();
        assertThat(unchanged.isEnabled()).isFalse();
        assertThat(unchanged.getTokenVersion()).isEqualTo(1);
        assertThat(accountDeletionTokenRepository.findByToken(raw)).get()
                .extracting(AccountDeletionToken::isUsed).isEqualTo(false);
    }

    @Test
    void recoveryInfoSurvivesCommittedHashBackfillBetweenQueries() throws Exception {
        LocalDateTime expiry = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity user = savePendingUser(expiry);
        String raw = UUID.randomUUID().toString();
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(raw).user(user).expiryDate(expiry).build());
        doAnswer(invocation -> {
            TransactionTemplate independent = new TransactionTemplate(transactionManager);
            independent.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(status -> assertThat(jdbcTemplate.update(
                    "update account_deletion_tokens set token = ? where token = ?", digest, raw)).isEqualTo(1));
            return java.util.Optional.empty();
        }).when(accountDeletionTokenRepository).findByToken(raw);

        assertThat(accountDeletionService.getRecoveryInfo(raw).getScheduledFor()).isNotNull();
        assertThat(accountDeletionTokenRepository.findByToken(digest)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoverySurvivesCommittedHashBackfillAtEitherLookup(boolean beforeUserLookup) throws Exception {
        LocalDateTime expiry = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity user = savePendingUser(expiry);
        String raw = UUID.randomUUID().toString();
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(raw).user(user).expiryDate(expiry).build());
        java.util.concurrent.atomic.AtomicBoolean backfilled = new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.stubbing.Answer<java.util.Optional<?>> backfill = invocation -> {
            if (!backfilled.compareAndSet(false, true)) {
                return java.util.Optional.empty();
            }
            TransactionTemplate independent = new TransactionTemplate(transactionManager);
            independent.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(status -> assertThat(jdbcTemplate.update(
                    "update account_deletion_tokens set token = ? where token = ?", digest, raw)).isEqualTo(1));
            return java.util.Optional.empty();
        };
        if (beforeUserLookup) {
            doAnswer(backfill).when(accountDeletionTokenRepository).findUserIdByToken(raw);
        } else {
            doAnswer(backfill).when(accountDeletionTokenRepository).findByTokenAndUser_Id(raw, user.getId());
        }

        accountDeletionService.recoverAccount(raw);

        assertThat(backfilled.get()).isTrue();
        assertThat(userRepository.findById(user.getId()).orElseThrow().isEnabled()).isTrue();
        assertThat(accountDeletionTokenRepository.findByToken(digest)).get().extracting(AccountDeletionToken::isUsed)
                .isEqualTo(true);
        accountDeletionService.recoverAccount(raw);
    }

    @Test
    void lockedAccountRecoveryRefusalKeepsTokenUsableAndAccountPending() {
        LocalDateTime expiry = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity user = saveLockedPendingUser(expiry);
        String raw = UUID.randomUUID().toString();
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(raw).user(user).expiryDate(expiry).build());

        assertThatThrownBy(() -> accountDeletionService.recoverAccount(raw))
                .isInstanceOf(BadRequestBusinessException.class)
                .hasMessageContaining("잠긴 계정");

        UserEntity reloaded = userRepository.findById(user.getId()).orElseThrow();
        assertThat(reloaded.isEnabled()).isFalse();
        assertThat(reloaded.isPendingDeletion()).isTrue();
        assertThat(accountDeletionTokenRepository.findByToken(raw)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentRecoveriesConsumeTokenOnlyOnce(boolean hashed) throws Exception {
        LocalDateTime expiry = LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity user = savePendingUser(expiry);
        String raw = UUID.randomUUID().toString();
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String stored = hashed ? digest : raw;
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(stored).user(user).expiryDate(expiry).build());
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch bothResolvedUser = new CountDownLatch(2);
        java.util.concurrent.ConcurrentLinkedQueue<BadRequestBusinessException> failures =
                new java.util.concurrent.ConcurrentLinkedQueue<>();
        doAnswer(invocation -> {
            java.util.List<Long> ids = jdbcTemplate.query(
                    "select user_id from account_deletion_tokens where token = ?",
                    (row, index) -> row.getLong(1), stored);
            assertThat(ids).containsExactly(user.getId());
            bothResolvedUser.countDown();
            if (!bothResolvedUser.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for both recovery lookups");
            }
            return ids.stream().findFirst();
        }).when(accountDeletionTokenRepository).findUserIdByToken(stored);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                start.await();
                try {
                    accountDeletionService.recoverAccount(raw);
                    return true;
                } catch (BadRequestBusinessException expected) {
                    failures.add(expected);
                    return false;
                }
            };
            Future<Boolean> first = workers.submit(attempt);
            Future<Boolean> second = workers.submit(attempt);
            start.countDown();
            java.util.List<Boolean> results = java.util.List.of(
                    first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results)
                    .withFailMessage("Recovery retries should both succeed; failures=%s", failures)
                    .containsExactlyInAnyOrder(true, true);
            assertThat(bothResolvedUser.getCount()).isZero();
            assertThat(accountDeletionTokenRepository.findByToken(digest)).get().extracting(AccountDeletionToken::isUsed)
                    .isEqualTo(true);
            assertThat(userRepository.findById(user.getId()).orElseThrow().getTokenVersion()).isEqualTo(2);
        } finally {
            workers.shutdownNow();
        }
    }

    @MockitoBean
    private AuditLogRepository auditLogRepository;

    @Test
    void finalizerFailureRollsBackOnlyThatUserAndContinuesBatch() {
        // DB timestamps are microsecond precision; Linux clocks are nanosecond. Compare at the stored precision.
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity failedUser = savePendingUser(dueAt);
        UserEntity successfulUser = savePendingUser(dueAt);
        String failedToken = saveRecoveryToken(failedUser, dueAt);
        String successfulToken = saveRecoveryToken(successfulUser, dueAt);
        doThrow(new IllegalStateException("synthetic user-scoped failure"))
                .when(partyService).handleUserDeletion(failedUser.getId());

        accountDeletionService.finalizeDueDeletions();

        UserEntity failedAfter = userRepository.findById(failedUser.getId()).orElseThrow();
        UserEntity successfulAfter = userRepository.findById(successfulUser.getId()).orElseThrow();
        assertThat(failedAfter.getDeletionScheduledFor()).isEqualTo(dueAt);
        assertThat(successfulAfter.getDeletionScheduledFor()).isNull();
        assertThat(accountDeletionTokenRepository.findByTokenAndUser_Id(failedToken, failedUser.getId())).isPresent();
        assertThat(accountDeletionTokenRepository.findByTokenAndUser_Id(successfulToken, successfulUser.getId())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryCannotReviveAnAccountAfterFinalizerWinsTheUserLock(boolean hashed) throws Exception {
        // DB timestamps are microsecond precision; Linux clocks are nanosecond. Compare at the stored precision.
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity user = savePendingUser(dueAt);
        String recoveryToken = UUID.randomUUID().toString();
        String storedToken = hashed ? java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(recoveryToken.getBytes(java.nio.charset.StandardCharsets.UTF_8))) : recoveryToken;
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(storedToken).user(user).expiryDate(dueAt).build());
        CountDownLatch finalizerHoldingUserLock = new CountDownLatch(1);
        CountDownLatch releaseFinalizer = new CountDownLatch(1);
        CountDownLatch recoveryResolvedUser = new CountDownLatch(1);
        doAnswer(invocation -> {
            finalizerHoldingUserLock.countDown();
            if (!releaseFinalizer.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to release synthetic finalizer");
            }
            return null;
        }).when(partyService).handleUserDeletion(user.getId());

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> finalization = workers.submit(() -> accountDeletionFinalizationService
                    .finalizeIfDue(user.getId(), LocalDateTime.now()));
            assertThat(finalizerHoldingUserLock.await(5, TimeUnit.SECONDS)).isTrue();

            doAnswer(invocation -> {
                java.util.List<Long> ids = jdbcTemplate.query(
                        "select user_id from account_deletion_tokens where token = ?",
                        (row, index) -> row.getLong(1), storedToken);
                assertThat(ids).containsExactly(user.getId());
                recoveryResolvedUser.countDown();
                return ids.stream().findFirst();
            }).when(accountDeletionTokenRepository).findUserIdByToken(storedToken);

            Future<String> recovery = workers.submit(() -> {
                try {
                    accountDeletionService.recoverAccount(recoveryToken);
                    return "recovered";
                } catch (BadRequestBusinessException expected) {
                    return expected.getMessage();
                }
            });

            assertThat(recoveryResolvedUser.await(5, TimeUnit.SECONDS)).isTrue();
            releaseFinalizer.countDown();
            assertThat(finalization.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(recovery.get(5, TimeUnit.SECONDS)).contains("유효하지 않은 복구 링크");
        } finally {
            releaseFinalizer.countDown();
            workers.shutdownNow();
        }

        UserEntity finalizedUser = userRepository.findById(user.getId()).orElseThrow();
        assertThat(finalizedUser.isPendingDeletion()).isTrue();
        assertThat(finalizedUser.isEnabled()).isFalse();
        assertThat(finalizedUser.getDeletionScheduledFor()).isNull();
        assertThat(accountDeletionTokenRepository.findByTokenAndUser_Id(storedToken, user.getId())).isEmpty();
    }

    @Test
    void failedAdminFinalizationKeepsDueMarkerAndScheduledRetryReplaysLikeCleanup() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity adminDeletedUser = saveAdminPendingUser(dueAt);
        String recoveryToken = saveRecoveryToken(adminDeletedUser, dueAt);
        // Uppercase: PostgreSQL normalizes cheer_post.team_id to upper case, so a lowercase id would not match the FK.
        String teamId = "SYNTH" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        TeamEntity team = teamRepository.saveAndFlush(TeamEntity.builder()
                .teamId(teamId)
                .teamName("Synthetic team")
                .teamShortName("SYN")
                .city("Synthetic")
                .build());
        CheerPost post = cheerPostRepository.saveAndFlush(CheerPost.builder()
                .team(team)
                .author(adminDeletedUser)
                .content("synthetic account deletion retry post")
                .postType(PostType.NORMAL)
                .likeCount(1)
                .build());
        CheerPostLike like = new CheerPostLike();
        like.setId(new CheerPostLike.Id(post.getId(), adminDeletedUser.getId()));
        like.setPost(post);
        like.setUser(adminDeletedUser);
        likeRepository.saveAndFlush(like);
        doThrow(new IllegalStateException("synthetic content finalization failure"))
                .doReturn(AccountDeletionContentService.Result.COMPLETED)
                .when(contentService).anonymize(adminDeletedUser.getId());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> accountDeletionFinalizationService
                .finalizeIfDue(adminDeletedUser.getId(), LocalDateTime.now()))
                .isInstanceOf(IllegalStateException.class);

        UserEntity afterFailure = userRepository.findById(adminDeletedUser.getId()).orElseThrow();
        assertThat(afterFailure.isEnabled()).isFalse();
        assertThat(afterFailure.isPendingDeletion()).isTrue();
        assertThat(afterFailure.getDeletionRequestedAt()).isNull();
        assertThat(afterFailure.getDeletionScheduledFor()).isEqualTo(dueAt);
        assertThat(accountDeletionTokenRepository.findByTokenAndUser_Id(
                recoveryToken, adminDeletedUser.getId())).isPresent();
        assertThat(likeRepository.countByPostId(post.getId())).isEqualTo(1L);
        assertThat(cheerPostRepository.findLikeCountById(post.getId())).isEqualTo(1);

        assertThat(accountDeletionFinalizationService.finalizeIfDue(
                adminDeletedUser.getId(), LocalDateTime.now())).isTrue();

        UserEntity afterRetry = userRepository.findById(adminDeletedUser.getId()).orElseThrow();
        assertThat(afterRetry.getDeletionScheduledFor()).isNull();
        assertThat(accountDeletionTokenRepository.findByTokenAndUser_Id(
                recoveryToken, adminDeletedUser.getId())).isEmpty();
        assertThat(likeRepository.countByPostId(post.getId())).isZero();
        assertThat(cheerPostRepository.findLikeCountById(post.getId())).isZero();
        verify(contentService, times(2)).anonymize(adminDeletedUser.getId());
    }

    @Test
    void adminFinalizationRetainsApprovedDiarySeatViewAndScoreHistory() {
        LocalDateTime dueAt = LocalDateTime.now().minusMinutes(1).truncatedTo(ChronoUnit.MICROS);
        UserEntity adminDeletedUser = saveAdminPendingUser(dueAt);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        LocalDate syntheticDate = LocalDate.of(2099, 1, 1);
        String syntheticMemo = "synthetic retention regression";
        String syntheticPhotoPath = "synthetic/retention/seat-view.jpg";
        String syntheticScoreDescription = "synthetic retention regression";
        GameEntity syntheticGame = gameRepository.saveAndFlush(GameEntity.builder()
                .gameId("TEST-" + suffix)
                .gameDate(syntheticDate)
                .stadium("SYNTHETIC")
                .homeTeam("TEST-HOME")
                .awayTeam("TEST-AWAY")
                .isDummy(true)
                .build());
        BegaDiary diary = diaryRepository.saveAndFlush(BegaDiary.builder()
                .diaryDate(syntheticDate)
                .game(syntheticGame)
                .memo(syntheticMemo)
                .mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.SCHEDULED)
                .user(adminDeletedUser)
                .team("TEST-HOME")
                .stadium("SYNTHETIC")
                .build());
        SeatViewPhoto seatViewPhoto = seatViewPhotoRepository.saveAndFlush(SeatViewPhoto.builder()
                .diary(diary)
                .userId(adminDeletedUser.getId())
                .storagePath(syntheticPhotoPath)
                .sourceType(SeatViewPhoto.SourceType.DIARY_UPLOAD)
                .userSelected(false)
                .rewardGranted(false)
                .build());
        ScoreEvent scoreEvent = scoreEventRepository.saveAndFlush(ScoreEvent.builder()
                .userId(adminDeletedUser.getId())
                .eventType(ScoreEvent.EventType.POWER_UP_MULTIPLIER)
                .baseScore(0)
                .finalScore(0)
                .description(syntheticScoreDescription)
                .build());

        assertThat(accountDeletionFinalizationService.finalizeIfDue(
                adminDeletedUser.getId(), LocalDateTime.now())).isTrue();

        BegaDiary retainedDiary = diaryRepository.findById(diary.getId()).orElseThrow();
        assertThat(retainedDiary.getDiaryDate()).isEqualTo(syntheticDate);
        assertThat(retainedDiary.getMemo()).isEqualTo(syntheticMemo);
        assertThat(retainedDiary.getUser().getId()).isEqualTo(adminDeletedUser.getId());

        SeatViewPhoto retainedPhoto = seatViewPhotoRepository.findById(seatViewPhoto.getId()).orElseThrow();
        assertThat(retainedPhoto.getStoragePath()).isEqualTo(syntheticPhotoPath);
        assertThat(retainedPhoto.getUserId()).isEqualTo(adminDeletedUser.getId());
        assertThat(retainedPhoto.getDiary().getId()).isEqualTo(diary.getId());

        ScoreEvent retainedScoreEvent = scoreEventRepository.findById(scoreEvent.getId()).orElseThrow();
        assertThat(retainedScoreEvent.getUserId()).isEqualTo(adminDeletedUser.getId());
        assertThat(retainedScoreEvent.getEventType()).isEqualTo(ScoreEvent.EventType.POWER_UP_MULTIPLIER);
        assertThat(retainedScoreEvent.getFinalScore()).isZero();
        assertThat(retainedScoreEvent.getDescription()).isEqualTo(syntheticScoreDescription);
    }

    private UserEntity savePendingUser(LocalDateTime scheduledFor) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@del" + suffix)
                .name("Deletion test")
                .email("deletion-" + suffix + "@example.test")
                .role("ROLE_USER")
                .enabled(false)
                .pendingDeletion(true)
                .deletionRequestedAt(scheduledFor.minusDays(7))
                .deletionScheduledFor(scheduledFor)
                .tokenVersion(1)
                .build());
    }

    private UserEntity saveLockedPendingUser(LocalDateTime scheduledFor) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@lock" + suffix)
                .name("Locked deletion test")
                .email("locked-deletion-" + suffix + "@example.test")
                .role("ROLE_USER")
                .enabled(false)
                .pendingDeletion(true)
                .deletionRequestedAt(scheduledFor.minusDays(7))
                .deletionScheduledFor(scheduledFor)
                .locked(true)
                .lockExpiresAt(null)
                .tokenVersion(1)
                .build());
    }

    private UserEntity saveAdminPendingUser(LocalDateTime scheduledFor) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@ad" + suffix)
                .name("Synthetic admin-delete target")
                .email("admin-deletion-" + suffix + "@example.test")
                .role("ROLE_USER")
                .enabled(false)
                .pendingDeletion(true)
                .deletionRequestedAt(null)
                .deletionScheduledFor(scheduledFor)
                .tokenVersion(1)
                .build());
    }

    private String saveRecoveryToken(UserEntity user, LocalDateTime expiryDate) {
        String token = UUID.randomUUID().toString();
        accountDeletionTokenRepository.saveAndFlush(AccountDeletionToken.builder()
                .token(token)
                .user(user)
                .expiryDate(expiryDate)
                .used(false)
                .build());
        return token;
    }
}
