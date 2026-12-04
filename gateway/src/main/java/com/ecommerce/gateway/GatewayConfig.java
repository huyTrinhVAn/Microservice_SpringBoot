package com.ecommerce.gateway;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Routes to the backend services.
 *
 * <p>Docker Compose (default): {@code lb://SERVICE-ID} URIs resolved through Eureka.
 * Kubernetes: plain Service DNS URIs (e.g. {@code http://product-service:8081}); the Kubernetes
 * Service load-balances across ready pods. The Eureka dashboard routes are only added when
 * {@code gateway.routes.eureka-uri} is set.
 */
@Configuration
public class GatewayConfig {

    @Bean
    public RouteLocator customRouteLocator(
            RouteLocatorBuilder builder,
            @Value("${gateway.routes.product-uri:lb://PRODUCT-SERVICE}") String productUri,
            @Value("${gateway.routes.user-uri:lb://USER-SERVICE}") String userUri,
            @Value("${gateway.routes.order-uri:lb://ORDER-SERVICE}") String orderUri,
            @Value("${gateway.routes.eureka-uri:http://localhost:8761}") String eurekaUri) {

        RouteLocatorBuilder.Builder routes = builder.routes()

                // Product Service
                .route("product-service", r -> r
                        .path("/api/products", "/api/products/**")
                        .filters(f -> f.circuitBreaker(config -> config
                                .setName("ecomBreaker")
                                .setFallbackUri("forward:/fallback/products")))
                        .uri(productUri))

                // User Service
                .route("user-service", r -> r
                        .path("/api/users", "/api/users/**")
                        .uri(userUri))

                // Order Service
                .route("order-service", r -> r
                        .path("/api/orders", "/api/orders/**", "/api/cart", "/api/cart/**")
                        .uri(orderUri));

        if (StringUtils.hasText(eurekaUri)) {
            routes
                    // Eureka Dashboard
                    .route("eureka-server", r -> r
                            .path("/eureka/main")
                            .filters(f -> f.setPath("/"))
                            .uri(eurekaUri))
                    // Eureka Static Resources
                    .route("eureka-server-static", r -> r
                            .path("/eureka/**")
                            .uri(eurekaUri));
        }
        return routes.build();
    }
}
