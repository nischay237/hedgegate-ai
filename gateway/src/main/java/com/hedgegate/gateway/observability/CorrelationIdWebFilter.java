package com.hedgegate.gateway.observability;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdWebFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = CorrelationContext.resolveOrGenerate(
                exchange.getRequest().getHeaders().getFirst(CorrelationContext.REQUEST_ID_HEADER));
        String correlationId = CorrelationContext.resolveOrGenerate(
                exchange.getRequest().getHeaders().getFirst(CorrelationContext.CORRELATION_ID_HEADER));

        exchange.getAttributes().put(CorrelationContext.REQUEST_ID_ATTR, requestId);
        exchange.getAttributes().put(CorrelationContext.CORRELATION_ID_ATTR, correlationId);

        exchange.getResponse().getHeaders().set(CorrelationContext.REQUEST_ID_HEADER, requestId);
        exchange.getResponse().getHeaders().set(CorrelationContext.CORRELATION_ID_HEADER, correlationId);

        return chain.filter(exchange)
                .contextWrite(ctx -> ctx
                        .put(CorrelationContext.REQUEST_ID_ATTR, requestId)
                        .put(CorrelationContext.CORRELATION_ID_ATTR, correlationId));
    }
}
