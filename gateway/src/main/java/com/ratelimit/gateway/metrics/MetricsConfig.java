package com.ratelimit.gateway.metrics;

import com.ratelimit.gateway.redis.RedisBreaker;
import com.ratelimit.gateway.rules.LiveRuleResolver;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class MetricsConfig {

    /**
     * The version of the rules in force, so that a node left behind shows up next to the others. 0 while no
     * published rules have been applied and the gateway's own configuration is in force: published versions
     * start at 1, so such a node cannot be mistaken for one that is up to date.
     */
    @Bean
    MeterBinder rulesVersionGauge(LiveRuleResolver rules) {
        return registry -> Gauge
                .builder("ratelimit.rules.version", rules, MetricsConfig::publishedVersion)
                .description("Version of the published rules in force; 0 while only the local configuration is")
                .register(registry);
    }

    /** Only with Redis, which is all the breaker guards. */
    @Bean
    MeterBinder circuitBreakerMetrics(ObjectProvider<RedisBreaker> breakers) {
        return registry -> breakers.ifAvailable(breaker -> {
            Gauge.builder("ratelimit.circuit.breaker.state", breaker, RedisBreaker::stateCode)
                    .description("0 closed (Redis is called), 1 open (calls are skipped), 2 half open (a few are tried)")
                    .tag("name", "redis")
                    .register(registry);
            // beyond the design: a breaker open for a few seconds can fall between two scrapes of the state
            FunctionCounter.builder("ratelimit.circuit.breaker.openings", breaker, RedisBreaker::openings)
                    .description("Times the breaker opened from closed")
                    .tag("name", "redis")
                    .register(registry);
        });
    }

    private static double publishedVersion(LiveRuleResolver rules) {
        return rules.source() == LiveRuleResolver.Source.CONFIGURATION ? 0 : rules.current().version();
    }
}
