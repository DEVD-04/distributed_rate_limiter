package com.ratelimit.gateway.metrics;

import com.ratelimit.gateway.ratelimit.api.HeldState;
import com.ratelimit.gateway.rules.LiveRuleResolver;
import com.ratelimit.rules.Rule;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code ratelimit_active_keys} and {@code ratelimit_active_tokens}: per rule, how many keys this node
 * holds state for in memory and how many tokens it could spend for them.
 *
 * <p>Only what is in memory: tokens borrowed for {@code LOCAL_SYNC}, local fallback limits, and everything
 * on a gateway without Redis. {@code STRICT} state lives in Redis and is not counted, so a healthy gateway
 * with only {@code STRICT} rules reports nothing here. A key held by two limiters counts twice.
 *
 * <p>Counted every few seconds rather than when read: one pass over up to {@code max-keys} states per
 * limiter serves every rule. The values can therefore be that much behind.
 */
@Component
public class HeldStateMetrics {

    /** The design's scrape interval. */
    private static final long REFRESH_SECONDS = 5;
    private static final Logger log = LoggerFactory.getLogger(HeldStateMetrics.class);

    private static final class Held {
        long keys;
        long tokens;
        boolean hasTokens;
    }

    private final LiveRuleResolver rules;
    private final MultiGauge keys;
    private final MultiGauge tokens;
    private final List<HeldState> sources = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService worker;

    public HeldStateMetrics(MeterRegistry registry, LiveRuleResolver rules) {
        this.rules = rules;
        this.keys = MultiGauge.builder("ratelimit.active.keys")
                .description("Keys this node holds limiter state for in memory (STRICT state is in Redis)")
                .register(registry);
        this.tokens = MultiGauge.builder("ratelimit.active.tokens")
                .description("Tokens this node could spend from its own memory: borrowed ones and local limits")
                .register(registry);
    }

    public void add(HeldState source) {
        sources.add(source);
    }

    @PostConstruct
    void start() {
        worker = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("held-state-metrics").factory());
        worker.scheduleWithFixedDelay(this::refreshQuietly, REFRESH_SECONDS, REFRESH_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /** A periodic task that throws is never run again, so nothing may escape. */
    private void refreshQuietly() {
        try {
            refresh();
        } catch (RuntimeException e) {
            log.warn("Could not count the limiter state held: {}", e.toString());
        }
    }

    /** Counts now, rather than waiting for the timer. */
    public synchronized void refresh() {
        Map<Long, Held> byRule = new HashMap<>();
        HeldState.Report report = new HeldState.Report() {
            @Override
            public void tokens(long ruleId, long spendable) {
                Held held = byRule.computeIfAbsent(ruleId, id -> new Held());
                held.keys++;
                held.tokens += spendable;
                held.hasTokens = true;
            }

            @Override
            public void key(long ruleId) {
                byRule.computeIfAbsent(ruleId, id -> new Held()).keys++;
            }
        };
        sources.forEach(source -> source.reportHeldState(report));

        // by name, which is the label; state left over from a rule no longer in force is not reported
        Map<String, Held> byName = new TreeMap<>();
        for (Rule rule : rules.current().rules()) {
            Held held = byRule.get(rule.ruleId());
            if (held != null) {
                Held named = byName.computeIfAbsent(rule.name(), name -> new Held());
                named.keys += held.keys;
                named.tokens += held.tokens;
                named.hasTokens |= held.hasTokens;
            }
        }
        List<MultiGauge.Row<?>> keyRows = new ArrayList<>();
        List<MultiGauge.Row<?>> tokenRows = new ArrayList<>();
        byName.forEach((name, held) -> {
            keyRows.add(MultiGauge.Row.of(Tags.of("rule", name), held.keys));
            if (held.hasTokens) {
                tokenRows.add(MultiGauge.Row.of(Tags.of("rule", name), held.tokens));
            }
        });
        keys.register(keyRows, true);
        tokens.register(tokenRows, true);
    }
}
