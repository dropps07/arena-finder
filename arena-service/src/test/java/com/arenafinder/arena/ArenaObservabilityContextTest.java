package com.arenafinder.arena;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.arenafinder.arena.model.Arena;
import com.arenafinder.arena.repository.ArenaRepository;

/**
 * Full-context proof of the fault-tolerance claim: the app starts and
 * serves arena search with Redis ABSENT (nothing listens on the
 * configured port), health probes report UP (the optional cache must
 * not drag health down), metrics are exposed, and the correlation ID
 * is echoed. H2 stands in for Postgres; production config is
 * unchanged apart from the cache/observability settings under test.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:arena-obs;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.defer-datasource-initialization=false",
        "spring.sql.init.mode=never",
        // Redis cache ON, pointed at a port where nothing listens.
        "spring.cache.type=redis",
        "spring.data.redis.host=localhost",
        "spring.data.redis.port=6390",
        "spring.data.redis.timeout=300ms",
        "spring.data.redis.connect-timeout=300ms"
})
@AutoConfigureMockMvc
@DisplayName("Arena service with Redis absent")
class ArenaObservabilityContextTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ArenaRepository arenaRepository;

    @BeforeEach
    void seed() {
        arenaRepository.deleteAll();
        arenaRepository.save(Arena.builder()
                .name("Test Turf").address("MG Road").city("Lucknow")
                .latitude(26.85).longitude(80.91)
                .openTime("06:00").closeTime("22:00")
                .pricePerHour(500.0).sport(Arena.Sport.FOOTBALL)
                .ownerId(10L)
                .build());
    }

    @Test
    @DisplayName("Arena search serves from DB when Redis is down, with correlation ID echoed")
    void arenas_redisDown_stillServes() throws Exception {
        mockMvc.perform(get("/arenas").header("X-Request-Id", "test-request-123"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "test-request-123"))
                .andExpect(jsonPath("$[0].name").value("Test Turf"));
    }

    @Test
    @DisplayName("Health, liveness and readiness are UP despite Redis being down")
    void healthProbes_up() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    @DisplayName("Metrics endpoint is exposed")
    void metrics_exposed() throws Exception {
        mockMvc.perform(get("/arenas")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("http.server.requests")));
    }
}
