package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.entity.MediaFinalizeAttempt;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;

class MediaFinalizeAttemptCleanupServiceTest {
    @Test
    void schedulerProcessesLaterAttemptsWhenOneClaimFails() {
        var claims = mock(MediaFinalizeClaimService.class);
        var cleanup = new MediaFinalizeAttemptCleanupService(claims, mock(StorageStrategy.class),
                mock(MediaCleanupReferenceGuard.class));
        var now = LocalDateTime.of(2026, 1, 1, 0, 0);
        var nextAttempt = mock(MediaFinalizeAttempt.class);
        when(nextAttempt.getCleanupLeaseUntil()).thenReturn(now.plusMinutes(15));
        var nextClaim = new MediaFinalizeClaimService.FinalizeAttemptCleanupClaim(nextAttempt, "next-token");
        when(claims.findDueAttemptCleanupIds(now, Set.of())).thenReturn(List.of("failing", "next"));
        when(claims.findDueAttemptCleanupIds(now, Set.of("failing", "next"))).thenReturn(List.of());
        when(claims.claimDueAttemptCleanup("failing", now))
                .thenThrow(new TransientDataAccessResourceException("synthetic claim error"));
        when(claims.claimDueAttemptCleanup("next", now)).thenReturn(Optional.of(nextClaim));

        assertThat(cleanup.cleanupDueAttempts(now)).isEqualTo(2);

        verify(claims).finishAttemptCleanup(nextClaim, true, now);
    }
}
