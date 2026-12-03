package com.ecommerce.order.services;

import com.ecommerce.events.OrderCreatedEvent;
import com.ecommerce.events.OrderEventStatus;
import com.ecommerce.order.dtos.OrderResponse;
import com.ecommerce.order.models.CartItem;
import com.ecommerce.order.models.Order;
import com.ecommerce.order.models.OrderStatus;
import com.ecommerce.order.repositories.OrderRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final String USER_ID = "user-1";

    @Mock
    private CartService cartService;
    @Mock
    private OrderRepository orderRepository;
    @Mock
    private StreamBridge streamBridge;

    @InjectMocks
    private OrderService orderService;

    @Test
    void createOrder_emptyCart_returnsEmptyAndDoesNothing() {
        when(cartService.getCart(USER_ID)).thenReturn(List.of());

        Optional<OrderResponse> result = orderService.createOrder(USER_ID);

        assertThat(result).isEmpty();
        verifyNoInteractions(orderRepository, streamBridge);
        verify(cartService, never()).clearCart(anyString());
    }

    @Test
    void createOrder_totalIsSumOfPriceTimesQuantity() {
        // 2 x 1500 + 3 x 20 = 3060
        when(cartService.getCart(USER_ID)).thenReturn(List.of(
                cartItem("1", 2, "1500.00"),
                cartItem("2", 3, "20.00")));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(99L);
            o.setCreatedAt(LocalDateTime.now()); // set by @CreationTimestamp in real persistence
            return o;
        });

        OrderResponse response = orderService.createOrder(USER_ID).orElseThrow();

        assertThat(response.getId()).isEqualTo(99L);
        assertThat(response.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(response.getTotalAmount()).isEqualByComparingTo("3060.00");
        assertThat(response.getItems()).hasSize(2);
        assertThat(response.getItems().get(0).getSubTotal()).isEqualByComparingTo("3000.00");
        assertThat(response.getItems().get(1).getSubTotal()).isEqualByComparingTo("60.00");
    }

    @Test
    void createOrder_savesOrderClearsCartAndPublishesEvent() {
        when(cartService.getCart(USER_ID)).thenReturn(List.of(cartItem("1", 2, "1500.00")));
        when(orderRepository.save(any(Order.class))).thenAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(7L);
            o.setCreatedAt(LocalDateTime.now()); // set by @CreationTimestamp in real persistence
            return o;
        });

        orderService.createOrder(USER_ID);

        ArgumentCaptor<Order> savedOrder = ArgumentCaptor.forClass(Order.class);
        verify(orderRepository).save(savedOrder.capture());
        assertThat(savedOrder.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(savedOrder.getValue().getItems())
                .allSatisfy(item -> assertThat(item.getOrder()).isSameAs(savedOrder.getValue()));

        verify(cartService).clearCart(USER_ID);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Message<OrderCreatedEvent>> message = ArgumentCaptor.forClass(Message.class);
        verify(streamBridge).send(eq("createOrder-out-0"), message.capture());
        assertThat(message.getValue().getHeaders().get(KafkaHeaders.KEY)).isEqualTo("7");

        OrderCreatedEvent published = message.getValue().getPayload();
        assertThat(published.getEventId()).isNotBlank();
        assertThat(published.getOrderId()).isEqualTo(7L);
        assertThat(published.getUserId()).isEqualTo(USER_ID);
        assertThat(published.getStatus()).isEqualTo(OrderEventStatus.CONFIRMED);
        assertThat(published.getTotalAmount()).isEqualByComparingTo("3000.00");
        // Avro decimal(…, 2) requires exactly scale 2
        assertThat(published.getTotalAmount().scale()).isEqualTo(2);
        assertThat(published.getItems()).singleElement().satisfies(item -> {
            assertThat(item.getProductId()).isEqualTo("1");
            assertThat(item.getQuantity()).isEqualTo(2);
            assertThat(item.getSubTotal()).isEqualByComparingTo("3000.00");
        });
        assertThat(published.getCreatedAt()).isNotNull();
    }

    private static CartItem cartItem(String productId, int quantity, String price) {
        CartItem item = new CartItem();
        item.setUserId(USER_ID);
        item.setProductId(productId);
        item.setQuantity(quantity);
        item.setPrice(new BigDecimal(price));
        return item;
    }
}
