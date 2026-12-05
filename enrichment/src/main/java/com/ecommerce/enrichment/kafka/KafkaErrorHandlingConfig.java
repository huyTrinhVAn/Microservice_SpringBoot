package com.ecommerce.enrichment.kafka;

import com.ecommerce.enrichment.EnrichmentMetrics;
import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.util.backoff.FixedBackOff;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Retry + dead-letter policy for the enrichment consumer.
 *
 * <pre>
 *  transient error (5xx, timeout)  --> retry with exponential back-off --> still failing --> DLT
 *  permanent error (4xx / missing) --> DLT immediately (no pointless retries)
 *  poison pill (not valid Avro)    --> DLT immediately with the original bytes (consumer is not blocked)
 *  Schema Registry unreachable     --> long back-off (minutes), reading or writing: the record is fine
 * </pre>
 *
 * Records in the DLT keep their key and carry headers such as {@code kafka_dlt-exception-message},
 * {@code kafka_dlt-original-topic} and {@code kafka_dlt-original-offset}, so they can be inspected and replayed.
 */
@Configuration
public class KafkaErrorHandlingConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaErrorHandlingConfig.class);

    @Bean
    NewTopic enrichedTopic(@Value("${enrichment.topics.output}") String name) {
        return TopicBuilder.name(name).partitions(3).replicas(1).build();
    }

    @Bean
    NewTopic deadLetterTopic(@Value("${enrichment.topics.dlt}") String name) {
        return TopicBuilder.name(name).partitions(1).replicas(1).build();
    }

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, Object> avroTemplate,
                                         EnrichmentMetrics metrics,
                                         KafkaProperties kafkaProperties,
                                         @Value("${enrichment.topics.dlt}") String dltTopic,
                                         @Value("${enrichment.retry.max-retries}") int maxRetries,
                                         @Value("${enrichment.retry.initial-interval}") long initialIntervalMs,
                                         @Value("${enrichment.retry.multiplier}") double multiplier,
                                         @Value("${enrichment.retry.max-interval}") long maxIntervalMs) {
        // Poison pills arrive as raw byte[] (they never deserialized), valid records as Avro objects:
        // pick the template by value type.
        Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
        templates.put(byte[].class, bytesTemplate(kafkaProperties));
        templates.put(Object.class, avroTemplate);

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(templates,
                // partition -1: let Kafka choose, the DLT doesn't need to mirror the source partitions
                (record, ex) -> new TopicPartition(dltTopic, -1));

        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(maxRetries);
        backOff.setInitialInterval(initialIntervalMs);
        backOff.setMultiplier(multiplier);
        backOff.setMaxInterval(maxIntervalMs);

        // Registry outages can last minutes (e.g. a pod restart): 2s, 4s, ... capped at 30s, ~5 min in total.
        ExponentialBackOffWithMaxRetries registryBackOff = new ExponentialBackOffWithMaxRetries(12);
        registryBackOff.setInitialInterval(2_000);
        registryBackOff.setMultiplier(2.0);
        registryBackOff.setMaxInterval(30_000);

        // Count every dead-lettered record by reason before publishing it to the DLT
        DefaultErrorHandler handler = new DefaultErrorHandler((record, ex) -> {
            metrics.deadLettered(FailureClassifier.deadLetterReason(ex));
            recoverer.accept(record, ex);
        }, backOff);
        handler.addNotRetryableExceptions(ReferenceDataNotFoundException.class);
        // Spring Kafka treats every DeserializationException as fatal; decide per cause instead (see FailureClassifier).
        handler.removeClassification(DeserializationException.class);
        handler.setBackOffFunction((record, ex) -> {
            if (FailureClassifier.isSchemaRegistryUnavailable(ex)) {
                return registryBackOff;               // registry down: the record is fine, keep retrying
            }
            if (FailureClassifier.isDeserializationFailure(ex)) {
                return new FixedBackOff(0, 0);        // real poison pill: no retries, straight to the DLT
            }
            return null;                              // anything else: the default back-off above
        });
        handler.setRetryListeners((record, ex, attempt) -> {
            Throwable root = NestedExceptionUtils.getMostSpecificCause(ex);
            metrics.failedAttempt(root.getClass().getSimpleName());
            log.warn("Enrichment attempt {} failed for key {}: {}", attempt, record.key(), root.toString());
        });
        return handler;
    }

    private static KafkaTemplate<String, byte[]> bytesTemplate(KafkaProperties kafkaProperties) {
        Map<String, Object> props = kafkaProperties.buildProducerProperties();
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(props, new StringSerializer(), new ByteArraySerializer()));
    }
}
