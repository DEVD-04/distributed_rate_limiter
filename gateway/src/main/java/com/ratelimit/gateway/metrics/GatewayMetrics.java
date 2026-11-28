package com.ratelimit.gateway.metrics;

import com.ratelimit.gateway.auth.AuthException;
import com.ratelimit.gateway.ratelimit.api.Decision;
import com.ratelimit.gateway.ratelimit.api.QueueListener;
import com.ratelimit.gateway.ratelimit.api.Reason;
import com.ratelimit.gateway.ratelimit.sync.LeaseListener;
import com.ratelimit.gateway.redis.RedisCallListener;
import com.ratelimit.rules.Algorithm;
import com.ratelimit.rules.Rule;
import io.lettuce.core.RedisCommandInterruptedException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The gateway's own metrics about requests, limit decisions, Redis calls, downstream services and
 * authentication.
 *
 * <p>Every label takes its values from a short, fixed set: configured route patterns, service and rule
 * names, script names, status classes, and enums. Nothing a client sends (user id, API key, address,
 * path) is ever a label: each distinct value would be a new time series for ever, and would publish it to
 * whoever reads the metrics. Rule names are chosen by operators, and there are as many series as rules.
 */
@Component
public class GatewayMetrics implements RedisCallListener, QueueListener, LeaseListener {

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

