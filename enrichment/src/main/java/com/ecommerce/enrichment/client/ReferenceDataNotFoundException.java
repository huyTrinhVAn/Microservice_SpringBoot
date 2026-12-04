package com.ecommerce.enrichment.client;

/**
 * A product or user referenced by the event does not exist (HTTP 4xx).
 * Permanent failure: retrying cannot help, so the record goes straight to the dead-letter topic.
 */
public class ReferenceDataNotFoundException extends RuntimeException {
    public ReferenceDataNotFoundException(String message) {
        super(message);
    }
}
