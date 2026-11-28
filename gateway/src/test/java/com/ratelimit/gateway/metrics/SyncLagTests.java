package com.ratelimit.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.ratelimit.gateway.ratelimit.FakeNanoClock;
import com.ratelimit.gateway.ratelimit.TestRules;
import com.ratelimit.gateway.ratelimit.sync.LeaseListener.Outcome;
import com.ratelimit.rules.Rule;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** {@code ratelimit_sync_lag_seconds}, with a clock the test moves. */
class SyncLagTests {

    private static final Rule RULE = TestRules.tokenBucket(1, 100, 1);

    private final FakeNanoClock clock = new FakeNanoClock();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GatewayMetrics metrics = new GatewayMetrics(registry, clock);

    private double lag() {
        return registry.get("ratelimit.sync.lag").tag("rule", RULE.name()).gauge().value();
    }

    private void attempt(Outcome outcome) {
        metrics.leased(RULE, outcome);
    }

    @Test
    void itStaysZeroWhileBorrowingWorksHoweverLongNothingHappens() {
        attempt(Outcome.GRANTED);
        attempt(Outcome.NOTHING); // an answer with nothing to lend is borrowing working
        clock.advance(Duration.ofHours(1));

        assertThat(lag()).isZero();
    }

    @Test
    void itCountsFromTheFirstFailureOfARunUntilBorrowingWorksAgain() {
        attempt(Outcome.GRANTED);
        clock.advance(Duration.ofMinutes(5));
        attempt(Outcome.FAILED);
        assertThat(lag()).isZero();

        for (int i = 0; i < 6; i++) {
            clock.advance(Duration.ofSeconds(10));
            attempt(i % 2 == 0 ? Outcome.SKIPPED : Outcome.FAILED); // a skipped attempt is not borrowing either
        }
        assertThat(lag()).isEqualTo(60);
        clock.advance(Duration.ofSeconds(5));
        assertThat(lag()).as("it grows between attempts").isEqualTo(65);

        attempt(Outcome.GRANTED);
        assertThat(lag()).isZero();
    }

    @Test
    void itDropsToZeroOnceNobodyHasTriedForAWhileAndALaterFailureStartsAfresh() {
        attempt(Outcome.FAILED);
        clock.advance(Duration.ofSeconds(29));
        assertThat(lag()).isEqualTo(29);

        clock.advance(Duration.ofSeconds(1)); // traffic stopped: nothing is waiting to borrow
        assertThat(lag()).isZero();
        clock.advance(Duration.ofHours(1));
        assertThat(lag()).isZero();

        attempt(Outcome.FAILED);
        clock.advance(Duration.ofSeconds(3));
        assertThat(lag()).as("not an hour: that run ended unseen").isEqualTo(3);
    }
}
