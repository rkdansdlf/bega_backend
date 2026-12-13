package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.repository.RefreshRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

@ExtendWith(MockitoExtension.class)
class ExpiredRefreshTokenCleanupServiceTest {

    @Mock
    private RefreshRepository refreshRepository;

    @Test
    void cleanupDeletesExpiredRowsInBoundedBatchesUntilTheLastPartialBatch() {
        ExpiredRefreshTokenCleanupService cleanupService = new ExpiredRefreshTokenCleanupService(
                refreshRepository, 2, 5);
        PageRequest batch = PageRequest.of(0, 2);
        when(refreshRepository.findExpiredTokenIds(any(LocalDateTime.class), eq(batch)))
                .thenReturn(List.of(1L, 2L), List.of(3L, 4L), List.of(5L));
        when(refreshRepository.deleteExpiredByIds(anyList(), any(LocalDateTime.class)))
                .thenAnswer(invocation -> ((List<?>) invocation.getArgument(0)).size());

        int deleted = cleanupService.cleanupExpiredRefreshTokens();

        assertThat(deleted).isEqualTo(5);
        verify(refreshRepository).deleteExpiredByIds(eq(List.of(1L, 2L)), any(LocalDateTime.class));
        verify(refreshRepository).deleteExpiredByIds(eq(List.of(3L, 4L)), any(LocalDateTime.class));
        verify(refreshRepository).deleteExpiredByIds(eq(List.of(5L)), any(LocalDateTime.class));
        verify(refreshRepository, times(3)).findExpiredTokenIds(any(LocalDateTime.class), eq(batch));
    }

    @Test
    void cleanupStopsAtConfiguredBatchLimitWhenTheBacklogContinues() {
        ExpiredRefreshTokenCleanupService cleanupService = new ExpiredRefreshTokenCleanupService(
                refreshRepository, 2, 2);
        PageRequest batch = PageRequest.of(0, 2);
        when(refreshRepository.findExpiredTokenIds(any(LocalDateTime.class), eq(batch)))
                .thenReturn(List.of(1L, 2L), List.of(3L, 4L), List.of(5L));
        when(refreshRepository.deleteExpiredByIds(anyList(), any(LocalDateTime.class)))
                .thenAnswer(invocation -> ((List<?>) invocation.getArgument(0)).size());

        int deleted = cleanupService.cleanupExpiredRefreshTokens();

        assertThat(deleted).isEqualTo(4);
        verify(refreshRepository, times(2)).findExpiredTokenIds(any(LocalDateTime.class), eq(batch));
        verify(refreshRepository, times(2)).deleteExpiredByIds(anyList(), any(LocalDateTime.class));
    }
}
