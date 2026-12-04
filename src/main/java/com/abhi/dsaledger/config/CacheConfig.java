package com.abhi.dsaledger.config;

import java.time.Duration;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CacheConfig {

    /**
     * Evictions made inside a transaction run after it commits. Otherwise a reader between the evict and
     * the commit could put the old leaderboard back in the cache for the full TTL.
     */
    @Bean
    CacheManager cacheManager() {
        CaffeineCacheManager caffeine = new CaffeineCacheManager("leaderboard");
        caffeine.setCaffeine(Caffeine.newBuilder().maximumSize(500).expireAfterWrite(Duration.ofSeconds(30))
            .recordStats());
        return new TransactionAwareCacheManagerProxy(caffeine);
    }
}
