package com.ecommerce.enrichment.kafka;

import com.ecommerce.enrichment.EnrichmentMetrics;
import com.ecommerce.enrichment.OrderEnricher;
import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEnrichedEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class OrderCreatedListener {

    private static final Logger log = LoggerFactory.getLogger(OrderCreatedListener.class);

    private final OrderEnricher enricher;
    private final EnrichmentMetrics metrics;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final String outputTopic;

    public OrderCreatedListener(OrderEnricher enricher,
                                EnrichmentMetrics metrics,
                                KafkaTemplate<String, Object> kafkaTemplate,
                                @Value("${enrichment.topics.output}") String outputTopic) {
        this.enricher = enricher;
        this.metrics = metrics;
        this.kafkaTemplate = kafkaTemplate;
        this.outputTopic = outputTopic;
    }

    /**
     * Any exception thrown here is handled by the container's DefaultErrorHandler (see KafkaErrorHandlingConfig):
     * retried with back-off if transient, otherwise (or once retries are exhausted) published to the DLT.
     * The offset is only committed after the enriched event has been written, so nothing is lost.
     */
    @KafkaListener(topics = "${enrichment.topics.input}")
    public void onOrderCreated(ConsumerRecord<String, OrderCreatedEvent> record) {
        OrderCreatedEvent event = record.value();
        log.info("Enriching order {} (partition {}, offset {})", event.getOrderId(), record.partition(), record.offset());

        OrderEnrichedEvent enriched = metrics.timeEnrichment(() -> enrichAndPublish(event));
        log.info("Published enriched order {} to {} for customer {}",
                enriched.getOrderId(), outputTopic, enriched.getCustomer().getEmail());
    }

    private OrderEnrichedEvent enrichAndPublish(OrderCreatedEvent event) {
        OrderEnrichedEvent enriched = enricher.enrich(event);
        try {
            // Block until the broker acknowledges, so a failed send is retried instead of silently dropped.
            kafkaTemplate.send(outputTopic, String.valueOf(enriched.getOrderId()), enriched).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing order " + enriched.getOrderId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Failed to publish enriched order " + enriched.getOrderId(), e);
        }
        return enriched;
    }
}
