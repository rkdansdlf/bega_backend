package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.dto.PasswordResetConfirmDto;
import com.example.auth.dto.PasswordResetRequestDto;
import com.example.auth.entity.PasswordResetToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.PasswordResetTokenRepository;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(PasswordResetService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:password_reset_token_concurrency;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=30000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.open-in-view=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PasswordResetTokenConcurrencyIntegrationTest {

    @Autowired
    private PasswordResetService passwordResetService;

    @Autowired
    private PasswordResetTokenRepository tokenRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @MockitoSpyBean
    private UserRepository userRepositorySpy;

    @MockitoSpyBean
    private PasswordResetTokenRepository tokenRepositorySpy;

    @MockitoBean
    private PasswordEncoder passwordEncoder;

    @MockitoBean
    private RefreshRepository refreshRepository;

    @MockitoBean
    private EmailService emailService;

    @MockitoBean
    private AuthSecurityMonitoringService authSecurityMonitoringService;

    @Test
    void onlyOneConcurrentRequestCanConsumeTheSameResetToken() throws Exception {
        UserEntity user = saveUser("pwreset", "password-reset-", "Password Reset Concurrency Test");

        String rawToken = "synthetic-reset-" + UUID.randomUUID();
        String tokenHash = sha256Hex(rawToken);
        PasswordResetToken token = tokenRepository.saveAndFlush(PasswordResetToken.builder()
                .token(tokenHash)
                .user(user)
                .expiryDate(LocalDateTime.now().plusMinutes(10))
                .used(false)
                .build());

        CountDownLatch firstRequestReachedPasswordUpdate = new CountDownLatch(1);
        CountDownLatch releaseFirstRequest = new CountDownLatch(1);
        CountDownLatch secondRequestReachedPasswordUpdate = new CountDownLatch(1);
        AtomicInteger encodeCalls = new AtomicInteger();
        when(passwordEncoder.encode(anyString())).thenAnswer(invocation -> {
            String rawPassword = invocation.getArgument(0);
            if (encodeCalls.incrementAndGet() == 1) {
                firstRequestReachedPasswordUpdate.countDown();
                // 첫 요청은 (락을 쥔 채) 두 번째 요청이 시도할 시간을 준 뒤에만 풀어준다.
                if (!releaseFirstRequest.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release the first synthetic reset");
                }
                return "encoded-" + rawPassword;
            }
            // 락이 없다면 두 번째 요청도 여기에 도달한다.
            secondRequestReachedPasswordUpdate.countDown();
            return "encoded-" + rawPassword;
        });

        CyclicBarrier startGate = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<ResetAttempt> requestA = workers.submit(() -> {
                awaitStartGate(startGate);
                return attemptReset(rawToken, "FirstPassword1!");
            });
            Future<ResetAttempt> requestB = workers.submit(() -> {
                awaitStartGate(startGate);
                return attemptReset(rawToken, "SecondPassword1!");
            });

            // 둘 중 하나가 락을 잡고 encode 안에서 대기한다.
            assertThat(firstRequestReachedPasswordUpdate.await(10, TimeUnit.SECONDS)).isTrue();
            // 락이 제거되면 다른 요청이 여기까지 도달하므로 이 단언이 실패한다.
            assertThat(secondRequestReachedPasswordUpdate.await(1500, TimeUnit.MILLISECONDS))
                    .as("second request must stay blocked on the row lock while the first one holds it")
                    .isFalse();
            assertThat(encodeCalls.get()).isEqualTo(1);

            releaseFirstRequest.countDown();
            ResetAttempt resultA = requestA.get(10, TimeUnit.SECONDS);
            ResetAttempt resultB = requestB.get(10, TimeUnit.SECONDS);

            assertThat(List.of(resultA.succeeded(), resultB.succeeded()))
                    .containsExactlyInAnyOrder(true, false);

            UserEntity updatedUser = userRepository.findById(user.getId()).orElseThrow();
            assertThat(updatedUser.getTokenVersion()).isEqualTo(1);
            assertThat(updatedUser.getPassword()).isEqualTo(
                    resultA.succeeded() ? "encoded-FirstPassword1!" : "encoded-SecondPassword1!");

            PasswordResetToken consumedToken = tokenRepository.findById(token.getId()).orElseThrow();
            assertThat(consumedToken.isUsed()).isTrue();
            assertThat(consumedToken.getToken()).startsWith("used:");
            assertThat(tokenRepository.findByToken(tokenHash)).isEmpty();
            assertThat(encodeCalls.get()).isEqualTo(1);
            verify(refreshRepository).deleteByEmail(user.getEmail());
        } finally {
            releaseFirstRequest.countDown();
            startGate.reset();
            workers.shutdownNow();
        }
    }

    @Test
    void expiredResetTokenCannotBeConsumed() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("pwre" + suffix)
                .name("Password Reset Expiry Test")
                .email("password-reset-expiry-" + suffix + "@example.test")
                .password("old-encoded-password")
                .role("ROLE_USER")
                .enabled(true)
                .locked(false)
                .tokenVersion(0)
                .build());
        String rawToken = "synthetic-expired-reset-" + UUID.randomUUID();
        PasswordResetToken token = tokenRepository.saveAndFlush(PasswordResetToken.builder()
                .token(sha256Hex(rawToken))
                .user(user)
                .expiryDate(LocalDateTime.now().minusMinutes(1))
                .used(false)
                .build());

        ResetAttempt result = attemptReset(rawToken, "NewPassword1!");

        assertThat(result.succeeded()).isFalse();
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPassword())
                .isEqualTo("old-encoded-password");
        assertThat(tokenRepository.findById(token.getId()).orElseThrow().isUsed()).isFalse();
        verify(passwordEncoder, never()).encode(anyString());
        verify(refreshRepository, never()).deleteByEmail(anyString());
    }

    @Test
    void concurrentRequestsWithNoExistingTokenKeepOnlyTheLatestToken() throws Exception {
        UserEntity user = saveUser("pwri", "password-reset-issue-", "Password Reset Issuance Race Test");

        PasswordResetTokenRepository realTokenRepository =
                new JpaRepositoryFactory(entityManager).getRepository(PasswordResetTokenRepository.class);

        CountDownLatch firstSaveReached = new CountDownLatch(1);
        CountDownLatch secondDeleteReached = new CountDownLatch(1);
        AtomicInteger deleteCalls = new AtomicInteger();
        AtomicInteger saveCalls = new AtomicInteger();
        AtomicBoolean secondEnteredWhileFirstHoldsLock = new AtomicBoolean();
        doAnswer(invocation -> {
            if (deleteCalls.incrementAndGet() >= 2) {
                secondDeleteReached.countDown();
            }
            realTokenRepository.deleteByUserId(invocation.getArgument(0));
            return null;
        }).when(tokenRepositorySpy).deleteByUserId(user.getId());
        doAnswer(invocation -> {
            if (saveCalls.incrementAndGet() == 1) {
                // 락을 쥔 채로 저장 직전에 멈춰서, 다른 요청이 락을 통과해 삭제 단계에 들어오는지 관찰한다.
                firstSaveReached.countDown();
                if (secondDeleteReached.await(1500, TimeUnit.MILLISECONDS)) {
                    secondEnteredWhileFirstHoldsLock.set(true);
                }
            }
            return realTokenRepository.save(invocation.getArgument(0));
        }).when(tokenRepositorySpy).save(any(PasswordResetToken.class));

        CyclicBarrier startGate = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Runnable requestReset = () -> {
                awaitStartGate(startGate);
                passwordResetService.requestPasswordReset(new PasswordResetRequestDto(user.getEmail(), null));
            };
            Future<?> first = workers.submit(requestReset);
            Future<?> second = workers.submit(requestReset);

            assertThat(firstSaveReached.await(10, TimeUnit.SECONDS)).isTrue();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);

            // 락이 제거되면 두 번째 요청이 첫 요청의 트랜잭션 도중 삭제 단계에 진입하므로 실패한다.
            assertThat(secondEnteredWhileFirstHoldsLock.get())
                    .as("second request must not pass the PESSIMISTIC_WRITE lock while the first holds it")
                    .isFalse();
            Integer tokenCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ?", Integer.class, user.getId());
            assertThat(tokenCount).isEqualTo(1);
            verify(userRepositorySpy, times(2)).findByEmailForWrite(user.getEmail());
            assertThat(UserRepository.class.getMethod("findByEmailForWrite", String.class)
                    .getAnnotation(Lock.class).value()).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
            verify(emailService, times(2))
                    .sendPasswordResetEmail(anyString(), anyString(), org.mockito.ArgumentMatchers.isNull());
        } finally {
            startGate.reset();
            workers.shutdownNow();
        }
    }

    @Test
    void rowLockProbeDetectsALockHeldByAnotherTransaction() {
        UserEntity user = saveUser("pwrp", "password-reset-probe-", "Password Reset Lock Probe Test");

        assertThat(isUserRowLocked(user.getEmail())).isFalse();
        Boolean lockedWhileHeld = new TransactionTemplate(transactionManager).execute(status -> {
            userRepository.findByEmailForWrite(user.getEmail()).orElseThrow();
            return isUserRowLocked(user.getEmail());
        });
        assertThat(lockedWhileHeld).isTrue();
        assertThat(isUserRowLocked(user.getEmail())).isFalse();
    }

    @Test
    void passwordResetMailIsSentOnlyAfterTheRowLockIsReleased() {
        UserEntity user = saveUser("pwrl", "password-reset-lock-", "Password Reset Lock Release Test");

        AtomicReference<Boolean> lockHeldAtSend = new AtomicReference<>();
        doAnswer(invocation -> {
            lockHeldAtSend.set(isUserRowLocked(user.getEmail()));
            return null;
        }).when(emailService).sendPasswordResetEmail(anyString(), anyString(), any());

        passwordResetService.requestPasswordReset(new PasswordResetRequestDto(user.getEmail(), "/mypage"));

        verify(emailService, times(1)).sendPasswordResetEmail(eq(user.getEmail()), anyString(), eq("/mypage"));
        assertThat(lockHeldAtSend.get())
                .as("mail must be sent after commit, when the PESSIMISTIC_WRITE row lock is already released")
                .isFalse();
        // 커밋 후에는 토큰이 실제로 저장되어 있어야 한다.
        assertThat(countTokens(user.getId())).isEqualTo(1);
    }

    @Test
    void passwordResetMailIsNotSentAndTokenIsNotKeptWhenTheRequestTransactionRollsBack() {
        UserEntity user = saveUser("pwrb", "password-reset-rollback-", "Password Reset Rollback Test");

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            passwordResetService.requestPasswordReset(new PasswordResetRequestDto(user.getEmail(), null));
            status.setRollbackOnly();
        });

        verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
        assertThat(countTokens(user.getId())).isZero();
    }

    @Test
    void passwordResetMailIsNotSentWhenSavingTheTokenFailsAndTheOldTokenIsKept() {
        UserEntity user = saveUser("pwrf", "password-reset-savefail-", "Password Reset Save Failure Test");
        PasswordResetToken oldToken = tokenRepository.saveAndFlush(PasswordResetToken.builder()
                .token(sha256Hex("old-" + UUID.randomUUID()))
                .user(user)
                .expiryDate(LocalDateTime.now().plusMinutes(10))
                .used(false)
                .build());
        doThrow(new IllegalStateException("synthetic save failure"))
                .when(tokenRepositorySpy).save(any(PasswordResetToken.class));

        assertThatCode(() -> passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto(user.getEmail(), null)))
                .doesNotThrowAnyException();

        verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
        verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
        // deleteByUserId 도 같은 트랜잭션에서 롤백되어 기존 토큰이 그대로 남아 있어야 한다.
        assertThat(tokenRepository.findById(oldToken.getId())).isPresent();
        assertThat(countTokens(user.getId())).isEqualTo(1);
    }

    private UserEntity saveUser(String handlePrefix, String emailPrefix, String name) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle(handlePrefix + suffix)
                .name(name)
                .email(emailPrefix + suffix + "@example.test")
                .password("old-encoded-password")
                .role("ROLE_USER")
                .enabled(true)
                .locked(false)
                .tokenVersion(0)
                .build());
    }

    private int countTokens(Long userId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM password_reset_tokens WHERE user_id = ?", Integer.class, userId);
        return count == null ? 0 : count;
    }

    /** 두 워커가 서비스 호출 직전에 동시에 출발하도록 맞춘다. */
    private void awaitStartGate(CyclicBarrier startGate) {
        try {
            startGate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting at the start gate", exception);
        } catch (Exception exception) {
            throw new IllegalStateException("Start gate failed", exception);
        }
    }

    /**
     * 별도 스레드/커넥션에서 users 행에 SELECT ... FOR UPDATE 를 시도해 행 락이 잡혀 있는지 확인한다.
     * (H2 PostgreSQL 모드에서는 짧은 LOCK_TIMEOUT 이후 lock timeout 예외가 발생한다.)
     * Probes from a separate thread/connection whether the users row is still locked.
     */
    private boolean isUserRowLocked(String email) {
        ExecutorService prober = Executors.newSingleThreadExecutor();
        try {
            return prober.submit(() -> {
                try (Connection connection = dataSource.getConnection()) {
                    connection.setAutoCommit(false);
                    try {
                        try (Statement statement = connection.createStatement()) {
                            statement.execute("SET LOCK_TIMEOUT 300");
                        }
                        try (PreparedStatement select = connection.prepareStatement(
                                "SELECT id FROM users WHERE email = ? FOR UPDATE")) {
                            select.setString(1, email);
                            try (ResultSet resultSet = select.executeQuery()) {
                                assertThat(resultSet.next()).as("probed user row exists").isTrue();
                            }
                            return false;
                        }
                    } catch (SQLException exception) {
                        // 50200 = LOCK_TIMEOUT_1 (HYT00)
                        if (exception.getErrorCode() == 50200 || "HYT00".equals(exception.getSQLState())) {
                            return true;
                        }
                        throw exception;
                    } finally {
                        connection.rollback();
                        try (Statement statement = connection.createStatement()) {
                            statement.execute("SET LOCK_TIMEOUT 30000");
                        }
                    }
                }
            }).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        } catch (Exception exception) {
            throw new IllegalStateException("Row lock probe failed", exception);
        } finally {
            prober.shutdownNow();
        }
    }

    private ResetAttempt attemptReset(String rawToken, String newPassword) {
        try {
            passwordResetService.confirmPasswordReset(
                    new PasswordResetConfirmDto(rawToken, newPassword, newPassword));
            return new ResetAttempt(true);
        } catch (IllegalArgumentException expected) {
            return new ResetAttempt(false);
        }
    }

    private String sha256Hex(String token) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record ResetAttempt(boolean succeeded) {
    }
}
