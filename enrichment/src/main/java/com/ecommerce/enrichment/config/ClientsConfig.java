package com.ecommerce.enrichment.config;

import com.ecommerce.enrichment.client.ProductClient;
import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import com.ecommerce.enrichment.client.UserClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

import java.time.Duration;

/**
 * HTTP clients for reference data. Error classification drives the Kafka retry policy:
 * <ul>
 *   <li>4xx (e.g. product not found) -> {@link ReferenceDataNotFoundException}: not retried</li>
 *   <li>5xx -> HttpServerErrorException, timeouts / connection refused -> ResourceAccessException: retried</li>
 * </ul>
 * Base URLs are plain DNS names (Docker Compose service / Kubernetes Service), no Eureka needed.
 */
@Configuration
public class ClientsConfig {

    @Bean
    ProductClient productClient(@Value("${clients.product-service.url}") String baseUrl) {
        return create(ProductClient.class, baseUrl, "product");
    }

    @Bean
    UserClient userClient(@Value("${clients.user-service.url}") String baseUrl) {
        return create(UserClient.class, baseUrl, "user");
    }

    private static <T> T create(Class<T> type, String baseUrl, String what) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(2));
        requestFactory.setReadTimeout(Duration.ofSeconds(5));

        RestClient restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .defaultStatusHandler(HttpStatusCode::is4xxClientError, (request, response) -> {
                    throw new ReferenceDataNotFoundException(
                            what + " lookup failed with " + response.getStatusCode() + ": " + request.getURI());
                })
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(restClient)).build().createClient(type);
    }
}
