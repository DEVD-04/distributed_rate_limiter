package com.ratelimit.gateway.redis;

/**
 * Told about every script call that was actually made to Redis, for metrics. Calls the circuit breaker
 * skipped never reached Redis and are not reported: their near-zero times would hide how slow Redis is.
 */
public interface RedisCallListener {

    RedisCallListener NONE = (script, failure, nanos) -> {
    };

    /**
     * @param script  the script's name
     * @param failure what the call threw, or {@code null} if it succeeded
     * @param nanos   how long it took
     */
    void called(String script, RuntimeException failure, long nanos);
}
