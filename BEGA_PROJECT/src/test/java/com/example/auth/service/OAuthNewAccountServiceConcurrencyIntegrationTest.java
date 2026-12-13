package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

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

@DataJpaTest
@Import(OAuthNewAccountService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OAuthNewAccountServiceConcurrencyIntegrationTest {

    @Autowired
    private OAuthNewAccountService newAccountService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private UserProviderRepository userProviderRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private String providerId;
    private List<String> emails;

    @Test
    void concurrentCallbacksForOneProviderIdentityLeaveOnlyTheWinningAccount() throws Exception {
        String suffix = UUID.randomUUID().toString();
        providerId = "synthetic-provider-" + suffix;
        emails = List.of("oauth-a-" + suffix + "@example.test", "oauth-b-" + suffix + "@example.test");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<AttemptResult> first = executor.submit(() -> attemptCreate(emails.get(0), ready, start));
            Future<AttemptResult> second = executor.submit(() -> attemptCreate(emails.get(1), ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<AttemptResult> results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results.stream().filter(AttemptResult::created).count()).isEqualTo(1);
            assertThat(results.stream().filter(result -> !result.created()).map(AttemptResult::errorCode))
                    .containsAnyOf("OAUTH_ACCOUNT_ALREADY_EXISTS", "OAUTH_ACCOUNT_CONFLICT");

            UserProvider provider = userProviderRepository
                    .findByProviderAndProviderId("google", providerId)
                    .orElseThrow();
            Long ownerId = provider.getUser().getId();
            UserEntity owner = userRepository.findById(ownerId).orElseThrow();
            Optional<UserEntity> firstUser = userRepository.findByEmail(emails.get(0));
            Optional<UserEntity> secondUser = userRepository.findByEmail(emails.get(1));
            assertThat(firstUser.isPresent() ^ secondUser.isPresent()).isTrue();
            assertThat(owner.getEmail()).isIn(emails);
            assertThat(owner.getEmail())
                    .isEqualTo(firstUser.map(UserEntity::getEmail).orElseGet(() -> secondUser.orElseThrow().getEmail()));
        } finally {
            start.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private AttemptResult attemptCreate(String email, CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("synthetic OAuth start timeout");
        }
        try {
            newAccountService.create(email, "Synthetic OAuth", "google", providerId, null);
            return new AttemptResult(true, null);
        } catch (BadRequestBusinessException exception) {
            return new AttemptResult(false, exception.getCode());
        }
    }

    @AfterEach
    void cleanupAccounts() {
        if (providerId == null || emails == null) {
            return;
        }
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            userProviderRepository.findByProviderAndProviderId("google", providerId)
                    .ifPresent(userProviderRepository::delete);
            for (String email : emails) {
                userRepository.findByEmail(email).ifPresent(userRepository::delete);
            }
        });
    }

    private record AttemptResult(boolean created, String errorCode) {
    }
}
