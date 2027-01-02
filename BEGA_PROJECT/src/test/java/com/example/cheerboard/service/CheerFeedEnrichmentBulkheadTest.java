package com.example.cheerboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CheerFeedEnrichmentBulkheadTest {

    private final CheerMonitoringMetricsService metricsService = mock(CheerMonitoringMetricsService.class);
    private final AtomicInteger maxConcurrency = new AtomicInteger(1);
    private final CheerFeedEnrichmentBulkhead bulkhead = new CheerFeedEnrichmentBulkhead(
            metricsService, 32, maxConcurrency::get, () -> 25L, () -> 2000L);

    @AfterEach
    void tearDown() {
        bulkhead.shutdown();
    }

    @Test
    void returnsSupplierValueAndRecordsSuccess() throws Exception {
        CompletableFuture<String> result = bulkhead.supplyAsync(() -> "value", "fallback");

        assertThat(result.get(1, TimeUnit.SECONDS)).isEqualTo("value");
        verify(metricsService).recordFeedEnrichment("success");
    }

    @Test
    void returnsDegradedValueInsteadOfDefaultFallback() throws Exception {
        CompletableFuture<String> result = bulkhead.supplyAsync(() -> {
            throw new CheerFeedEnrichmentBulkhead.FeedEnrichmentDegradedException(
                    "partial", new IllegalStateException("boom"));
        }, "fallback");

        assertThat(result.get(1, TimeUnit.SECONDS)).isEqualTo("partial");
        verify(metricsService).recordFeedEnrichment("failure");
    }

    @Test
    void returnsBusyFallbackWhenPermitsAreExhausted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<String> first = bulkhead.supplyAsync(() -> {
            started.countDown();
            try {
                release.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "first";
        }, "first-fallback");

        try {
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(bulkhead.activePermits()).isEqualTo(1.0d);
            assertThat(bulkhead.supplyAsync(() -> "second", "busy").get(1, TimeUnit.SECONDS)).isEqualTo("busy");
            verify(metricsService).recordFeedEnrichment("busy");
        } finally {
            release.countDown();
        }
        assertThat(first.get(1, TimeUnit.SECONDS)).isEqualTo("first");
    }

    @Test
    void appliesChangedConcurrencyLimit() {
        assertThat(bulkhead.limit()).isEqualTo(1.0d);

        maxConcurrency.set(4);

        assertThat(bulkhead.limit()).isEqualTo(4.0d);
        assertThat(bulkhead.activePermits()).isZero();
    }
}
