package com.example.profile.storage.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.cheerboard.storage.strategy.StorageStrategy;
import java.util.ArrayDeque;
import java.util.Queue;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ProfileThumbnailPresenceTest {

    private final StorageStrategy storage = mock(StorageStrategy.class);
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final ProfileThumbnailPresence presence = new ProfileThumbnailPresence(storage, queued::add);

    @Test
    void callerNeverWaitsForStorageAndLaterCallsUseTheResult() {
        when(storage.exists("bucket", "path")).thenReturn(Mono.just(true));

        assertThat(presence.isKnownPresent("bucket", "path")).isFalse();
        assertThat(presence.isKnownPresent("bucket", "path")).isFalse();
        verifyNoInteractions(storage);
        assertThat(queued).hasSize(1);

        queued.remove().run();

        assertThat(presence.isKnownPresent("bucket", "path")).isTrue();
        assertThat(queued).isEmpty();
        verify(storage).exists("bucket", "path");
    }

    @Test
    void failedCheckIsNotCached() {
        when(storage.exists("bucket", "path"))
                .thenReturn(Mono.error(new IllegalStateException("down")), Mono.just(true));

        presence.isKnownPresent("bucket", "path");
        queued.remove().run();
        assertThat(presence.isKnownPresent("bucket", "path")).isFalse();
        queued.remove().run();

        assertThat(presence.isKnownPresent("bucket", "path")).isTrue();
        verify(storage, times(2)).exists("bucket", "path");
    }
}
