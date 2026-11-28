package com.ratelimit.gateway.metrics;

import com.ratelimit.gateway.auth.AuthException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * The gateway's own metrics about requests, downstream services and authentication.
 *
 * <p>Every label takes its values from a short, fixed set: configured route patterns and service names,
 * status classes, and enums. Nothing a client sends (user id, API key, address, path) is ever a label:
 * each distinct value would be a new time series for ever, and would publish it to whoever reads the
 * metrics.
 */
@Component
public class GatewayMetrics {

    /** How an attempt to call a downstream service ended. */
    public enum UpstreamOutcome {
        /** It answered with a status below 500. */
        OK,
        /** It answered with a 5xx status. */
        SERVER_ERROR,
        /** Connecting, or waiting for its answer, took too long. */
        TIMEOUT,
        /** The connection was refused. */
        UNREACHABLE,
        /** Anything else that went wrong between the gateway and the service. */
        FAILED
    }

    /**
     * Histogram bucket bounds. Fine at the low end, where the design's latency goals are (3 ms and 10 ms),
     * and up to the longest the gateway waits for a service.
     */
    static final Duration[] BUCKETS = {
            Duration.ofMillis(1), Duration.ofMillis(2), Duration.ofMillis(3), Duration.ofMillis(5),
            Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2),
            Duration.ofSeconds(5), Duration.ofSeconds(10)};

    private final Meter.MeterProvider<Timer> requests;
    private final Meter.MeterProvider<Timer> upstream;
    private final Map<AuthException.Reason, Counter> authFailures = new EnumMap<>(AuthException.Reason.class);

    public GatewayMetrics(MeterRegistry registry) {
        this.requests = Timer.builder("gateway.request")
                .description("Time the gateway took over a request, from its arrival to the end of the response")
                .serviceLevelObjectives(BUCKETS)
                .withRegistry(registry);
        this.upstream = Timer.builder("gateway.upstream")
                .description("Time from sending a request to a downstream service until its response began, "
                        + "or until the attempt failed")
                .serviceLevelObjectives(BUCKETS)
                .withRegistry(registry);
        // all of them from the start, at zero: a counter that first appears at 1 hides that first failure
        for (AuthException.Reason reason : AuthException.Reason.values()) {
            authFailures.put(reason, Counter.builder("gateway.auth.failures")
                    .description("Requests refused because they could not be authenticated")
                    .tag("reason", label(reason))
                    .register(registry));
        }
    }

    /**
     * @param route       the configured pattern the path matches, or {@code "unmatched"}
     * @param statusClass e.g. {@code "2xx"}
     */
    void request(String route, String statusClass, Duration took) {
        requests.withTags("route", route, "status_class", statusClass).record(took);
    }

    /** One attempt to call a service; a retried request records two. */
    public void upstream(String service, UpstreamOutcome outcome, long nanos) {
        upstream.withTags("service", service, "outcome", label(outcome)).record(Duration.ofNanos(nanos));
    }

    public void authFailure(AuthException.Reason reason) {
        authFailures.get(reason).increment();
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
