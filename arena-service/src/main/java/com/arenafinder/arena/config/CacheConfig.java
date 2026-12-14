package com.arenafinder.arena.config;

import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * Arena search cache (cache-aside via Spring Cache + Redis).
 *
 * <p>Why cache arena reads: the arena list/search endpoints are the
 * public, read-heavy path (every visitor browses before login) and the
 * data changes rarely (an owner creates/updates/deletes a listing).
 * Caching them in Redis takes repeated identical searches off Postgres.
 * Writes evict the whole "arenas" cache (see ArenaService) — at this
 * scale one cache with prefixed keys is simpler and safer than trying
 * to evict exactly the affected city/sport entries.
 *
 * <p>Fault tolerance is the point: Redis is an optimisation, never a
 * dependency. If Redis is down or absent, the {@link CacheErrorHandler}
 * below logs a warning, counts the error, and lets the request fall
 * through to the database. The app also starts without Redis (Lettuce
 * connects lazily, short timeouts in application.yml) and the Redis
 * health indicator is disabled so a dead cache cannot mark the whole
 * service DOWN. Set SPRING_CACHE_TYPE=none to disable caching entirely
 * (Spring Boot then supplies a no-op cache manager and this Redis
 * manager bean is not created).
 *
 * <p>Values are JSON (GenericJackson2JsonRedisSerializer), not JDK
 * serialisation, so cached entries stay inspectable with redis-cli and
 * survive code changes that would break Java serialisation.
 */
@Configuration
@EnableCaching
@Slf4j
public class CacheConfig implements CachingConfigurer {

    public static final String ARENAS_CACHE = "arenas";

    private final ObjectProvider<MeterRegistry> meterRegistry;

    public CacheConfig(ObjectProvider<MeterRegistry> meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Bean
    @ConditionalOnProperty(name = "spring.cache.type", havingValue = "redis", matchIfMissing = true)
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory,
            @Value("${arena.cache.ttl:PT5M}") Duration ttl) {
        RedisCacheConfiguration config = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(ttl)
                .serializeKeysWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(valueSerializer()))
                // Never cache nulls: a missing arena must stay a 404,
                // not a cached empty result.
                .disableCachingNullValues();
        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(config)
                // Defer puts/evicts until the write transaction commits,
                // so a concurrent reader cannot repopulate the cache
                // with pre-commit (stale) data.
                .transactionAware()
                // Feeds cache.gets hit/miss metrics to Actuator/Micrometer.
                .enableStatistics()
                .build();
    }

    /** JSON value serializer — public so tests can round-trip it. */
    public static GenericJackson2JsonRedisSerializer valueSerializer() {
        return new GenericJackson2JsonRedisSerializer();
    }

    /**
     * Swallow cache failures and fall through to the database.
     * Without this, Spring Cache propagates Redis exceptions and a
     * dead cache would 500 every arena search — the opposite of what
     * a cache is for.
     */
    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                onError("get", cache, exception);
            }

            @Override
            public void handleCachePutError(RuntimeException exception, Cache cache,
                    Object key, Object value) {
                onError("put", cache, exception);
            }

            @Override
            public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                onError("evict", cache, exception);
            }

            @Override
            public void handleCacheClearError(RuntimeException exception, Cache cache) {
                onError("clear", cache, exception);
            }

            private void onError(String operation, Cache cache, RuntimeException exception) {
                log.warn("Cache {} failed for cache '{}' — serving from database instead: {}",
                        operation, cache.getName(), exception.getMessage());
                meterRegistry.ifAvailable(registry -> registry
                        .counter("arena.cache.errors", "operation", operation)
                        .increment());
            }
        };
    }
}
