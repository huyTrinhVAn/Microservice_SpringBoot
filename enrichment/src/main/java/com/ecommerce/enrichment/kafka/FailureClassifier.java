package com.ecommerce.enrichment.kafka;

import com.ecommerce.enrichment.client.ReferenceDataNotFoundException;
import io.confluent.kafka.schemaregistry.client.rest.exceptions.RestClientException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.kafka.support.serializer.DeserializationException;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * Tells a poison pill apart from a Schema Registry outage.
 *
 * <p>Spring Kafka treats every {@link DeserializationException} as fatal (straight to the DLT). That is right
 * for bytes that aren't valid Avro, but wrong when the Avro (de)serializer simply couldn't reach Schema Registry,
 * either to fetch the writer schema of an incoming record or to look up / register the schema of the outgoing
 * enriched event. Then the record is fine and must be retried, not dead-lettered.
 * (Found on Kubernetes: while Schema Registry was restarting, valid orders ended up in the DLT.)
 */
final class FailureClassifier {

    private FailureClassifier() {
    }

    static boolean isDeserializationFailure(Throwable ex) {
        return findCause(ex, DeserializationException.class) != null;
    }

    /**
     * True if an Avro (de)serialization failed because Schema Registry was unavailable:
     * a Kafka {@link SerializationException} caused by a network error or a registry 5xx.
     */
    static boolean isSchemaRegistryUnavailable(Throwable ex) {
        SerializationException se = findCause(ex, SerializationException.class);
        if (se == null) {
            return false;
        }
        for (Throwable t = se; t != null; t = t.getCause()) {
            // connection refused / reset / no route, timeouts, DNS failures
            if (t instanceof SocketException || t instanceof SocketTimeoutException
                    || t instanceof UnknownHostException) {
                return true;
            }
            // Schema Registry reachable but failing (e.g. 503 while it starts)
            if (t instanceof RestClientException rce && rce.getStatus() >= 500) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** Low-cardinality label for the enrichment_dead_lettered_total metric. */
    static String deadLetterReason(Throwable ex) {
        if (findCause(ex, ReferenceDataNotFoundException.class) != null) {
            return "not_found";
        }
        if (isSchemaRegistryUnavailable(ex)) {
            return "schema_registry_unavailable";
        }
        if (isDeserializationFailure(ex)) {
            return "poison_pill";
        }
        return "retries_exhausted";
    }

    private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }
}
