package com.ratelimit.gateway.ratelimit.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.ratelimit.gateway.ratelimit.FakeNanoClock;
import com.ratelimit.gateway.ratelimit.TestRules;
import com.ratelimit.gateway.ratelimit.api.Decision;
import com.ratelimit.gateway.ratelimit.api.HeldState;
import com.ratelimit.rules.Rule;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What a node reports it holds of LOCAL_SYNC tokens, and how its lease attempts are reported. */
class LocalSyncHeldStateTests {

    private static final Rule RULE = TestRules.tokenBucket(7, 100, 1);

    private final FakeNanoClock clock = new FakeNanoClock();
    private final FakeSharedBucket shared = new FakeSharedBucket(100);
    private final List<LeaseListener.Outcome> outcomes = new ArrayList<>();
    private final LocalSyncLimiter limiter = new LocalSyncLimiter(shared, () -> 1,
            (rule, key, cost) -> Decision.allowed(1, 1, 1), new LeaseSettings(10, Duration.ofSeconds(1), 0), 1_000,
            Runnable::run, clock, (rule, outcome) -> outcomes.add(outcome));

    /** "rule:tokens" for each key held, or "rule:-" for one without a balance. */
    private List<String> held() {
        List<String> held = new ArrayList<>();
        limiter.reportHeldState(new HeldState.Report() {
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
    void itReportsTheBorrowedTokensStillSpendableForEachKey() {
        limiter.acquire(RULE, "alice", 1);
        limiter.acquire(RULE, "alice", 1);
        limiter.acquire(RULE, "bob", 1);

        assertThat(held()).containsExactly("7:8", "7:9");
    }

    @Test
    void expiredTokensAreNotReportedAsSpendableAlthoughTheKeyIsStillHeld() {
        limiter.acquire(RULE, "alice", 1);
        clock.advanceMillis(1_999);
        assertThat(held()).containsExactly("7:9");

        clock.advanceMillis(1);

        assertThat(held()).containsExactly("7:0");
    }

    @Test
    void lookingDoesNotKeepAnIdleKeyAlive() {
        limiter.acquire(RULE, "alice", 1);

        for (int minute = 0; minute < 9; minute++) { // read as often as a scrape would, for 9 of the 10 minutes
            clock.advance(Duration.ofMinutes(1));
            assertThat(held()).hasSize(1);
        }
        clock.advance(Duration.ofMinutes(1).plusSeconds(1));

        assertThat(held()).isEmpty();
    }

    @Test
    void eachAttemptToBorrowIsReportedWithHowItEnded() {
        limiter.acquire(RULE, "alice", 1);                       // lent
        shared.add(7, "alice", -shared.left(7, "alice"));
        clock.advance(Duration.ofMinutes(1));
        limiter.acquire(TestRules.tokenBucket(7, 100, 1), "carol", 1); // lent: carol's bucket is untouched
        shared.add(7, "dave", -100);
        limiter.acquire(RULE, "dave", 1);                        // nothing to lend
        shared.failure = new IllegalStateException("no answer");
        limiter.acquire(RULE, "erin", 1);                        // failed
        shared.failure = new com.ratelimit.gateway.redis.RedisSkippedException();
        limiter.acquire(RULE, "frank", 1);                       // not made

        assertThat(outcomes).containsExactly(LeaseListener.Outcome.GRANTED, LeaseListener.Outcome.GRANTED,
                LeaseListener.Outcome.NOTHING, LeaseListener.Outcome.FAILED, LeaseListener.Outcome.SKIPPED);
    }
}
