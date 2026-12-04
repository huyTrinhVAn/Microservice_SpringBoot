package com.ecommerce.enrichment.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The part of product-service's ProductResponse this service needs. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ProductDetails(Long id, String name, String category) {
}
