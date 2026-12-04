package com.ecommerce.enrichment.client;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.GetExchange;

public interface UserClient {
    @GetExchange("/api/users/{id}")
    CustomerDetails getUser(@PathVariable String id);
}
