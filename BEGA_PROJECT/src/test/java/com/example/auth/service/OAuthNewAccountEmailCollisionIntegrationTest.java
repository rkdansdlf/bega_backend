package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.example.auth.entity.UserEntity;
import com.example.auth.entity.UserProvider;
import com.example.auth.repository.UserProviderRepository;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.BadRequestBusinessException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

@DataJpaTest
@Import(OAuthNewAccountService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OAuthNewAccountEmailCollisionIntegrationTest {

    @Autowired
    private OAuthNewAccountService newAccountService;

    @MockitoSpyBean
    private UserRepository userRepository;

    @Autowired
    private UserProviderRepository userProviderRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    private String email;

    @Test
    void concurrentDifferentProvidersForOneEmailReturnManualLinkRequired() throws Exception {
        String suffix = UUID.randomUUID().toString();
        email = "oauth-email-race-" + suffix + "@example.test";
        String googleProviderId = "google-" + suffix;
        String kakaoProviderId = "kakao-" + suffix;
        CountDownLatch bothEmailLookupsCompleted = new CountDownLatch(2);
        AtomicInteger lookupCount = new AtomicInteger();

        doAnswer(invocation -> {
            String requestedEmail = invocation.getArgument(0);
            Optional<UserEntity> result = entityManager.createQuery(
                            "SELECT user FROM UserEntity user WHERE user.email = :email", UserEntity.class)
                    .setParameter("email", requestedEmail)
                    .getResultList()
                    .stream()
                    .findFirst();
            if (email.equals(requestedEmail) && lookupCount.incrementAndGet() <= 2) {
                bothEmailLookupsCompleted.countDown();
                if (!bothEmailLookupsCompleted.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("synthetic OAuth email lookup barrier timed out");
                }
            }
            return result;
        }).when(userRepository).findByEmail(anyString());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<AttemptResult> google = executor.submit(() -> attemptCreate(
                    "google", googleProviderId, ready, start));
            Future<AttemptResult> kakao = executor.submit(() -> attemptCreate(
                    "kakao", kakaoProviderId, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<AttemptResult> results = List.of(
                    google.get(10, TimeUnit.SECONDS), kakao.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().filter(AttemptResult::created).count()).isEqualTo(1);
            assertThat(results.stream().filter(result -> !result.created()).map(AttemptResult::errorCode))
                    .containsExactly("MANUAL_LINK_REQUIRED");

            UserEntity user = userRepository.findByEmail(email).orElseThrow();
            List<UserProvider> links = userProviderRepository.findByUserId(user.getId());
            assertThat(links).hasSize(1);
            assertThat(links.getFirst().getProvider()).isIn("google", "kakao");
        } finally {
            start.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private AttemptResult attemptCreate(
            String provider, String providerId, CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("synthetic OAuth start timeout");
        }
        try {
            newAccountService.create(email, "Synthetic OAuth", provider, providerId, null);
            return new AttemptResult(true, null);
        } catch (BadRequestBusinessException exception) {
            return new AttemptResult(false, exception.getCode());
        }
    }

    @AfterEach
    void cleanupAccount() {
        if (email == null) {
            return;
        }
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> userRepository.findByEmail(email).ifPresent(user -> {
            userProviderRepository.findByUserId(user.getId()).forEach(userProviderRepository::delete);
            userRepository.delete(user);
        }));
    }

    private record AttemptResult(boolean created, String errorCode) {
    }
}
