package com.arenafinder.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

class SecurityHeadersFilterTest {
    @Test
    void setsHeadersOnCommit() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenAnswer(inv -> {
            ServerWebExchangeHolder.exchange = inv.getArgument(0);
            return ServerWebExchangeHolder.exchange.getResponse().setComplete();
        });
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/arenas").build());
        new SecurityHeadersFilter().filter(exchange, chain).block();
        var h = exchange.getResponse().getHeaders();
        assertThat(h.getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(h.getFirst("X-Frame-Options")).isEqualTo("DENY");
        assertThat(h.getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(h.getFirst("Content-Security-Policy")).contains("default-src 'none'");
    }
    static class ServerWebExchangeHolder {
        static org.springframework.web.server.ServerWebExchange exchange;
    }
}
