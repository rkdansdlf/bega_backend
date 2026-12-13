package com.example.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.auth.entity.RefreshToken;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:refresh_token_cleanup;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.show_sql=false"
})
class RefreshTokenCleanupIntegrationTest {

    @Autowired
    private RefreshRepository refreshRepository;

    @Test
    void activeSessionQueryAndExpiredCleanupRespectExpiryBoundaryAndBatchLimit() {
        LocalDateTime cutoff = LocalDateTime.of(2026, 11, 29, 12, 0);
        String email = "session-owner@example.invalid";
        RefreshToken expired = token(email, cutoff.minusSeconds(1));
        RefreshToken expiresAtCutoff = token(email, cutoff);
        RefreshToken active = token(email, cutoff.plusDays(1));
        RefreshToken legacyWithoutExpiry = token(email, null);
        List<RefreshToken> saved = refreshRepository.saveAllAndFlush(
                List.of(expired, expiresAtCutoff, active, legacyWithoutExpiry));

        List<RefreshToken> visibleSessions = refreshRepository.findActiveByEmailOrderByIdDesc(email, cutoff);
        List<Long> expiredIds = refreshRepository.findExpiredTokenIds(cutoff, PageRequest.of(0, 1));

        assertThat(visibleSessions)
                .extracting(RefreshToken::getId)
                .containsExactlyInAnyOrder(expiresAtCutoff.getId(), active.getId());
        assertThat(expiredIds).hasSize(1);
        assertThat(expiredIds.getFirst()).isEqualTo(saved.getFirst().getId());

        int deleted = refreshRepository.deleteExpiredByIds(
                List.of(expired.getId(), legacyWithoutExpiry.getId()), cutoff);

        assertThat(deleted).isEqualTo(2);
        assertThat(refreshRepository.findAll())
                .extracting(RefreshToken::getId)
                .containsExactlyInAnyOrder(expiresAtCutoff.getId(), active.getId());
    }

    private RefreshToken token(String email, LocalDateTime expiryDate) {
        RefreshToken token = new RefreshToken();
        token.setEmail(email);
        token.setTokenDigest(UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", ""));
        token.setExpiryDate(expiryDate);
        return token;
    }
}
