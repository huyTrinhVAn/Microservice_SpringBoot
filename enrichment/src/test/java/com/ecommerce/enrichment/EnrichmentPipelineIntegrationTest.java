package com.ecommerce.enrichment;

import com.ecommerce.enrichment.client.CustomerDetails;
import com.ecommerce.enrichment.client.ProductClient;
import com.ecommerce.enrichment.client.ProductDetails;
import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import com.ecommerce.enrichment.client.UserClient;
import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEnrichedEvent;
import com.ecommerce.events.OrderEventItem;
import com.ecommerce.events.OrderEventStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.testcontainers.kafka.KafkaContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The whole enrichment pipeline against a real Kafka broker (Testcontainers):
 * orders.created -> enrichment -> orders.enriched, with retries and the dead-letter topic.
 * product-service / user-service are mocked; Schema Registry is Confluent's in-memory mock.
 */
@SpringBootTest
class EnrichmentPipelineIntegrationTest {

    private static final String INPUT = "orders.created";
    private static final String OUTPUT = "orders.enriched";
    private static final String DLT = "orders.created.DLT";
    private static final String SCHEMA_REGISTRY_URL = "mock://enrichment-it";

    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");

    // Singleton container (see order-service tests): stays up until the JVM exits.
    static {
        kafka.start();
        // Create the input topic up front: relying on auto-creation on first send made tests flaky on a busy machine.
        try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(INPUT, 1, (short) 1))).all().get();
        } catch (Exception e) {
            throw new IllegalStateException("Could not create topic " + INPUT, e);
        }
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private KafkaListenerEndpointRegistry listenerRegistry;

    /** Don't publish before the app's consumer owns the partition (slow on a busy machine). */
    @BeforeEach
    void waitForConsumerAssignment() {
        listenerRegistry.getListenerContainers()
                .forEach(container -> ContainerTestUtils.waitForAssignment(container, 1));
    }

    @MockitoBean
    private ProductClient productClient;
    @MockitoBean
    private UserClient userClient;

    @Test
    void validOrder_isEnrichedAndPublishedToOutputTopic() {
        long orderId = 1001;
        when(userClient.getUser("alice")).thenReturn(new CustomerDetails("alice", "Alice", "Nguyen", "alice@example.com"));
        when(productClient.getProduct("1")).thenReturn(new ProductDetails(1L, "Laptop", "Electronics"));

        publish(order(orderId, "alice", "1"));

        ConsumerRecord<String, Object> out = awaitRecord(OUTPUT, String.valueOf(orderId), avroConsumerProps());
        OrderEnrichedEvent enriched = (OrderEnrichedEvent) out.value();
        assertThat(enriched.getCustomer().getEmail()).isEqualTo("alice@example.com");
        assertThat(enriched.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getProductName()).isEqualTo("Laptop");
            assertThat(item.getCategory()).isEqualTo("Electronics");
        });
        assertThat(enriched.getTotalAmount()).isEqualByComparingTo("3000.00");
        assertThat(meterRegistry.get("enrichment.events").counter().count()).isGreaterThanOrEqualTo(1);
        assertThat(meterRegistry.get("enrichment.duration").timer().count()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void unknownProduct_goesStraightToDeadLetterTopic_withoutRetries() {
        long orderId = 1002;
        when(userClient.getUser("bob")).thenReturn(new CustomerDetails("bob", "Bob", "Tran", "bob@example.com"));
        when(productClient.getProduct("404")).thenThrow(new ReferenceDataNotFoundException("product 404 not found"));

        publish(order(orderId, "bob", "404"));

        ConsumerRecord<String, Object> dead = awaitRecord(DLT, String.valueOf(orderId), bytesConsumerProps());
        assertThat(header(dead, "kafka_dlt-exception-message")).contains("product 404 not found");
        assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(INPUT);
        verify(productClient, times(1)).getProduct("404");   // permanent error: no retries
        assertThat(deadLettered("not_found")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void transientFailure_isRetried_andThenSucceeds() {
        long orderId = 1003;
        when(userClient.getUser("carol"))
                .thenThrow(new ResourceAccessException("connection refused"))
                .thenThrow(new ResourceAccessException("connection refused"))
                .thenReturn(new CustomerDetails("carol", "Carol", "Le", "carol@example.com"));
        when(productClient.getProduct("1")).thenReturn(new ProductDetails(1L, "Laptop", "Electronics"));

        publish(order(orderId, "carol", "1"));

        OrderEnrichedEvent enriched = (OrderEnrichedEvent) awaitRecord(OUTPUT, String.valueOf(orderId), avroConsumerProps()).value();
        assertThat(enriched.getCustomer().getEmail()).isEqualTo("carol@example.com");
        verify(userClient, times(3)).getUser("carol");        // 2 failures + 1 success
        assertThat(meterRegistry.get("enrichment.failed.attempts").tag("cause", "ResourceAccessException").counter().count())
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void transientFailure_thatNeverRecovers_endsInDeadLetterTopic_afterRetries() {
        long orderId = 1004;
        when(userClient.getUser("dave")).thenReturn(new CustomerDetails("dave", "Dave", "Pham", "dave@example.com"));
        when(productClient.getProduct("503"))
                .thenThrow(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "down", null, null, null));

        publish(order(orderId, "dave", "503"));

        ConsumerRecord<String, Object> dead = awaitRecord(DLT, String.valueOf(orderId), bytesConsumerProps());
        // exception-fqcn is the listener wrapper; the root cause is in exception-cause-fqcn
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).contains("HttpServerErrorException");
        verify(productClient, times(4)).getProduct("503");   // 1 attempt + 3 retries
        assertThat(deadLettered("retries_exhausted")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void poisonPill_goesToDeadLetterTopic_andDoesNotBlockTheConsumer() {
        String poisonKey = "poison-" + UUID.randomUUID();
        byte[] garbage = "this is not avro".getBytes(StandardCharsets.UTF_8);
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class))) {
            producer.send(new ProducerRecord<>(INPUT, poisonKey, garbage)).get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        ConsumerRecord<String, Object> dead = awaitRecord(DLT, poisonKey, bytesConsumerProps());
        assertThat((byte[]) dead.value()).isEqualTo(garbage);   // original bytes preserved for inspection
        assertThat(header(dead, "kafka_dlt-exception-fqcn")).contains("DeserializationException");
        assertThat(deadLettered("poison_pill")).isGreaterThanOrEqualTo(1);

        // A valid order published after the poison pill is still processed.
        long orderId = 1005;
        when(userClient.getUser("erin")).thenReturn(new CustomerDetails("erin", "Erin", "Vo", "erin@example.com"));
        when(productClient.getProduct(anyString())).thenReturn(new ProductDetails(1L, "Laptop", "Electronics"));
        publish(order(orderId, "erin", "1"));
        assertThat(awaitRecord(OUTPUT, String.valueOf(orderId), avroConsumerProps()).value()).isNotNull();
    }

    // --- helpers --------------------------------------------------------------------------------

    private static OrderCreatedEvent order(long orderId, String userId, String productId) {
        return OrderCreatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setOrderId(orderId)
                .setUserId(userId)
                .setStatus(OrderEventStatus.CONFIRMED)
                .setItems(List.of(OrderEventItem.newBuilder()
                        .setProductId(productId)
                        .setQuantity(2)
                        .setPrice(new BigDecimal("1500.00"))
                        .setSubTotal(new BigDecimal("3000.00"))
                        .build()))
                .setTotalAmount(new BigDecimal("3000.00"))
                .setCreatedAt(Instant.now())
                .build();
    }

    private static void publish(OrderCreatedEvent event) {
        try (KafkaProducer<String, OrderCreatedEvent> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class,
                KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG, SCHEMA_REGISTRY_URL))) {
            producer.send(new ProducerRecord<>(INPUT, String.valueOf(event.getOrderId()), event)).get();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, Object> avroConsumerProps() {
        return Map.of(
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class,
                KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG, SCHEMA_REGISTRY_URL,
                KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
    }

    private static Map<String, Object> bytesConsumerProps() {
        return Map.of(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
    }

    /** Reads the topic from the beginning with a fresh group until a record with the given key shows up. */
    private static ConsumerRecord<String, Object> awaitRecord(String topic, String key, Map<String, Object> valueProps) {
        Map<String, Object> props = new java.util.HashMap<>(valueProps);
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, Object> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, Object> record : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(record.key())) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("No record with key " + key + " on " + topic);
    }

    private double deadLettered(String reason) {
        return meterRegistry.get("enrichment.dead.lettered").tag("reason", reason).counter().count();
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header header = record.headers().lastHeader(name);
        assertThat(header).as("header %s", name).isNotNull();
        return new String(header.value(), StandardCharsets.UTF_8);
    }
}
