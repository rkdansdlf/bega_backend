package com.example.ai.service;

import static com.example.common.config.CacheConfig.GAME_SCHEDULE;
import static com.example.common.config.CacheConfig.HOME_BOOTSTRAP;
import static com.example.common.config.CacheConfig.HOME_RANKING_SNAPSHOT;
import static com.example.common.config.CacheConfig.HOME_WIDGETS;
import static com.example.common.config.CacheConfig.LEAGUE_DATES;
import static com.example.common.config.CacheConfig.TEAM_RANKINGS;

import com.example.kbo.service.LeagueStageResolver;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class BaseballReadCacheInvalidator {

    private static final List<String> BASEBALL_READ_CACHES = List.of(
            GAME_SCHEDULE,
            TEAM_RANKINGS,
            HOME_BOOTSTRAP,
            HOME_WIDGETS,
            HOME_RANKING_SNAPSHOT,
            LEAGUE_DATES);

    private final CacheManager cacheManager;
    @Nullable
    private final LeagueStageResolver leagueStageResolver;

    public BaseballReadCacheInvalidator(CacheManager cacheManager) {
        this(cacheManager, null);
    }

    @Autowired
    public BaseballReadCacheInvalidator(
            CacheManager cacheManager,
            @Nullable LeagueStageResolver leagueStageResolver) {
        this.cacheManager = cacheManager;
        this.leagueStageResolver = leagueStageResolver;
    }

    public void invalidateAll() {
        for (String cacheName : BASEBALL_READ_CACHES) {
            Cache cache = cacheManager.getCache(cacheName);
            if (cache != null) {
                cache.clear();
            }
        }
        if (leagueStageResolver != null) {
            leagueStageResolver.clearCache();
        }
        log.info(
                "Invalidated baseball read caches count={} leagueStageResolverCleared={}",
                BASEBALL_READ_CACHES.size(),
                leagueStageResolver != null);
    }
}
