package com.example.cheerboard.storage.service;

import static com.example.common.config.CacheConfig.POST_IMAGE_URLS;
import static com.example.common.config.CacheConfig.SIGNED_URLS;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

/**
 * 게시글 이미지 URL 및 Signed URL 캐시 조회·저장·무효화 전담 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PostImageUrlCacheService {

    private static final ObjectMapper CACHE_OBJECT_MAPPER = new ObjectMapper();
    private static final Duration POST_IMAGE_URL_CACHE_TTL = Duration.ofMinutes(50);
    private final Object dirtyImageCacheKey = new Object();

    private final CacheManager cacheManager;
    private final StringRedisTemplate stringRedisTemplate;

    List<String> getCachedPostImageUrls(Long postId) {
        if (postId == null || hasUncommittedImageChange(postId)) {
            return null;
        }

        String cacheKey = getPostImageCacheKey(postId);
        try {
            String rawValue = stringRedisTemplate.opsForValue().get(cacheKey);
            if (rawValue == null) {
                return null;
            }
            return parseCachedPostImageUrls(rawValue);
        } catch (RuntimeException e) {
            if (isRecoverableCacheReadFailure(e)) {
                log.warn(
                        "게시글 이미지 URL 캐시 조회 실패. 캐시 엔트리를 비우고 DB fallback으로 전환합니다: postId={}, reason={}",
                        postId,
                        summarizeCacheReadFailure(e));
            } else {
                log.warn("게시글 이미지 URL 캐시 조회 실패. 캐시 엔트리를 비우고 DB fallback으로 전환합니다: postId={}",
                        postId, e);
            }
            safeDeletePostImageCache(cacheKey, postId);
            return null;
        }
    }

    private boolean isRecoverableCacheReadFailure(RuntimeException exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SerializationException
                    || current instanceof JsonProcessingException
                    || current instanceof IllegalArgumentException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private String summarizeCacheReadFailure(RuntimeException exception) {
        Throwable rootCause = exception;
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }

        String message = rootCause.getMessage();
        if (!StringUtils.hasText(message)) {
            message = exception.getClass().getSimpleName();
        }

        message = message.replaceAll("\\s+", " ").trim();
        if (message.length() > 220) {
            return message.substring(0, 220) + "...";
        }
        return message;
    }

    private List<String> parseCachedPostImageUrls(String rawValue) {
        if (!StringUtils.hasText(rawValue)) {
            return Collections.emptyList();
        }

        try {
            JsonNode payload = CACHE_OBJECT_MAPPER.readTree(rawValue);
            return extractCachedPostImageUrls(payload);
        } catch (JsonProcessingException e) {
            String trimmed = rawValue.trim();
            if (!trimmed.startsWith("[") && !trimmed.startsWith("{") && !trimmed.startsWith("\"")) {
                return List.of(trimmed);
            }
            throw new IllegalArgumentException("게시글 이미지 URL 캐시 payload를 파싱할 수 없습니다.", e);
        }
    }

    private List<String> extractCachedPostImageUrls(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return Collections.emptyList();
        }
        if (payload.isTextual()) {
            return List.of(payload.asText());
        }
        if (payload.isObject() && payload.has("urls")) {
            return extractStringValues(payload.get("urls"));
        }
        if (payload.isArray() && payload.size() == 2 && payload.get(0).isTextual() && payload.get(1).isArray()) {
            return extractStringValues(payload.get(1));
        }
        return extractStringValues(payload);
    }

    private List<String> extractStringValues(JsonNode payload) {
        if (payload == null || payload.isNull()) {
            return Collections.emptyList();
        }
        if (!payload.isArray()) {
            throw new IllegalArgumentException("게시글 이미지 URL 캐시 payload가 배열 형식이 아닙니다.");
        }

        List<String> urls = new ArrayList<>();
        for (JsonNode value : payload) {
            if (value == null || value.isNull()) {
                continue;
            }
            if (!value.isTextual()) {
                throw new IllegalArgumentException("게시글 이미지 URL 캐시 payload에 문자열이 아닌 값이 포함되어 있습니다.");
            }

            String url = value.asText();
            if (StringUtils.hasText(url)) {
                urls.add(url);
            }
        }
        return urls;
    }

    void cachePostImageUrls(Long postId, List<String> urls) {
        if (postId == null || hasUncommittedImageChange(postId)) {
            return;
        }

        String cacheKey = getPostImageCacheKey(postId);
        try {
            String serializedUrls = CACHE_OBJECT_MAPPER
                    .writeValueAsString(urls == null ? Collections.emptyList() : urls);
            stringRedisTemplate.opsForValue().set(cacheKey, serializedUrls, POST_IMAGE_URL_CACHE_TTL);
        } catch (JsonProcessingException e) {
            log.warn("게시글 이미지 URL 캐시 직렬화 실패. 캐시를 비우고 요청은 계속 진행합니다: postId={}", postId, e);
            safeDeletePostImageCache(cacheKey, postId);
        } catch (RuntimeException e) {
            log.warn("게시글 이미지 URL 캐시 저장 실패. 요청은 계속 진행합니다: postId={}", postId, e);
            safeDeletePostImageCache(cacheKey, postId);
        }
    }

    private String getPostImageCacheKey(Long postId) {
        return POST_IMAGE_URLS + "::" + postId;
    }

    private void safeDeletePostImageCache(String cacheKey, Long postId) {
        if (!StringUtils.hasText(cacheKey)) {
            return;
        }
        try {
            stringRedisTemplate.delete(cacheKey);
        } catch (RuntimeException e) {
            log.warn("게시글 이미지 URL 캐시 엔트리 삭제 실패: postId={}, key={}", postId, cacheKey, e);
        }
    }

    private void safeEvictCacheEntry(Cache cache, Object key, String cacheName) {
        if (cache == null || key == null) {
            return;
        }
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            log.warn("캐시 엔트리 무효화 실패: cache={}, key={}", cacheName, key, e);
        }
    }

    public void evictPostImageUrlCache(Long postId) {
        Long targetPostId = Objects.requireNonNull(postId);
        // Deliberately not swallowed: a failed Redis delete must roll back the caller, so the account retry runs again
        // instead of committing while stale signed URLs can still be served.
        stringRedisTemplate.delete(getPostImageCacheKey(targetPostId));
        var cache = cacheManager.getCache(POST_IMAGE_URLS);
        if (cache != null) {
            cache.evict(targetPostId);
        }
        // Evicted again after commit: the readers' row lock on the post keeps other readers from caching uncommitted
        // rows, and this flag only stops reads made by this transaction's own thread from caching.
        invalidatePostImageCacheAtTransactionCompletion(targetPostId);
    }

    /**
     * 게시글 이미지 URL 캐시 무효화
     */
    void evictPostImageCache(Long postId) {
        Long targetPostId = Objects.requireNonNull(postId);
        safeDeletePostImageCache(getPostImageCacheKey(targetPostId), targetPostId);

        var cache = cacheManager.getCache(POST_IMAGE_URLS);
        if (cache != null) {
            cache.evict(targetPostId);
        }
        log.debug("이미지 URL 캐시 무효화: postId={}", targetPostId);
    }

    @SuppressWarnings("unchecked")
    boolean hasUncommittedImageChange(Long postId) {
        Object value = TransactionSynchronizationManager.getResource(dirtyImageCacheKey);
        return value instanceof java.util.Set<?> dirty && dirty.contains(postId);
    }

    @SuppressWarnings("unchecked")
    void invalidatePostImageCacheAtTransactionCompletion(Long postId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        java.util.Set<Long> dirty = (java.util.Set<Long>) TransactionSynchronizationManager.getResource(dirtyImageCacheKey);
        if (dirty == null) {
            dirty = new java.util.HashSet<>();
            java.util.Set<Long> transactionDirty = dirty;
            TransactionSynchronizationManager.bindResource(dirtyImageCacheKey, transactionDirty);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void suspend() {
                    TransactionSynchronizationManager.unbindResource(dirtyImageCacheKey);
                }
                @Override public void resume() {
                    TransactionSynchronizationManager.bindResource(dirtyImageCacheKey, transactionDirty);
                }
                @Override public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(dirtyImageCacheKey);
                    transactionDirty.forEach(PostImageUrlCacheService.this::evictPostImageCache);
                }
            });
        }
        dirty.add(postId);
    }

    void evictSignedUrlCache(String storagePath) {
        var cache = cacheManager.getCache(SIGNED_URLS);
        if (cache != null && storagePath != null) {
            cache.evict(storagePath);
            log.debug("Signed URL 캐시 무효화: path={}", storagePath);
        }
    }

    String getCachedSignedUrl(String storagePath, String cheerBucket) {
        var cache = cacheManager.getCache(SIGNED_URLS);
        if (cache == null || storagePath == null) {
            return null;
        }
        String cached = getCachedSignedUrl(cache, storagePath);
        if (cached != null && !cached.isBlank()) {
            if (isDuplicatedBucketPrefixUrl(cached, cheerBucket)) {
                safeEvictCacheEntry(cache, storagePath, SIGNED_URLS);
                log.warn("중복 bucket prefix로 생성된 기존 Signed URL 캐시 무효화: path={}", storagePath);
            } else {
                log.info("Signed URL cache hit: path={}", storagePath);
                return cached;
            }
        }
        log.info("Signed URL cache miss: path={}", storagePath);
        return null;
    }

    void cacheSignedUrl(String storagePath, String url) {
        var cache = cacheManager.getCache(SIGNED_URLS);
        if (cache != null && url != null && !url.isBlank() && storagePath != null) {
            cacheSignedUrl(cache, storagePath, url);
        }
    }

    private String getCachedSignedUrl(Cache cache, String storagePath) {
        try {
            return cache.get(storagePath, String.class);
        } catch (RuntimeException e) {
            log.warn("Signed URL 캐시 조회 실패. 캐시 엔트리를 비우고 재생성합니다: path={}", storagePath, e);
            safeEvictCacheEntry(cache, storagePath, SIGNED_URLS);
            return null;
        }
    }

    private void cacheSignedUrl(Cache cache, String storagePath, String url) {
        try {
            cache.put(storagePath, url);
        } catch (RuntimeException e) {
            log.warn("Signed URL 캐시 저장 실패. 응답은 계속 진행합니다: path={}", storagePath, e);
            safeEvictCacheEntry(cache, storagePath, SIGNED_URLS);
        }
    }

    private boolean isDuplicatedBucketPrefixUrl(String url, String bucket) {
        if (url == null || url.isBlank()) {
            return false;
        }

        if (bucket == null || bucket.isBlank()) {
            return false;
        }

        String duplicatedSegment = "/" + bucket + "/" + bucket + "/";
        return url.contains(duplicatedSegment);
    }
}
