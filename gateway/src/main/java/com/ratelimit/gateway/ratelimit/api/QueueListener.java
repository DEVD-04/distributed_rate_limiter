package com.ratelimit.gateway.ratelimit.api;

import com.ratelimit.rules.Rule;

/** Told while a leaky bucket holds a request on this node, for metrics. */
public interface QueueListener {

    QueueListener NONE = rule -> () -> {
    };

    /**
     * A request of this rule starts waiting for its turn.
     *
     * @return to be run, once, when its wait is over however it ends
     */
    Runnable waiting(Rule rule);
}
