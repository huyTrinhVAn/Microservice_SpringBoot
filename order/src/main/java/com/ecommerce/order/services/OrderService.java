package com.ecommerce.order.services;

import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEventItem;
import com.ecommerce.events.OrderEventStatus;
import com.ecommerce.order.dtos.OrderItemDTO;
import com.ecommerce.order.dtos.OrderResponse;
import com.ecommerce.order.models.CartItem;
import com.ecommerce.order.models.Order;
import com.ecommerce.order.models.OrderItem;
import com.ecommerce.order.models.OrderStatus;
import com.ecommerce.order.repositories.OrderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OrderService {
    private final CartService cartService;
    private final OrderRepository orderRepository;
//    private final RabbitTemplate rabbitTemplate;
//
//    @Value("${rabbitmq.exchange.name}")
//    private String exchangeName;
//
//    @Value("${rabbitmq.routing.key}")
//    private String routingKey;
    private final StreamBridge streamBridge;

    public Optional<OrderResponse> createOrder(String userId) {
        // Validate for cart items
        List<CartItem> cartItems = cartService.getCart(userId);
        if (cartItems.isEmpty()) {
            return Optional.empty();
        }
//        // Validate for user
//
//        Optional<User> userOptional = userRepository.findById(Long.valueOf(userId));
//        if (userOptional.isEmpty()) {
//            return Optional.empty();
//        }
//        User user = userOptional.get();

        // Calculate total price
        BigDecimal totalPrice = cartItems.stream()
                .map(item -> item.getPrice().multiply(BigDecimal.valueOf(item.getQuantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        // Create order
        Order order = new Order();
        order.setUserId(userId);
        order.setStatus(OrderStatus.CONFIRMED);
        order.setTotalAmount(totalPrice);

        List<OrderItem> orderItems = cartItems.stream()
                .map(item -> new OrderItem(
                        null,
                        item.getProductId(),
                        item.getQuantity(),
                        item.getPrice(),
                        order
                ))
                .toList();

        order.setItems(orderItems);
        Order savedOrder = orderRepository.save(order);

        // Clear the cart
        cartService.clearCart(userId);
        // Publish order created event (Avro, keyed by orderId so events of one order stay ordered)
        streamBridge.send(ORDER_CREATED_BINDING, MessageBuilder
                .withPayload(toEvent(savedOrder))
                .setHeader(KafkaHeaders.KEY, String.valueOf(savedOrder.getId()))
                .build());

        return Optional.of(mapToOrderResponse(savedOrder));
    }

    static final String ORDER_CREATED_BINDING = "createOrder-out-0";

    private OrderCreatedEvent toEvent(Order order) {
        return OrderCreatedEvent.newBuilder()
                .setEventId(UUID.randomUUID().toString())
                .setOrderId(order.getId())
                .setUserId(order.getUserId())
                .setStatus(OrderEventStatus.valueOf(order.getStatus().name()))
                .setItems(order.getItems().stream()
                        .map(item -> OrderEventItem.newBuilder()
                                .setProductId(item.getProductId())
                                .setQuantity(item.getQuantity())
                                .setPrice(money(item.getPrice()))
                                .setSubTotal(money(item.getPrice().multiply(BigDecimal.valueOf(item.getQuantity()))))
                                .build())
                        .toList())
                .setTotalAmount(money(order.getTotalAmount()))
                .setCreatedAt(order.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant())
                .build();
    }

    /** Avro decimals have a fixed scale (2 in the schema); normalise before serialising. */
    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private OrderResponse mapToOrderResponse(Order order) {
        return new OrderResponse(
                order.getId(),
                order.getTotalAmount(),
                order.getStatus(),
                order.getItems().stream()
                        .map(orderItem -> new OrderItemDTO(
                                orderItem.getId(),
                                orderItem.getProductId(),
                                orderItem.getQuantity(),
                                orderItem.getPrice(),
                                orderItem.getPrice().multiply(new BigDecimal(orderItem.getQuantity()))
                        ))
                        .toList(),
                order.getCreatedAt()
        );
    }
}