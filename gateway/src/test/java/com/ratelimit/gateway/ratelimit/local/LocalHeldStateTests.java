package com.ratelimit.gateway.ratelimit.local;

import static org.assertj.core.api.Assertions.assertThat;

import com.ratelimit.gateway.ratelimit.FakeNanoClock;
import com.ratelimit.gateway.ratelimit.TestRules;
import com.ratelimit.gateway.ratelimit.api.HeldState;
import com.ratelimit.rules.Rule;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the limiters in this node's memory report they hold. */
class LocalHeldStateTests {

    private final FakeNanoClock clock = new FakeNanoClock();

    private static List<String> held(HeldState source) {
        List<String> held = new ArrayList<>();
        source.reportHeldState(new HeldState.Report() {
            @Override
            public void tokens(long ruleId, long tokens) {
                held.add(ruleId + ":" + tokens);
            }

            @Override
            public void key(long ruleId) {
                held.add(ruleId + ":-");
            }
        });
        return held.stream().sorted().toList();
    }

    @Test
    void aTokenBucketsBalanceIncludesTheRefillDueWithoutAnyRequest() {
        var limiter = new InMemoryRateLimiter(clock, 100);
        Rule rule = TestRules.tokenBucket(1, 10, 2);
        for (int i = 0; i < 8; i++) {
            limiter.acquire(rule, "alice", 1);
        }
        assertThat(held(limiter)).containsExactly("1:2");

        clock.advanceMillis(1_600); // 3.2 more

        assertThat(held(limiter)).containsExactly("1:5");
        clock.advance(Duration.ofSeconds(4));
        assertThat(held(limiter)).as("never above capacity").containsExactly("1:10");
    }

    @Test
    void lookingChangesNothingTheNextRequestSees() {
        var watched = new InMemoryRateLimiter(clock, 100);
        var unwatched = new InMemoryRateLimiter(clock, 100);
        Rule rule = TestRules.tokenBucket(1, 5, 3);
        for (int step = 0; step < 200; step++) {
            held(watched);
            clock.advanceNanos(37_000_001); // fractions of a token, to be sure none are lost or made
            held(watched);
            assertThat(watched.acquire(rule, "alice", 1)).isEqualTo(unwatched.acquire(rule, "alice", 1));
        }
    }

    @Test
    void lookingDoesNotKeepAnIdleBucketAlive() {
        var limiter = new InMemoryRateLimiter(clock, 100);
        limiter.acquire(TestRules.tokenBucket(1, 10, 1), "alice", 1); // kept 21 s while idle

        for (int second = 0; second < 20; second++) {
            clock.advance(Duration.ofSeconds(1));
            assertThat(held(limiter)).hasSize(1);
        }
        clock.advance(Duration.ofSeconds(5));
        limiter.cleanUp();

        assertThat(held(limiter)).isEmpty();
    }

    @Test
    void localSharesReportBalancesForTokenBucketsAndKeysForTheOthers() {
        var limiter = new LocalShareLimiter(() -> 2, 100, 10, clock, nanos -> { });
        limiter.acquire(TestRules.tokenBucket(1, 10, 0.000001), "alice", 1); // a share of 5, one spent
        limiter.acquire(TestRules.slidingWindow(2, 10, 60_000), "alice", 1);
        limiter.acquire(TestRules.slidingWindow(2, 10, 60_000), "bob", 1);
        limiter.acquire(TestRules.leakyBucket(3, 10, 10), "alice", 1);

        assertThat(held(limiter)).containsExactly("1:4", "2:-", "2:-", "3:-");
    }
}
