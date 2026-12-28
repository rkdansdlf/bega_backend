package com.example.cheerboard.storage.service;

import static com.example.common.config.CacheConfig.POST_IMAGE_URLS;
import static com.example.common.config.CacheConfig.SIGNED_URLS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class PostImageUrlCacheServiceTest {

    @Mock
    private CacheManager cacheManager;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private PostImageUrlCacheService cacheService;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        cacheService = new PostImageUrlCacheService(cacheManager, stringRedisTemplate);
    }

    @AfterEach
    void tearDown() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clear();
        }
    }

    @Test
    void getCachedPostImageUrls_parsesSupportedPayloadShapes() {
        String key = POST_IMAGE_URLS + "::10";

        when(valueOperations.get(key)).thenReturn("[\"https://cdn/1.webp\",\"https://cdn/2.webp\"]");
        assertThat(cacheService.getCachedPostImageUrls(10L))
                .containsExactly("https://cdn/1.webp", "https://cdn/2.webp");

        when(valueOperations.get(key)).thenReturn("{\"urls\":[\"https://cdn/legacy.webp\"]}");
        assertThat(cacheService.getCachedPostImageUrls(10L))
                .containsExactly("https://cdn/legacy.webp");

        when(valueOperations.get(key)).thenReturn("[\"java.util.ArrayList\",[\"https://cdn/typed.webp\"]]");
        assertThat(cacheService.getCachedPostImageUrls(10L))
                .containsExactly("https://cdn/typed.webp");

        when(valueOperations.get(key)).thenReturn("https://cdn/plain.webp");
        assertThat(cacheService.getCachedPostImageUrls(10L))
                .containsExactly("https://cdn/plain.webp");
    }

    @Test
    void getCachedPostImageUrls_deletesCorruptedOrDeserializationFailureAndReturnsNull() {
        String key = POST_IMAGE_URLS + "::11";

        when(valueOperations.get(key)).thenReturn("[broken-json");
        assertThat(cacheService.getCachedPostImageUrls(11L)).isNull();
        verify(stringRedisTemplate).delete(key);

        when(valueOperations.get(key)).thenThrow(new SerializationException("bad payload"));
        assertThat(cacheService.getCachedPostImageUrls(11L)).isNull();
        verify(stringRedisTemplate, org.mockito.Mockito.times(2)).delete(key);
    }

    @Test
    void cachePostImageUrls_storesJsonWith50MinuteTtl() {
        String key = POST_IMAGE_URLS + "::20";
        cacheService.cachePostImageUrls(20L, List.of("https://cdn/a.webp"));

        verify(valueOperations).set(key, "[\"https://cdn/a.webp\"]", Duration.ofMinutes(50));
    }

    @Test
    void evictPostImageUrlCache_failsClosedWhenRedisDeleteThrows() {
        String key = POST_IMAGE_URLS + "::30";
        when(stringRedisTemplate.delete(key)).thenThrow(new RuntimeException("redis down"));

        assertThatThrownBy(() -> cacheService.evictPostImageUrlCache(30L))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("redis down");
    }

    @Test
    void evictPostImageUrlCache_blocksSameTxReadsAndSupportsSuspendResumeAndAfterCompletion() {
        String key = POST_IMAGE_URLS + "::40";
        Cache postCache = mock(Cache.class);
        when(cacheManager.getCache(POST_IMAGE_URLS)).thenReturn(postCache);

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        cacheService.evictPostImageUrlCache(40L);
        assertThat(cacheService.hasUncommittedImageChange(40L)).isTrue();
        assertThat(cacheService.getCachedPostImageUrls(40L)).isNull();
        cacheService.cachePostImageUrls(40L, List.of("https://cdn/stale.webp"));
        verify(valueOperations, never()).set(eq(key), any(), any(Duration.class));

        TransactionSynchronization sync = TransactionSynchronizationManager.getSynchronizations().get(0);
        sync.suspend();
        assertThat(cacheService.hasUncommittedImageChange(40L)).isFalse();
        sync.resume();
        assertThat(cacheService.hasUncommittedImageChange(40L)).isTrue();

        sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertThat(cacheService.hasUncommittedImageChange(40L)).isFalse();
        verify(stringRedisTemplate, org.mockito.Mockito.times(2)).delete(key);
        verify(postCache, org.mockito.Mockito.times(2)).evict(40L);
    }

    @Test
    void signedUrlCache_handlesHitDuplicatedBucketPrefixAndReadFailure() {
        Cache signedCache = mock(Cache.class);
        when(cacheManager.getCache(SIGNED_URLS)).thenReturn(signedCache);

        when(signedCache.get("media/cheer/1/ok.webp", String.class))
                .thenReturn("https://cdn.example/cheer/media/cheer/1/ok.webp");
        assertThat(cacheService.getCachedSignedUrl("media/cheer/1/ok.webp", "cheer"))
                .isEqualTo("https://cdn.example/cheer/media/cheer/1/ok.webp");

        when(signedCache.get("media/cheer/1/dup.webp", String.class))
                .thenReturn("https://cdn.example/cheer/cheer/media/cheer/1/dup.webp");
        assertThat(cacheService.getCachedSignedUrl("media/cheer/1/dup.webp", "cheer")).isNull();
        verify(signedCache).evict("media/cheer/1/dup.webp");

        when(signedCache.get("media/cheer/1/err.webp", String.class))
                .thenThrow(new RuntimeException("cache read error"));
        assertThat(cacheService.getCachedSignedUrl("media/cheer/1/err.webp", "cheer")).isNull();
        verify(signedCache).evict("media/cheer/1/err.webp");

        cacheService.cacheSignedUrl("media/cheer/1/new.webp", "https://cdn.example/new.webp");
        verify(signedCache).put("media/cheer/1/new.webp", "https://cdn.example/new.webp");

        cacheService.evictSignedUrlCache("media/cheer/1/new.webp");
        verify(signedCache).evict("media/cheer/1/new.webp");
    }
}
