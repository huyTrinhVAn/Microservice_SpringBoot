package com.ecommerce.order.clients;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

import java.util.Optional;

/**
 * HTTP clients for the services order-service depends on.
 *
 * <ul>
 *   <li>Docker Compose (default): base URLs are Eureka service ids and requests go through
 *       Spring Cloud LoadBalancer ({@code clients.load-balanced=true}).</li>
 *   <li>Kubernetes: base URLs are Service DNS names (e.g. {@code http://product-service:8081}) and
 *       load balancing is done by the Kubernetes Service, so {@code clients.load-balanced=false}.</li>
 * </ul>
 */
@Configuration
public class ServiceClientsConfig {

    private final boolean loadBalanced;
    private final ObjectProvider<LoadBalancerInterceptor> loadBalancerInterceptor;

    public ServiceClientsConfig(@Value("${clients.load-balanced:true}") boolean loadBalanced,
                                ObjectProvider<LoadBalancerInterceptor> loadBalancerInterceptor) {
        this.loadBalanced = loadBalanced;
        this.loadBalancerInterceptor = loadBalancerInterceptor;
    }

    @Bean
    public ProductServiceClient productServiceClient(
            @Value("${clients.product-service.url:http://product-service}") String baseUrl) {
        return createClient(ProductServiceClient.class, baseUrl);
    }

    @Bean
    public UserServiceClient userServiceClient(
            @Value("${clients.user-service.url:http://user-service}") String baseUrl) {
        return createClient(UserServiceClient.class, baseUrl);
    }

    private <T> T createClient(Class<T> type, String baseUrl) {
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl)
                // 4xx (e.g. product/user not found) -> empty body -> null, handled by the caller
                .defaultStatusHandler(HttpStatusCode::is4xxClientError, (request, response) -> Optional.empty());
        if (loadBalanced) {
            builder.requestInterceptor(loadBalancerInterceptor.getObject());
        }
        RestClientAdapter adapter = RestClientAdapter.create(builder.build());
        return HttpServiceProxyFactory.builderFor(adapter).build().createClient(type);
    }
}
