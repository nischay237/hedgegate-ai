package com.hedgegate.gateway.config;

import com.hedgegate.gateway.observability.CorrelationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.config.CorsRegistry;
import org.springframework.web.reactive.config.WebFluxConfigurer;

@Configuration
public class WebFluxCorsConfig implements WebFluxConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns("http://localhost:*", "http://127.0.0.1:*", "https://nischaysrivastava.com")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders(
                        CorrelationContext.REQUEST_ID_HEADER,
                        CorrelationContext.CORRELATION_ID_HEADER,
                        CorrelationContext.HEDGEGATE_PROVIDER_HEADER,
                        CorrelationContext.HEDGEGATE_HEDGED_HEADER
                )
                .maxAge(3600);
    }
}
