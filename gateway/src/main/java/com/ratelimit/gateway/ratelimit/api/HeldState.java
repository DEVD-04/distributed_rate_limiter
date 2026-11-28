package com.ratelimit.gateway.ratelimit.api;

/**
 * A limiter that keeps state in this node's memory, and can say what it holds, for metrics. State kept in
 * Redis is not included.
 *
 * <p>Reporting must not count as using the state: otherwise reading the metrics would keep idle keys alive.
 */
public interface HeldState {

    /** Receives one call for every (rule, key) held. */
    interface Report {

        /** A key with a token balance: how many whole tokens this node could spend for it right now. */
        void tokens(long ruleId, long tokens);

        /** A key whose state has no token balance (a sliding window, a leaky bucket). */
        void key(long ruleId);
    }

    void reportHeldState(Report report);
}
