package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.example.auth.entity.RefreshToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.AuthSessionMetadataResolver.SessionMetadata;
import com.example.auth.util.JWTUtil;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DataJpaTest
@Import(AuthSessionService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AuthSessionSameContextConcurrencyIntegrationTest {

    @Autowired
    private AuthSessionService authSessionService;

    @MockitoSpyBean
    private RefreshRepository refreshRepository;

    @MockitoSpyBean
    private UserRepository userRepository;

    @Autowired
    private EntityManager entityManager;

    @MockitoBean
    private JWTUtil jwtUtil;

    @MockitoBean
    private AuthSessionMetadataResolver metadataResolver;

    @MockitoBean
    private RefreshTokenReuseDetector refreshTokenReuseDetector;

    @MockitoBean
    private RefreshTokenDigestService refreshTokenDigestService;

    @Test
    void concurrentNewLoginsForSameContextLeaveOnlyOneRefreshSession() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String email = "same-context-" + suffix + "@example.test";
        UserEntity user = userRepository.saveAndFlush(UserEntity.builder()
                .uniqueId(UUID.randomUUID())
                .handle("@" + suffix)
                .name("Concurrent Session Test")
                .email(email)
                .password("encoded-test-password")
                .role("ROLE_USER")
                .provider("LOCAL")
                .enabled(true)
                .locked(false)
                .tokenVersion(0)
                .build());
        SessionMetadata metadata = new SessionMetadata(
                "desktop", "Windows PC", "Chrome", "Windows", "192.0.2.10", LocalDateTime.now());
        when(metadataResolver.resolve(any(HttpServletRequest.class))).thenReturn(metadata);

        AtomicInteger tokenSequence = new AtomicInteger();
        when(jwtUtil.createRefreshToken(anyString(), anyString(), anyLong(), anyInt(), anyString()))
                .thenAnswer(invocation -> "synthetic-refresh-" + tokenSequence.incrementAndGet());
        when(jwtUtil.getRefreshTokenExpirationTime()).thenReturn(60_000L);
        when(refreshTokenDigestService.digest(anyString()))
                .thenAnswer(invocation -> sha256Hex(invocation.getArgument(0)));

        RefreshRepository realRefreshRepository =
                new JpaRepositoryFactory(entityManager).getRepository(RefreshRepository.class);
        CountDownLatch firstSaveReached = new CountDownLatch(1);
        CountDownLatch secondLookupReached = new CountDownLatch(1);
        AtomicInteger lookupCalls = new AtomicInteger();
        AtomicInteger saveCalls = new AtomicInteger();
        AtomicBoolean secondEnteredWhileFirstHoldsLock = new AtomicBoolean();
        doAnswer(invocation -> {
            if (lookupCalls.incrementAndGet() >= 2) {
                secondLookupReached.countDown();
            }
            return realRefreshRepository.findActiveByEmailAndSessionContextOrderByLastSeenDesc(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2),
                    invocation.getArgument(3),
                    invocation.getArgument(4),
                    invocation.getArgument(5),
                    invocation.getArgument(6));
        }).when(refreshRepository).findActiveByEmailAndSessionContextOrderByLastSeenDesc(
                eq(email), anyString(), anyString(), anyString(), anyString(), anyString(), any(LocalDateTime.class));

        doAnswer(invocation -> {
            RefreshToken saved = realRefreshRepository.save(invocation.getArgument(0));
            if (saveCalls.incrementAndGet() == 1) {
                firstSaveReached.countDown();
                if (secondLookupReached.await(500, TimeUnit.MILLISECONDS)) {
                    secondEnteredWhileFirstHoldsLock.set(true);
                }
            }
            return saved;
        }).when(refreshRepository).save(any(RefreshToken.class));

        MockHttpServletRequest request = new MockHttpServletRequest();
        CyclicBarrier startGate = new CyclicBarrier(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<AuthSessionService.IssuedRefreshSession> issue = () -> {
                startGate.await(10, TimeUnit.SECONDS);
                return authSessionService.issueRefreshSession(email, "ROLE_USER", user.getId(), 0, request);
            };
            Future<AuthSessionService.IssuedRefreshSession> first = workers.submit(issue);
            Future<AuthSessionService.IssuedRefreshSession> second = workers.submit(issue);

            assertThat(firstSaveReached.await(10, TimeUnit.SECONDS)).isTrue();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);

            assertThat(secondEnteredWhileFirstHoldsLock.get())
                    .as("second login must wait for the first login's user row lock before reading sessions")
                    .isFalse();
            verify(userRepository, times(2)).findByIdForWrite(user.getId());
            assertThat(UserRepository.class.getMethod("findByIdForWrite", Long.class)
                    .getAnnotation(Lock.class).value()).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
            List<RefreshToken> activeSessions = refreshRepository.findActiveByEmailOrderByIdDesc(
                    email, LocalDateTime.now());
            assertThat(activeSessions).hasSize(1);
        } finally {
            startGate.reset();
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static String sha256Hex(String value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
