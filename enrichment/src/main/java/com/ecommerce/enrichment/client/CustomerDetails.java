package com.ecommerce.enrichment.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** The part of user-service's UserResponse this service needs. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CustomerDetails(String id, String firstName, String lastName, String email) {
}
