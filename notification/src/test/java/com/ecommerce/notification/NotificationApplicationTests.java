package com.ecommerce.notification;

import com.ecommerce.events.Customer;
import com.ecommerce.events.EnrichedOrderItem;
import com.ecommerce.events.OrderEnrichedEvent;
import com.ecommerce.events.OrderEnrichedStatus;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Publishes an Avro order-enriched event to a real Kafka broker (Testcontainers)
 * and verifies the notification consumer receives and deserializes it.
 * Schema Registry is Confluent's in-memory mock, shared by producer and consumer via the same scope.
 */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class NotificationApplicationTests {

    private static final String TOPIC = "orders.enriched";
    private static final String SCHEMA_REGISTRY_URL = "mock://notification-it";

    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");

    // Singleton containers: started once, removed by Testcontainers' Ryuk after the JVM exits.
    // (With @Container they'd stop before the cached Spring context closes, leaving the
    // Kafka producer hanging on shutdown.)
    static {
        kafka.start();
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.stream.kafka.binder.brokers", kafka::getBootstrapServers);
        // Read from the beginning so the test doesn't race the consumer's partition assignment.
        registry.add("spring.cloud.stream.kafka.bindings.orderEnriched-in-0.consumer.start-offset", () -> "earliest");
        registry.add("spring.cloud.stream.kafka.bindings.orderEnriched-in-0.consumer.configuration.schema.registry.url",
                () -> SCHEMA_REGISTRY_URL);
    }

    @Test
    void consumesOrderEnrichedEventFromKafka(CapturedOutput output) throws Exception {
        OrderEnrichedEvent event = OrderEnrichedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setSourceEventId(UUID.randomUUID().toString())
                .setOrderId(123L)
                .setStatus(OrderEnrichedStatus.CONFIRMED)
                .setCustomer(Customer.newBuilder()
                        .setUserId("user-abc")
                        .setFirstName("Alice")
                        .setLastName("Nguyen")
                        .setEmail("alice@example.com")
                        .build())
                .setItems(List.of(EnrichedOrderItem.newBuilder()
                        .setProductId("1")
                        .setProductName("Laptop")
                        .setCategory("Electronics")
                        .setQuantity(2)
                        .setPrice(new BigDecimal("1500.00"))
                        .setSubTotal(new BigDecimal("3000.00"))
                        .build()))
                .setTotalAmount(new BigDecimal("3000.00"))
                .setCreatedAt(Instant.parse("2026-01-01T10:00:00Z"))
                .setEnrichedAt(Instant.parse("2026-01-01T10:00:01Z"))
                .build();

        Map<String, Object> props = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG, SCHEMA_REGISTRY_URL);
        try (KafkaProducer<String, OrderEnrichedEvent> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>(TOPIC, "123", event)).get();
        }

        String expected = "Sending order confirmation to alice@example.com (Alice Nguyen): order 123 [2 x Laptop] total 3000.00";
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (!output.getOut().contains(expected) && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }
        assertThat(output.getOut()).contains(expected);
    }
}
