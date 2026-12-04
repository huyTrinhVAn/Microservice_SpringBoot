package com.ecommerce.enrichment;

import com.ecommerce.enrichment.client.CustomerDetails;
import com.ecommerce.enrichment.client.ProductClient;
import com.ecommerce.enrichment.client.ProductDetails;
import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import com.ecommerce.enrichment.client.UserClient;
import com.ecommerce.events.Customer;
import com.ecommerce.events.EnrichedOrderItem;
import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEnrichedEvent;
import com.ecommerce.events.OrderEnrichedStatus;
import com.ecommerce.events.OrderEventItem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pure enrichment logic: OrderCreatedEvent + reference data -> OrderEnrichedEvent.
 * Kafka concerns (retries, dead-lettering) live in the listener / error handler, not here.
 */
@Component
public class OrderEnricher {

    private final ProductClient productClient;
    private final UserClient userClient;
    private final Clock clock;

    @Autowired
    public OrderEnricher(ProductClient productClient, UserClient userClient) {
        this(productClient, userClient, Clock.systemUTC());
    }

    OrderEnricher(ProductClient productClient, UserClient userClient, Clock clock) {
        this.productClient = productClient;
        this.userClient = userClient;
        this.clock = clock;
    }

    public OrderEnrichedEvent enrich(OrderCreatedEvent event) {
        CustomerDetails customer = require(userClient.getUser(event.getUserId()), "user " + event.getUserId());

        // Look each distinct product up once, even if it appears in several lines
        Map<String, ProductDetails> products = new HashMap<>();
        List<EnrichedOrderItem> items = event.getItems().stream()
                .map(item -> toEnrichedItem(item, products.computeIfAbsent(item.getProductId(), this::loadProduct)))
                .toList();

        return OrderEnrichedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setSourceEventId(event.getEventId())
                .setOrderId(event.getOrderId())
                .setStatus(OrderEnrichedStatus.valueOf(event.getStatus().name()))
                .setCustomer(Customer.newBuilder()
                        .setUserId(event.getUserId())
                        .setFirstName(customer.firstName())
                        .setLastName(customer.lastName())
                        .setEmail(customer.email())
                        .build())
                .setItems(items)
                .setTotalAmount(event.getTotalAmount())
                .setCreatedAt(event.getCreatedAt())
                .setEnrichedAt(Instant.now(clock))
                .build();
    }

    private ProductDetails loadProduct(String productId) {
        return require(productClient.getProduct(productId), "product " + productId);
    }

    private static EnrichedOrderItem toEnrichedItem(OrderEventItem item, ProductDetails product) {
        return EnrichedOrderItem.newBuilder()
                .setProductId(item.getProductId())
                .setProductName(product.name())
                .setCategory(product.category())
                .setQuantity(item.getQuantity())
                .setPrice(item.getPrice())
                .setSubTotal(item.getSubTotal())
                .build();
    }

    private static <T> T require(T value, String what) {
        if (value == null) {
            throw new ReferenceDataNotFoundException(what + " not found");
        }
        return value;
    }
}
