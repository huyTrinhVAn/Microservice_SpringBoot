package com.ecommerce.order.services;

import com.ecommerce.order.clients.ProductServiceClient;
import com.ecommerce.order.clients.UserServiceClient;
import com.ecommerce.order.dtos.CartItemRequest;
import com.ecommerce.order.dtos.ProductResponse;
import com.ecommerce.order.dtos.UserResponse;
import com.ecommerce.order.models.CartItem;
import com.ecommerce.order.repositories.CartItemRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CartServiceTest {

    private static final String USER_ID = "user-1";
    private static final String PRODUCT_ID = "42";

    @Mock
    private CartItemRepository cartItemRepository;
    @Mock
    private ProductServiceClient productServiceClient;
    @Mock
    private UserServiceClient userServiceClient;

    @InjectMocks
    private CartService cartService;

    @Test
    void addToCart_newItem_usesPriceFromProductService() {
        when(productServiceClient.getProductDetails(PRODUCT_ID)).thenReturn(product("1500.00", 10));
        when(userServiceClient.getUserDetails(USER_ID)).thenReturn(new UserResponse());
        when(cartItemRepository.findByUserIdAndProductId(USER_ID, PRODUCT_ID)).thenReturn(null);

        boolean added = cartService.addToCart(USER_ID, request(2));

        assertThat(added).isTrue();
        ArgumentCaptor<CartItem> saved = ArgumentCaptor.forClass(CartItem.class);
        verify(cartItemRepository).save(saved.capture());
        assertThat(saved.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(saved.getValue().getProductId()).isEqualTo(PRODUCT_ID);
        assertThat(saved.getValue().getQuantity()).isEqualTo(2);
        assertThat(saved.getValue().getPrice()).isEqualByComparingTo("1500.00");
    }

    @Test
    void addToCart_existingItem_increasesQuantityAndRefreshesPrice() {
        CartItem existing = new CartItem();
        existing.setUserId(USER_ID);
        existing.setProductId(PRODUCT_ID);
        existing.setQuantity(1);
        existing.setPrice(new BigDecimal("1000.00"));
        when(productServiceClient.getProductDetails(PRODUCT_ID)).thenReturn(product("1200.00", 10));
        when(userServiceClient.getUserDetails(USER_ID)).thenReturn(new UserResponse());
        when(cartItemRepository.findByUserIdAndProductId(USER_ID, PRODUCT_ID)).thenReturn(existing);

        boolean added = cartService.addToCart(USER_ID, request(3));

        assertThat(added).isTrue();
        verify(cartItemRepository).save(existing);
        assertThat(existing.getQuantity()).isEqualTo(4);
        assertThat(existing.getPrice()).isEqualByComparingTo("1200.00");
    }

    @Test
    void addToCart_insufficientStock_returnsFalseAndSavesNothing() {
        when(productServiceClient.getProductDetails(PRODUCT_ID)).thenReturn(product("10.00", 1));

        boolean added = cartService.addToCart(USER_ID, request(5));

        assertThat(added).isFalse();
        verifyNoInteractions(userServiceClient);
        verify(cartItemRepository, never()).save(any());
    }

    @Test
    void addToCart_productNotFound_returnsFalse() {
        when(productServiceClient.getProductDetails(PRODUCT_ID)).thenReturn(null);

        assertThat(cartService.addToCart(USER_ID, request(1))).isFalse();
        verify(cartItemRepository, never()).save(any());
    }

    @Test
    void addToCart_userNotFound_returnsFalse() {
        when(productServiceClient.getProductDetails(PRODUCT_ID)).thenReturn(product("10.00", 5));
        when(userServiceClient.getUserDetails(USER_ID)).thenReturn(null);

        assertThat(cartService.addToCart(USER_ID, request(1))).isFalse();
        verify(cartItemRepository, never()).save(any());
    }

    @Test
    void deleteItemFromCart_existingItem_deletesAndReturnsTrue() {
        CartItem item = new CartItem();
        when(cartItemRepository.findByUserIdAndProductId(USER_ID, PRODUCT_ID)).thenReturn(item);

        assertThat(cartService.deleteItemFromCart(USER_ID, PRODUCT_ID)).isTrue();
        verify(cartItemRepository).delete(item);
    }

    @Test
    void deleteItemFromCart_missingItem_returnsFalse() {
        when(cartItemRepository.findByUserIdAndProductId(USER_ID, PRODUCT_ID)).thenReturn(null);

        assertThat(cartService.deleteItemFromCart(USER_ID, PRODUCT_ID)).isFalse();
        verify(cartItemRepository, never()).delete(any());
    }

    private static ProductResponse product(String price, int stock) {
        ProductResponse p = new ProductResponse();
        p.setId(Long.valueOf(PRODUCT_ID));
        p.setPrice(new BigDecimal(price));
        p.setStockQuantity(stock);
        return p;
    }

    private static CartItemRequest request(int quantity) {
        CartItemRequest r = new CartItemRequest();
        r.setProductId(PRODUCT_ID);
        r.setQuantity(quantity);
        return r;
    }
}
