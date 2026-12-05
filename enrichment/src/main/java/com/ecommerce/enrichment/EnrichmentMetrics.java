package com.ecommerce.enrichment;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * Business metrics of the enrichment pipeline, exposed on /actuator/prometheus as
 * {@code enrichment_events_total}, {@code enrichment_failed_attempts_total{cause}},
 * {@code enrichment_dead_lettered_total{reason}} and {@code enrichment_duration_seconds}.
 */
@Component
public class EnrichmentMetrics {

    private final MeterRegistry registry;
    private final Counter enriched;
    private final Timer duration;

    public EnrichmentMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.enriched = Counter.builder("enrichment.events")
                .description("Orders enriched and published to orders.enriched")
                .register(registry);
        this.duration = Timer.builder("enrichment.duration")
                .description("Time to enrich an order and get the broker's ack (successful attempts)")
                .publishPercentileHistogram()
                .register(registry);
    }

    /** Times successful enrichments only: a failed attempt (e.g. a 5s timeout) would skew the latency. */
    public <T> T timeEnrichment(Supplier<T> work) {
        Timer.Sample sample = Timer.start(registry);
        T result = work.get();
        sample.stop(duration);
        enriched.increment();
        return result;
    }

    public void failedAttempt(String cause) {
        Counter.builder("enrichment.failed.attempts")
                .description("Failed delivery attempts, each followed by a retry or by the DLT")
                .tag("cause", cause)
                .register(registry)
                .increment();
    }

    public void deadLettered(String reason) {
        Counter.builder("enrichment.dead.lettered")
                .description("Records published to the dead-letter topic")
                .tag("reason", reason)
                .register(registry)
                .increment();
    }
}
