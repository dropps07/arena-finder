package com.arenafinder.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

@DisplayName("Gateway CorrelationIdFilter")
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    private GatewayFilterChain chain() {
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
        return chain;
    }

    @Test
    @DisplayName("Incoming X-Request-Id is forwarded downstream and echoed")
    void incomingId_forwardedAndEchoed() {
        GatewayFilterChain chain = chain();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/arenas")
                        .header("X-Request-Id", "abc-123")
                        .build());

        filter.filter(exchange, chain).block();

        ArgumentCaptor<ServerWebExchange> captor = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        assertThat(captor.getValue().getRequest().getHeaders().getFirst("X-Request-Id"))
                .isEqualTo("abc-123");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Request-Id"))
                .isEqualTo("abc-123");
    }

    @Test
    @DisplayName("Missing ID gets a generated one; unsafe ID is replaced, not forwarded")
    void missingOrUnsafeId_generated() {
        GatewayFilterChain chain = chain();

        MockServerWebExchange noId = MockServerWebExchange.from(
                MockServerHttpRequest.get("/arenas").build());
        filter.filter(noId, chain).block();
        assertThat(noId.getResponse().getHeaders().getFirst("X-Request-Id")).isNotBlank();

        MockServerWebExchange evil = MockServerWebExchange.from(
                MockServerHttpRequest.get("/arenas")
                        .header("X-Request-Id", "x\nFAKE LOG LINE")
                        .build());
        filter.filter(evil, chain).block();
        assertThat(evil.getResponse().getHeaders().getFirst("X-Request-Id"))
                .doesNotContain("FAKE");
    }
}
