package com.example.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.auth.entity.RefreshToken;
import com.example.auth.service.ExpiredRefreshTokenCleanupService;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:refresh_token_expiry;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.show_sql=false"
})
class RefreshRepositoryExpiryIntegrationTest {

    @Autowired
    private RefreshRepository refreshRepository;

    @Test
    void activeSessionQueryExcludesExpiredRowsAndCleanupQueryFindsExpiredOrMissingExpiryRows() {
        String email = "refresh-expiry-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken expired = token(email, now.minusMinutes(1));
        RefreshToken missingExpiry = token(email, null);
        RefreshToken active = token(email, now.plusMinutes(5));
        refreshRepository.saveAllAndFlush(List.of(expired, missingExpiry, active));

        List<RefreshToken> activeSessions = refreshRepository.findActiveByEmailOrderByIdDesc(email, now);
        List<Long> expiredIds = refreshRepository.findExpiredTokenIds(now, PageRequest.of(0, 10));

        assertThat(activeSessions).extracting(RefreshToken::getId).containsExactly(active.getId());
        assertThat(expiredIds).containsExactlyInAnyOrder(expired.getId(), missingExpiry.getId());
    }

    @Test
    void cleanupDeletesExpiredRowsInBoundedBatchesAndPreservesActiveRows() {
        String email = "refresh-cleanup-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        List<RefreshToken> tokens = List.of(
                token(email, now.minusMinutes(5)),
                token(email, now.minusMinutes(4)),
                token(email, now.minusMinutes(3)),
                token(email, now.minusMinutes(2)),
                token(email, now.minusMinutes(1)),
                token(email, null),
                token(email, now.plusMinutes(5)));
        refreshRepository.saveAllAndFlush(tokens);

        int deleted = new ExpiredRefreshTokenCleanupService(refreshRepository, 2, 5)
                .cleanupExpiredRefreshTokens();

