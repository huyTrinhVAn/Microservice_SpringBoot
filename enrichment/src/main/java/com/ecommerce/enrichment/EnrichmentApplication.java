package com.ecommerce.enrichment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ingest -> enrich -> distribute:
 * consumes {@code OrderCreatedEvent} from {@code orders.created}, adds customer and product details
 * from user-service / product-service, and publishes {@code OrderEnrichedEvent} to {@code orders.enriched}.
 * Failed records go to the dead-letter topic {@code orders.created.DLT}.
 */
@SpringBootApplication
public class EnrichmentApplication {
    public static void main(String[] args) {
        SpringApplication.run(EnrichmentApplication.class, args);
    }
}
