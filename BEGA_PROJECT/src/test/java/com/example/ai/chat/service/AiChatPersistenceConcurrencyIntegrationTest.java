package com.example.ai.chat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

import com.example.ai.chat.dto.CreateUserChatMessageRequest;
import com.example.ai.chat.dto.StoredChatMessage;
import com.example.ai.chat.entity.AiChatSession;
import com.example.ai.chat.repository.AiChatMessageRepository;
import com.example.ai.chat.repository.AiChatSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest
@Import({AiChatPersistenceService.class, AiChatPersistenceConcurrencyIntegrationTest.TestConfig.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_chat_persistence_concurrency;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=5000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.show_sql=false"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiChatPersistenceConcurrencyIntegrationTest {

    @Autowired
    private AiChatPersistenceService service;

    @Autowired
    private AiChatMessageRepository messageRepository;

    @Autowired
    private AiChatSessionRepository sessionRepository;

    @Autowired
    private SessionReadBarrier sessionReadBarrier;

    @Test
    void concurrentMessagesDoNotLoseSessionMessageCount() throws Exception {
        long userId = 8_000_000L + System.nanoTime() % 1_000_000L;
        Long sessionId = service.createSession(userId).sessionId();
        sessionReadBarrier.arm(2);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<StoredChatMessage> first = executor.submit(() -> service.addUserMessage(
                    userId, sessionId, new CreateUserChatMessageRequest("첫 번째 질문")));
            Future<StoredChatMessage> second = executor.submit(() -> service.addUserMessage(
                    userId, sessionId, new CreateUserChatMessageRequest("두 번째 질문")));

            assertThat(first.get(10, TimeUnit.SECONDS).sessionId()).isEqualTo(sessionId);
            assertThat(second.get(10, TimeUnit.SECONDS).sessionId()).isEqualTo(sessionId);
        } finally {
            executor.shutdownNow();
        }

        AiChatSession savedSession = sessionRepository.findByIdAndUserId(sessionId, userId).orElseThrow();
        assertThat(messageRepository.findBySession_IdOrderByCreatedAtAsc(sessionId)).hasSize(2);
        assertThat(savedSession.getMessageCount()).isEqualTo(2);
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        SessionReadBarrier sessionReadBarrier() {
            return new SessionReadBarrier();
        }

        @Bean
        @Primary
        AiChatSessionRepository concurrencyGatedSessionRepository(
                @Qualifier("aiChatSessionRepository") AiChatSessionRepository delegate,
                SessionReadBarrier barrier) {
            return (AiChatSessionRepository) Proxy.newProxyInstance(
                    AiChatSessionRepository.class.getClassLoader(),
                    new Class<?>[] { AiChatSessionRepository.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("findByIdAndUserIdForUpdate")) {
                            barrier.awaitBothWriters();
                        }
                        Object result;
                        try {
                            result = method.invoke(delegate, args);
                        } catch (InvocationTargetException exception) {
                            throw exception.getCause();
                        }
                        if (method.getName().equals("findByIdAndUserId")) {
                            barrier.awaitBothWriters();
                        }
                        return result;
                    });
        }
    }

    static class SessionReadBarrier {
        private volatile CountDownLatch latch = new CountDownLatch(0);

        void arm(int writers) {
            latch = new CountDownLatch(writers);
        }

        void awaitBothWriters() throws InterruptedException {
            CountDownLatch current = latch;
            current.countDown();
            if (!current.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent writers did not rendezvous at session lookup");
            }
        }
    }
}
