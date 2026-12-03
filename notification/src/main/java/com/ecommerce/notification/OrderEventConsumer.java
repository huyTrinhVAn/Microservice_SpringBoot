package com.ecommerce.notification;

import com.ecommerce.events.OrderCreatedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;

@Service
@Slf4j
public class OrderEventConsumer {

    /**
     * Bound to topic 'orders.created' (binding orderCreated-in-0).
     * Payload is deserialized from Avro by KafkaAvroDeserializer using the schema from Schema Registry.
     */
    @Bean
    public Consumer<OrderCreatedEvent> orderCreated() {
        return event -> {
            log.info("Received order created event for order: {}", event.getOrderId());
            log.info("Received order created event for user id: {}", event.getUserId());
            log.info("Order {} total {} with {} item(s), status {}, eventId {}",
                    event.getOrderId(), event.getTotalAmount(), event.getItems().size(),
                    event.getStatus(), event.getEventId());
            // TODO: send email / push notification
        };
    }
}