        assertThat(deleted).isEqualTo(6);
        assertThat(refreshRepository.findById(tokens.get(6).getId()))
                .get()
                .extracting(RefreshToken::getId)
                .isEqualTo(tokens.get(6).getId());
        assertThat(refreshRepository.findExpiredTokenIds(LocalDateTime.now().truncatedTo(ChronoUnit.MICROS), PageRequest.of(0, 10)))
                .isEmpty();
    }

    @Test
    void conditionalCleanupKeepsTokenThatWasRenewedAfterExpiryIdsWereSelected() {
        String email = "refresh-renewal-race-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime cutoff = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken token = token(email, cutoff.minusMinutes(1));
        refreshRepository.saveAndFlush(token);
        List<Long> selectedExpiredIds = refreshRepository.findExpiredTokenIds(cutoff, PageRequest.of(0, 10));

        token.setExpiryDate(cutoff.plusHours(1));
        refreshRepository.saveAndFlush(token);
        int deleted = refreshRepository.deleteExpiredByIds(selectedExpiredIds, cutoff);

        assertThat(deleted).isZero();
        assertThat(refreshRepository.findById(token.getId()))
                .get()
                .extracting(RefreshToken::getExpiryDate)
                .isEqualTo(cutoff.plusHours(1));
    }

    @Test
    void sessionRevocationDeletesMatchingRowsInDatabaseWithoutReturningExpiredRows() {
        String email = "refresh-session-revoke-" + UUID.randomUUID() + "@example.invalid";
        String otherEmail = "refresh-session-other-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken expired = token(email, now.minusMinutes(1));
        expired.setSessionId("session-a");
        RefreshToken missingExpiry = token(email, null);
        missingExpiry.setSessionId("session-a");
        RefreshToken active = token(email, now.plusMinutes(5));
        active.setSessionId("session-a");
        RefreshToken otherSession = token(email, now.plusMinutes(5));
        otherSession.setSessionId("session-b");
        RefreshToken otherUser = token(otherEmail, now.plusMinutes(5));
        otherUser.setSessionId("session-a");
        refreshRepository.saveAllAndFlush(List.of(expired, missingExpiry, active, otherSession, otherUser));

        int deleted = refreshRepository.deleteByEmailAndSessionId(email, "session-a");

        assertThat(deleted).isEqualTo(3);
        assertThat(refreshRepository.findAllByEmailAndSessionId(email, "session-a")).isEmpty();
        assertThat(refreshRepository.findAllByEmailAndSessionId(email, "session-b"))
                .extracting(RefreshToken::getId)
                .containsExactly(otherSession.getId());
        assertThat(refreshRepository.findAllByEmailAndSessionId(otherEmail, "session-a"))
                .extracting(RefreshToken::getId)
                .containsExactly(otherUser.getId());
    }

    @Test
    void bulkOtherSessionRevocationDeletesOnlyActiveRowsOutsideCurrentSession() {
        String email = "refresh-session-bulk-" + UUID.randomUUID() + "@example.invalid";
        String otherEmail = "refresh-session-bulk-other-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken current = token(email, now.plusMinutes(5));
        current.setSessionId("session-current");
        RefreshToken otherActive = token(email, now.plusMinutes(5));
        otherActive.setSessionId("session-other");
        RefreshToken legacyActive = token(email, now.plusMinutes(5));
        RefreshToken otherExpired = token(email, now.minusMinutes(1));
        otherExpired.setSessionId("session-expired");
        RefreshToken otherUser = token(otherEmail, now.plusMinutes(5));
        otherUser.setSessionId("session-other");
        refreshRepository.saveAllAndFlush(List.of(current, otherActive, legacyActive, otherExpired, otherUser));

        int deleted = refreshRepository.deleteActiveByEmailAndSessionIdNot(email, "session-current", now);

        assertThat(deleted).isEqualTo(2);
        assertThat(refreshRepository.findById(current.getId())).isPresent();
        assertThat(refreshRepository.findById(otherActive.getId())).isEmpty();
        assertThat(refreshRepository.findById(legacyActive.getId())).isEmpty();
        assertThat(refreshRepository.findById(otherExpired.getId())).isPresent();
        assertThat(refreshRepository.findById(otherUser.getId())).isPresent();
    }

    @Test
    void bulkOtherSessionRevocationPreservesLegacyCurrentTokenById() {
        String email = "refresh-session-legacy-bulk-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken current = token(email, now.plusMinutes(5));
        RefreshToken otherActive = token(email, now.plusMinutes(5));
        RefreshToken otherExpired = token(email, now.minusMinutes(1));
        refreshRepository.saveAllAndFlush(List.of(current, otherActive, otherExpired));

        int deleted = refreshRepository.deleteActiveByEmailAndIdNot(email, current.getId(), now);

        assertThat(deleted).isEqualTo(1);
        assertThat(refreshRepository.findById(current.getId())).isPresent();
        assertThat(refreshRepository.findById(otherActive.getId())).isEmpty();
        assertThat(refreshRepository.findById(otherExpired.getId())).isPresent();
    }

    @Test
    void boundedSessionContextLookupPreservesIdDescendingFallbackOrder() {
        String email = "refresh-session-context-order-" + UUID.randomUUID() + "@example.invalid";
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        RefreshToken lowerId = token(email, now.plusMinutes(5));
        setSessionContext(lowerId, now.plusMinutes(1));
        RefreshToken higherId = token(email, now.plusMinutes(5));
        setSessionContext(higherId, now.minusMinutes(1));
        refreshRepository.saveAndFlush(lowerId);
        refreshRepository.saveAndFlush(higherId);

        List<RefreshToken> selected = refreshRepository.findTopActiveByEmailAndSessionContextOrderByIdDesc(
                email,
                "desktop",
                "Desktop",
                "Chrome",
                "macOS",
                "127.0.0.1",
                now,
                PageRequest.of(0, 1));

        assertThat(higherId.getId()).isGreaterThan(lowerId.getId());
        assertThat(selected).containsExactly(higherId);
    }

    private void setSessionContext(RefreshToken token, LocalDateTime lastSeenAt) {
        token.setDeviceType("desktop");
        token.setDeviceLabel("Desktop");
        token.setBrowser("Chrome");
        token.setOs("macOS");
        token.setIp("127.0.0.1");
        token.setLastSeenAt(lastSeenAt);
    }

    private RefreshToken token(String email, LocalDateTime expiryDate) {
        RefreshToken token = new RefreshToken();
        token.setEmail(email);
        token.setTokenDigest(UUID.randomUUID().toString().replace("-", ""));
        token.setExpiryDate(expiryDate);
        return token;
    }
}
