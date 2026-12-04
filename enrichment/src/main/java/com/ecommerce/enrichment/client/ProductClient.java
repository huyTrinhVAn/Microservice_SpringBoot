package com.ecommerce.enrichment.client;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.GetExchange;

public interface ProductClient {
    @GetExchange("/api/products/{id}")
    ProductDetails getProduct(@PathVariable String id);
}
