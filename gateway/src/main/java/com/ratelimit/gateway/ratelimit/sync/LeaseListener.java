package com.ratelimit.gateway.ratelimit.sync;

import com.ratelimit.rules.Rule;

/** Told how each attempt to borrow tokens ended, for metrics. */
public interface LeaseListener {

    LeaseListener NONE = (rule, outcome) -> {
    };

    enum Outcome {
        /** Tokens were lent. */
        GRANTED,
        /** The shared bucket answered but lent nothing. */
        NOTHING,
        /** The call failed or timed out. */
        FAILED,
        /** The call was not made: the circuit breaker is open. */
        SKIPPED
    }

    /** Must not throw. */
    void leased(Rule rule, Outcome outcome);
}
