package com.ecommerce.enrichment.kafka;

import io.confluent.kafka.schemaregistry.client.rest.exceptions.RestClientException;
import org.apache.kafka.common.errors.SerializationException;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.support.serializer.DeserializationException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.assertj.core.api.Assertions.assertThat;

/** Exception chains as produced by KafkaAvroDeserializer wrapped in ErrorHandlingDeserializer. */
class FailureClassifierTest {

    @Test
    void schemaRegistryConnectionRefused_isTransient() {
        Exception ex = deserializationFailure(
                new SerializationException("Error retrieving Avro value schema for id 1", new ConnectException("Connection refused")));

        assertThat(FailureClassifier.isDeserializationFailure(ex)).isTrue();
        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isTrue();
    }

    @Test
    void schemaRegistryTimeoutOrDnsFailure_isTransient() {
        assertThat(FailureClassifier.isSchemaRegistryUnavailable(deserializationFailure(
                new SerializationException("x", new SocketTimeoutException("Read timed out"))))).isTrue();
        assertThat(FailureClassifier.isSchemaRegistryUnavailable(deserializationFailure(
                new SerializationException("x", new UnknownHostException("schema-registry"))))).isTrue();
    }

    @Test
    void schemaRegistryServerError_isTransient() {
        Exception ex = deserializationFailure(
                new SerializationException("x", new RestClientException("Service unavailable", 503, 50301)));

        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isTrue();
    }

    @Test
    void garbageBytes_isPoisonPill() {
        Exception ex = deserializationFailure(new SerializationException("Unknown magic byte!"));

        assertThat(FailureClassifier.isDeserializationFailure(ex)).isTrue();
        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isFalse();
    }

    @Test
    void unknownSchemaId_isPoisonPill() {
        // Registry answered: the schema id doesn't exist. Retrying won't help.
        Exception ex = deserializationFailure(
                new SerializationException("x", new RestClientException("Schema 99 not found", 404, 40403)));

        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isFalse();
    }

    @Test
    void producerCannotReachSchemaRegistry_isRegistryUnavailable() {
        // KafkaAvroSerializer failing to register/look up the outgoing OrderEnrichedEvent schema
        Exception ex = new ListenerExecutionFailedException("Listener failed",
                new SerializationException("Error registering Avro schema", new ConnectException("Connection refused")));

        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isTrue();
        assertThat(FailureClassifier.isDeserializationFailure(ex)).isFalse();
    }

    @Test
    void downstreamServiceUnavailable_isNotARegistryProblem() {
        // product-service down: handled by the normal short back-off, not the registry one
        Exception ex = new ListenerExecutionFailedException("Listener failed",
                new org.springframework.web.client.ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        assertThat(FailureClassifier.isSchemaRegistryUnavailable(ex)).isFalse();
    }

    @Test
    void ordinaryListenerFailure_isNotADeserializationFailure() {
        Exception ex = new ListenerExecutionFailedException("listener failed", new IllegalStateException("boom"));

        assertThat(FailureClassifier.isDeserializationFailure(ex)).isFalse();
    }

    @Test
    void deadLetterReason_labelsEachFailureKind() {
        assertThat(FailureClassifier.deadLetterReason(new ListenerExecutionFailedException("x",
                new com.ecommerce.enrichment.client.ReferenceDataNotFoundException("product 1 not found")))).isEqualTo("not_found");
        assertThat(FailureClassifier.deadLetterReason(deserializationFailure(new SerializationException("Unknown magic byte!"))))
                .isEqualTo("poison_pill");
        assertThat(FailureClassifier.deadLetterReason(deserializationFailure(
                new SerializationException("x", new ConnectException("refused"))))).isEqualTo("schema_registry_unavailable");
        assertThat(FailureClassifier.deadLetterReason(new ListenerExecutionFailedException("x",
                new IllegalStateException("boom")))).isEqualTo("retries_exhausted");
    }

    private static Exception deserializationFailure(Throwable cause) {
        DeserializationException de = new DeserializationException("failed to deserialize", new byte[] {0, 0, 0, 0, 1}, false, cause);
        return new ListenerExecutionFailedException("Listener failed", de);
    }
}
