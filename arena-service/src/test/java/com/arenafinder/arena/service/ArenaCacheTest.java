package com.arenafinder.arena.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import com.arenafinder.arena.config.CacheConfig;
import com.arenafinder.arena.dto.ArenaDTOs.ArenaResponse;
import com.arenafinder.arena.dto.ArenaDTOs.CreateArenaRequest;
import com.arenafinder.arena.dto.ArenaDTOs.UpdateArenaRequest;
import com.arenafinder.arena.model.Arena;
import com.arenafinder.arena.repository.ArenaRepository;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Cache behaviour for arena search — Spring Cache proxying with an
 * in-memory cache manager (no live Redis in the VM), plus the
 * Redis-down fallback: a cache whose every operation throws must not
 * fail the request, it must fall through to the database.
 */
@DisplayName("Arena search cache")
class ArenaCacheTest {

    private AnnotationConfigApplicationContext context;
    private ArenaRepository repository;
    private ArenaService service;

    @AfterEach
    void closeContext() {
        if (context != null) {
            context.close();
        }
    }

    private void startContext(CacheManager cacheManager) {
        repository = mock(ArenaRepository.class);
        context = new AnnotationConfigApplicationContext();
        // simple = do not create the Redis cache manager bean; the
        // test supplies its own CacheManager. CacheConfig still
        // provides @EnableCaching + the error handler under test.
        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.cache.type", "simple")));
        context.registerBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new);
        context.registerBean(CacheManager.class, () -> cacheManager);
        context.registerBean(ArenaRepository.class, () -> repository);
        context.registerBean(ArenaService.class, () -> new ArenaService(repository, mock(BookingClient.class)));
        context.register(CacheConfig.class);
        context.refresh();
        service = context.getBean(ArenaService.class);
    }

    private Arena arena(Long id) {
        return Arena.builder()
                .id(id).name("Arena " + id).address("MG Road").city("Lucknow")
                .latitude(26.85).longitude(80.91)
                .openTime("06:00").closeTime("22:00")
                .pricePerHour(500.0).sport(Arena.Sport.FOOTBALL)
                .ownerId(10L)
                .build();
    }

    @Test
    @DisplayName("Second identical search is served from cache, not the DB")
    void getAllArenas_secondCall_hitsCache() {
        startContext(new ConcurrentMapCacheManager(CacheConfig.ARENAS_CACHE));
        when(repository.findAll()).thenReturn(List.of(arena(1L), arena(2L)));

        List<ArenaResponse> first = service.getAllArenas();
        List<ArenaResponse> second = service.getAllArenas();

        assertThat(first).hasSize(2);
        assertThat(second).hasSize(2);
        verify(repository, times(1)).findAll();
    }

    @Test
    @DisplayName("City search key is case-insensitive: Lucknow and lucknow share an entry")
    void getArenasByCity_caseInsensitiveKey() {
        startContext(new ConcurrentMapCacheManager(CacheConfig.ARENAS_CACHE));
        when(repository.findByCityIgnoreCase("Lucknow")).thenReturn(List.of(arena(1L)));

        service.getArenasByCity("Lucknow");
        service.getArenasByCity(" lucknow ");

        verify(repository, times(1)).findByCityIgnoreCase(any());
    }

    @Test
    @DisplayName("Create evicts the cache: next search re-reads the DB")
    void createArena_evictsCache() {
        startContext(new ConcurrentMapCacheManager(CacheConfig.ARENAS_CACHE));
        when(repository.findAll()).thenReturn(List.of(arena(1L)));
        when(repository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(2L);
            return saved;
        });

        service.getAllArenas();
        CreateArenaRequest request = new CreateArenaRequest();
        request.setName("New Turf");
        request.setAddress("MG Road");
        request.setCity("Lucknow");
        request.setLatitude(26.85);
        request.setLongitude(80.91);
        request.setOpenTime("06:00");
        request.setCloseTime("22:00");
        request.setPricePerHour(600.0);
        request.setSport(Arena.Sport.FOOTBALL);
        service.createArena(request, 10L, "ARENA_OWNER");
        service.getAllArenas();

        verify(repository, times(2)).findAll();
    }

    @Test
    @DisplayName("Update and delete evict the cache")
    void updateAndDelete_evictCache() {
        startContext(new ConcurrentMapCacheManager(CacheConfig.ARENAS_CACHE));
        when(repository.findAll()).thenReturn(List.of(arena(1L)));
        when(repository.findById(1L)).thenReturn(Optional.of(arena(1L)));
        when(repository.save(any(Arena.class))).thenAnswer(inv -> inv.getArgument(0));

        service.getAllArenas();                       // DB read 1, cached
        UpdateArenaRequest update = new UpdateArenaRequest();
        update.setPricePerHour(700.0);
        service.updateArena(1L, update, 10L);         // evict
        service.getAllArenas();                       // DB read 2, cached
        service.deleteArena(1L, 10L);                 // evict
        service.getAllArenas();                       // DB read 3

        verify(repository, times(3)).findAll();
    }

    @Test
    @DisplayName("Redis down: every cache operation throws, requests still serve from DB")
    void cacheDown_fallsThroughToDatabase() {
        CacheManager broken = new CacheManager() {
            @Override
            public Cache getCache(String name) {
                return new ConcurrentMapCache(name) {
                    @Override
                    public ValueWrapper get(Object key) {
                        throw new RuntimeException("Redis connection refused");
                    }

                    @Override
                    public <T> T get(Object key, Class<T> type) {
                        throw new RuntimeException("Redis connection refused");
                    }

                    @Override
                    public <T> T get(Object key, Callable<T> valueLoader) {
                        throw new RuntimeException("Redis connection refused");
                    }

                    @Override
                    public void put(Object key, Object value) {
                        throw new RuntimeException("Redis connection refused");
                    }

                    @Override
                    public void evict(Object key) {
                        throw new RuntimeException("Redis connection refused");
                    }

                    @Override
                    public void clear() {
                        throw new RuntimeException("Redis connection refused");
                    }
                };
            }

            @Override
            public java.util.Collection<String> getCacheNames() {
                return List.of(CacheConfig.ARENAS_CACHE);
            }
        };
        startContext(broken);
        when(repository.findAll()).thenReturn(List.of(arena(1L)));
        when(repository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(2L);
            return saved;
        });

        // Read path: get + put both throw -> swallowed, DB result returned.
        assertThat(service.getAllArenas()).hasSize(1);
        assertThat(service.getAllArenas()).hasSize(1);
        verify(repository, times(2)).findAll();

        // Write path: evict-all (clear) throws -> swallowed, create succeeds.
        CreateArenaRequest request = new CreateArenaRequest();
        request.setName("New Turf");
        request.setAddress("MG Road");
        request.setCity("Lucknow");
        request.setLatitude(26.85);
        request.setLongitude(80.91);
        request.setOpenTime("06:00");
        request.setCloseTime("22:00");
        request.setPricePerHour(600.0);
        request.setSport(Arena.Sport.FOOTBALL);
        assertThat(service.createArena(request, 10L, "ARENA_OWNER").getId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("Cached value round-trips through the JSON serializer as ArenaResponse list")
    void jsonSerializer_roundTripsArenaList() {
        ArenaResponse response = new ArenaResponse();
        response.setId(1L);
        response.setName("Arena 1");
        response.setCity("Lucknow");
        response.setSport(Arena.Sport.BOTH);
        List<ArenaResponse> value = new ArrayList<>(List.of(response));

        var serializer = CacheConfig.valueSerializer();
        Object restored = serializer.deserialize(serializer.serialize(value));

        assertThat(restored).isInstanceOf(List.class);
        List<?> restoredList = (List<?>) restored;
        assertThat(restoredList).hasSize(1);
        assertThat(restoredList.get(0)).isInstanceOf(ArenaResponse.class);
        assertThat(((ArenaResponse) restoredList.get(0)).getName()).isEqualTo("Arena 1");
        assertThat(((ArenaResponse) restoredList.get(0)).getSport()).isEqualTo(Arena.Sport.BOTH);
    }
}
