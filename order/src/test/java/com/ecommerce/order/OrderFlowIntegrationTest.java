package com.ecommerce.order;

import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEventStatus;
import com.ecommerce.order.clients.ProductServiceClient;
import com.ecommerce.order.clients.UserServiceClient;
import com.ecommerce.order.dtos.ProductResponse;
import com.ecommerce.order.dtos.UserResponse;
import com.ecommerce.order.repositories.CartItemRepository;
import com.ecommerce.order.repositories.OrderRepository;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end test of order-service: HTTP -> Postgres -> Kafka (Avro).
 * Postgres and Kafka run in Docker via Testcontainers; product/user services are mocked;
 * Schema Registry is Confluent's in-memory mock (same scope as in src/test/resources/application.yml).
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderFlowIntegrationTest {

    private static final String TOPIC = "orders.created";
    private static final String SCHEMA_REGISTRY_URL = "mock://order-it";
    private static final String USER_ID = "it-user";

    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");

    // Singleton containers: started once, removed by Testcontainers' Ryuk after the JVM exits.
    // (With @Container they'd stop before the cached Spring context closes, leaving the
    // Kafka producer hanging on shutdown.)
    static {
        postgres.start(); kafka.start();
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.stream.kafka.binder.brokers", kafka::getBootstrapServers);
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CartItemRepository cartItemRepository;

    @MockitoBean
    private ProductServiceClient productServiceClient;
    @MockitoBean
    private UserServiceClient userServiceClient;

    @Test
    void addToCartThenPlaceOrder_persistsOrderClearsCartAndPublishesEvent() throws Exception {
        when(productServiceClient.getProductDetails("1")).thenReturn(product(1L, "1500.00"));
        when(productServiceClient.getProductDetails("2")).thenReturn(product(2L, "20.00"));
        when(userServiceClient.getUserDetails(USER_ID)).thenReturn(new UserResponse());

        mockMvc.perform(post("/api/cart").header("X-User-ID", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"1\",\"quantity\":2}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/cart").header("X-User-ID", USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"2\",\"quantity\":3}"))
                .andExpect(status().isCreated());

        // 2 x 1500 + 3 x 20 = 3060
        mockMvc.perform(post("/api/orders").header("X-User-ID", USER_ID))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.totalAmount").value(3060.00))
                .andExpect(jsonPath("$.items.length()").value(2));

        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(cartItemRepository.findByUserId(USER_ID)).isEmpty();

        ConsumerRecord<String, OrderCreatedEvent> record = pollOneRecord(TOPIC, Duration.ofSeconds(20));
        OrderCreatedEvent event = record.value();
        assertThat(record.key()).isEqualTo(String.valueOf(event.getOrderId()));
        assertThat(event.getUserId()).isEqualTo(USER_ID);
        assertThat(event.getStatus()).isEqualTo(OrderEventStatus.CONFIRMED);
        assertThat(event.getTotalAmount()).isEqualByComparingTo("3060.00");
        assertThat(event.getItems()).hasSize(2);
        assertThat(event.getItems().get(0).getSubTotal()).isEqualByComparingTo("3000.00");
        assertThat(event.getEventId()).isNotBlank();
    }

    @Test
    void placeOrder_withEmptyCart_returnsBadRequest() throws Exception {
        mockMvc.perform(post("/api/orders").header("X-User-ID", "nobody"))
                .andExpect(status().isBadRequest());
    }

    private static ConsumerRecord<String, OrderCreatedEvent> pollOneRecord(String topic, Duration timeout) {
        Map<String, Object> props = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class,
                KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG, SCHEMA_REGISTRY_URL,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
        try (KafkaConsumer<String, OrderCreatedEvent> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            Instant deadline = Instant.now().plus(timeout);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, OrderCreatedEvent> record : consumer.poll(Duration.ofMillis(500))) {
                    return record;
                }
            }
        }
        throw new AssertionError("No message received on topic " + topic + " within " + timeout);
    }

    private static ProductResponse product(Long id, String price) {
        ProductResponse p = new ProductResponse();
        p.setId(id);
        p.setPrice(new BigDecimal(price));
        p.setStockQuantity(100);
        p.setActive(true);
        return p;
    }
}