    /** For limit decisions and Redis calls, which take from microseconds to the command timeout. */
    static final Duration[] FINE_BUCKETS = {
            Duration.ofNanos(50_000), Duration.ofNanos(100_000), Duration.ofNanos(250_000), Duration.ofNanos(500_000),
            Duration.ofMillis(1), Duration.ofMillis(2), Duration.ofMillis(3), Duration.ofMillis(5),
            Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200), Duration.ofMillis(500), Duration.ofSeconds(1)};

    /** For waits in a leaky bucket's queue, which the rules cap at 60 s. */
    static final Duration[] WAIT_BUCKETS = {
            Duration.ofMillis(1), Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofMillis(2_500),
            Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(60)};

    /** With no attempt to borrow for this long, nothing is waiting on it, so no lag is reported. */
    static final Duration QUIET_AFTER = Duration.ofSeconds(30);

    /** How long borrowing for one rule has been failing. Guarded by itself. */
    private static final class SyncState {
        boolean failing;
        long failingSinceNanos;
        long latestAttemptNanos;

        synchronized void attempted(boolean failed, long now) {
            if (failed && (!failing || now - latestAttemptNanos >= QUIET_AFTER.toNanos())) {
                failingSinceNanos = now; // a new run of failures
            }
            failing = failed;
            latestAttemptNanos = now;
        }

        synchronized double lagSeconds(long now) {
            return failing && now - latestAttemptNanos < QUIET_AFTER.toNanos() ? (now - failingSinceNanos) / 1e9 : 0;
        }
    }

    private final MeterRegistry registry;
    private final LongSupplier nanoClock;
    private final Meter.MeterProvider<Timer> queueWait;
    private final Meter.MeterProvider<Counter> leaseRequests;
    private final Map<String, AtomicInteger> queueDepths = new ConcurrentHashMap<>();
    private final Map<String, SyncState> syncStates = new ConcurrentHashMap<>();
    private final Meter.MeterProvider<Timer> requests;
    private final Meter.MeterProvider<Timer> upstream;
    private final Meter.MeterProvider<Counter> decisions;
    private final Meter.MeterProvider<Timer> decisionTime;
    private final Meter.MeterProvider<Counter> fallbacks;
    private final Meter.MeterProvider<Timer> redisCalls;
    private final Map<AuthException.Reason, Counter> authFailures = new EnumMap<>(AuthException.Reason.class);

    @Autowired
    public GatewayMetrics(MeterRegistry registry) {
        this(registry, System::nanoTime);
    }

    GatewayMetrics(MeterRegistry registry, LongSupplier nanoClock) {
        this.registry = registry;
        this.nanoClock = nanoClock;
        this.queueWait = Timer.builder("ratelimit.queue.wait")
                .description("How long admitted leaky-bucket requests were told to wait for their turn, 0 included")
                .serviceLevelObjectives(WAIT_BUCKETS)
                .withRegistry(registry);
        this.leaseRequests = Counter.builder("ratelimit.lease.requests")
                .description("Attempts to borrow tokens for LOCAL_SYNC rules, by how they ended")
                .withRegistry(registry);
        this.requests = Timer.builder("gateway.request")
                .description("Time the gateway took over a request, from its arrival to the end of the response")
                .serviceLevelObjectives(BUCKETS)
                .withRegistry(registry);
        this.upstream = Timer.builder("gateway.upstream")
                .description("Time from sending a request to a downstream service until its response began, "
                        + "or until the attempt failed")
                .serviceLevelObjectives(BUCKETS)
                .withRegistry(registry);
        this.decisions = Counter.builder("ratelimit.requests")
                .description("Limit decisions; a request is decided once at each stage (IP, then user)")
                .withRegistry(registry);
        this.decisionTime = Timer.builder("ratelimit.decision")
                .description("Time to decide, not counting a leaky bucket's planned wait")
                .serviceLevelObjectives(FINE_BUCKETS)
                .withRegistry(registry);
        this.fallbacks = Counter.builder("ratelimit.fallback")
                .description("Decisions made without Redis, by the rule's failure_mode")
                .withRegistry(registry);
        this.redisCalls = Timer.builder("ratelimit.redis.call")
                .description("Script calls made to Redis; calls the circuit breaker skipped are not included")
                .serviceLevelObjectives(FINE_BUCKETS)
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
     * One limit decision. {@code queued} means admitted after waiting in a leaky bucket's queue.
     *
     * @param nanos how long the limiter took, any wait included
     */
    public void decision(Rule rule, Decision decision, long nanos) {
        String outcome = !decision.allowed() ? "rejected" : decision.waitedMs() > 0 ? "queued" : "allowed";
        String mode = label(rule.mode());
        decisions.withTags("rule", rule.name(), "decision", outcome, "mode", mode, "reason", label(decision.reason()))
                .increment();
        // the planned wait is the queue doing its job, not time spent deciding
        long deciding = Math.max(0, nanos - TimeUnit.MILLISECONDS.toNanos(decision.waitedMs()));
        decisionTime.withTags("rule", rule.name(), "mode", mode).record(Duration.ofNanos(deciding));
        // only requests the queue really admitted: one that failed open was never in it
        if (rule.algorithm() == Algorithm.LEAKY_BUCKET_QUEUE && decision.reason() == Reason.ALLOWED) {
            queueWait.withTags("rule", rule.name()).record(Duration.ofMillis(decision.waitedMs()));
        }
    }

    @Override
    public Runnable waiting(Rule rule) {
        AtomicInteger depth = queueDepths.computeIfAbsent(rule.name(), name -> {
            var count = new AtomicInteger();
            Gauge.builder("ratelimit.queue.depth", count, AtomicInteger::get)
                    .description("Requests waiting in a leaky bucket's queue on this node right now")
                    .tag("rule", name)
                    .register(registry);
            return count;
        });
        depth.incrementAndGet();
        return depth::decrementAndGet;
    }

    @Override
    public void leased(Rule rule, LeaseListener.Outcome outcome) {
        leaseRequests.withTags("rule", rule.name(), "outcome", label(outcome)).increment();
        boolean failed = outcome == LeaseListener.Outcome.FAILED || outcome == LeaseListener.Outcome.SKIPPED;
        SyncState state = syncStates.computeIfAbsent(rule.name(), name -> {
            var fresh = new SyncState();
            Gauge.builder("ratelimit.sync.lag", fresh, s -> s.lagSeconds(nanoClock.getAsLong()))
                    .description("How long borrowing has been failing for a rule that is still trying; 0 while it works")
                    .baseUnit("seconds")
                    .tag("rule", name)
                    .register(registry);
            return fresh;
        });
        state.attempted(failed, nanoClock.getAsLong());
    }

    /** A decision made by the rule's {@code failure_mode} because Redis could not be used. */
    public void fallback(Rule rule) {
        fallbacks.withTags("rule", rule.name(), "failure_mode", label(rule.failureMode())).increment();
    }

    @Override
    public void called(String script, RuntimeException failure, long nanos) {
        if (failure instanceof RedisCommandInterruptedException) {
            return; // the caller stopped waiting: says nothing about the call
        }
        String outcome = failure == null ? "ok" : failure instanceof RedisCommandTimeoutException ? "timeout" : "error";
        redisCalls.withTags("script", script, "outcome", outcome).record(Duration.ofNanos(nanos));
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
