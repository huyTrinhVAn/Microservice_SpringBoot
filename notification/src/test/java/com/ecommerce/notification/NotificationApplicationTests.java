package com.ecommerce.notification;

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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Publishes an order-created event to a real Kafka broker (Testcontainers)
 * and verifies the notification consumer receives and deserializes it.
 */
@SpringBootTest
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class NotificationApplicationTests {

    private static final String TOPIC = "order.exchange";

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.cloud.stream.kafka.binder.brokers", kafka::getBootstrapServers);
        // Read from the beginning so the test doesn't race the consumer's partition assignment.
        registry.add("spring.cloud.stream.kafka.bindings.orderCreated-in-0.consumer.start-offset", () -> "earliest");
    }

    @Test
    void consumesOrderCreatedEventFromKafka(CapturedOutput output) throws Exception {
        String event = """
                {"orderId":123,"userId":"user-abc","status":"CONFIRMED",
                 "items":[{"id":1,"productId":"1","quantity":2,"price":1500.00,"subTotal":3000.00}],
                 "totalAmount":3000.00,"createdAt":"2026-01-01T10:00:00"}
                """;

        Map<String, Object> props = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, event);
            record.headers().add("contentType", "application/json".getBytes());
            producer.send(record).get();
        }

        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (!output.getOut().contains("Received order created event for order: 123")
                && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }
        assertThat(output.getOut())
                .contains("Received order created event for order: 123")
                .contains("Received order created event for user id: user-abc");
    }
}
