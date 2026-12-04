package com.ecommerce.enrichment;

import com.ecommerce.enrichment.client.CustomerDetails;
import com.ecommerce.enrichment.client.ProductClient;
import com.ecommerce.enrichment.client.ProductDetails;
import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import com.ecommerce.enrichment.client.UserClient;
import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEnrichedEvent;
import com.ecommerce.events.OrderEnrichedStatus;
import com.ecommerce.events.OrderEventItem;
import com.ecommerce.events.OrderEventStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OrderEnricherTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    private final ProductClient productClient = mock(ProductClient.class);
    private final UserClient userClient = mock(UserClient.class);
    private OrderEnricher enricher;

    @BeforeEach
    void setUp() {
        enricher = new OrderEnricher(productClient, userClient, Clock.fixed(NOW, ZoneOffset.UTC));
        when(userClient.getUser("u1")).thenReturn(new CustomerDetails("u1", "Alice", "Nguyen", "alice@example.com"));
        when(productClient.getProduct("1")).thenReturn(new ProductDetails(1L, "Laptop", "Electronics"));
        when(productClient.getProduct("2")).thenReturn(new ProductDetails(2L, "Mouse", "Accessories"));
    }

    @Test
    void enrich_addsCustomerAndProductDetails_andKeepsOrderData() {
        OrderCreatedEvent source = order("u1", item("1", 2, "1500.00"), item("2", 3, "20.00"));

        OrderEnrichedEvent enriched = enricher.enrich(source);

        assertThat(enriched.getOrderId()).isEqualTo(42L);
        assertThat(enriched.getSourceEventId()).isEqualTo(source.getEventId());
        assertThat(enriched.getEventId()).isNotBlank().isNotEqualTo(source.getEventId());
        assertThat(enriched.getStatus()).isEqualTo(OrderEnrichedStatus.CONFIRMED);
        assertThat(enriched.getCustomer().getEmail()).isEqualTo("alice@example.com");
        assertThat(enriched.getCustomer().getFirstName()).isEqualTo("Alice");
        assertThat(enriched.getItems()).extracting("productName", "category", "quantity")
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Laptop", "Electronics", 2),
                        org.assertj.core.groups.Tuple.tuple("Mouse", "Accessories", 3));
        assertThat(enriched.getTotalAmount()).isEqualByComparingTo("3060.00");
        assertThat(enriched.getCreatedAt()).isEqualTo(source.getCreatedAt());
        assertThat(enriched.getEnrichedAt()).isEqualTo(NOW);
    }

    @Test
    void enrich_looksUpEachDistinctProductOnlyOnce() {
        enricher.enrich(order("u1", item("1", 1, "1500.00"), item("1", 1, "1500.00"), item("2", 1, "20.00")));

        verify(productClient, times(1)).getProduct("1");
        verify(productClient, times(1)).getProduct("2");
    }

    @Test
    void enrich_unknownUser_isPermanentFailure() {
        when(userClient.getUser("ghost")).thenReturn(null);

        assertThatThrownBy(() -> enricher.enrich(order("ghost", item("1", 1, "1500.00"))))
                .isInstanceOf(ReferenceDataNotFoundException.class)
                .hasMessageContaining("user ghost");
    }

    @Test
    void enrich_unknownProduct_isPermanentFailure() {
        when(productClient.getProduct("999")).thenReturn(null);

        assertThatThrownBy(() -> enricher.enrich(order("u1", item("999", 1, "5.00"))))
                .isInstanceOf(ReferenceDataNotFoundException.class)
                .hasMessageContaining("product 999");
    }

    private static OrderCreatedEvent order(String userId, OrderEventItem... items) {
        BigDecimal total = List.of(items).stream().map(OrderEventItem::getSubTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        return OrderCreatedEvent.newBuilder()
                .setEventId("src-event-1")
                .setOrderId(42L)
                .setUserId(userId)
                .setStatus(OrderEventStatus.CONFIRMED)
                .setItems(List.of(items))
                .setTotalAmount(total)
                .setCreatedAt(Instant.parse("2026-06-01T11:59:00Z"))
                .build();
    }

    private static OrderEventItem item(String productId, int quantity, String price) {
        BigDecimal p = new BigDecimal(price);
        return OrderEventItem.newBuilder()
                .setProductId(productId)
                .setQuantity(quantity)
                .setPrice(p)
                .setSubTotal(p.multiply(BigDecimal.valueOf(quantity)))
                .build();
    }
}
