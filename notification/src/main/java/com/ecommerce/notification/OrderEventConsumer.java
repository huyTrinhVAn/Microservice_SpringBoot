package com.ecommerce.notification;

import com.ecommerce.events.EnrichedOrderItem;
import com.ecommerce.events.OrderEnrichedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
@Slf4j
public class OrderEventConsumer {

    /**
     * Downstream consumer of the enrichment pipeline: bound to topic 'orders.enriched' (binding orderEnriched-in-0).
     * The event already carries customer and product details, so no extra lookups are needed to notify the customer.
     */
    @Bean
    public Consumer<OrderEnrichedEvent> orderEnriched() {
        return event -> {
            String lines = event.getItems().stream()
                    .map(OrderEventConsumer::describe)
                    .collect(Collectors.joining(", "));
            log.info("Sending order confirmation to {} ({} {}): order {} [{}] total {}",
                    event.getCustomer().getEmail(),
                    event.getCustomer().getFirstName(), event.getCustomer().getLastName(),
                    event.getOrderId(), lines, event.getTotalAmount());
            // TODO: send the email / push notification
        };
    }

    private static String describe(EnrichedOrderItem item) {
        return item.getQuantity() + " x " + item.getProductName();
    }
}
