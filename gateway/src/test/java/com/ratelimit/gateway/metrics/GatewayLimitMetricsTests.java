package com.ratelimit.gateway.metrics;

import static com.ratelimit.gateway.metrics.GatewayMetricsTests.value;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.ratelimit.gateway.GatewayApplication;
import com.ratelimit.gateway.proxy.StubUpstream;
import com.ratelimit.gateway.redis.LateRedis;
import com.ratelimit.rules.ApiKeyHash;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The limit and Redis metrics of running gateways: each outcome is made to happen and then counted. Every
 * request passes two stages, an IP rule that never refuses and the rule under test.
 */
@Testcontainers
class GatewayLimitMetricsTests {

    private static final String API_KEY = "limit-metrics-test-key";
    private static final String NO_REFILL = "params.refill-per-sec=0.000001";

    static StubUpstream upstream;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<ConfigurableApplicationContext> gateways = new ArrayList<>();
    private final List<String> ruleArgs = new ArrayList<>();
    private int rules;

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = new StubUpstream("images");
    }

    @AfterAll
    static void stopUpstream() {
        upstream.close();
    }

    @AfterEach
    void stopGateways() {
        gateways.forEach(ConfigurableApplicationContext::close);
    }

    private void rule(String name, String limitBy, String pattern, String... settings) {
        String prefix = "--gateway.ratelimit.rules[" + rules++ + "].";
        ruleArgs.addAll(List.of(prefix + "id=" + (100 + rules), prefix + "name=" + name, prefix + "limit-by=" + limitBy,
                prefix + "endpoint-pattern=" + pattern));
        for (String setting : settings) {
            ruleArgs.add(prefix + setting);
        }
    }

    /** A user rule for {@code /api/images/<name>/**}. */
    private void userRule(String name, String... settings) {
        rule(name, "USER", "/api/images/" + name + "/**", settings);
    }

    private ConfigurableApplicationContext startGateway(String redisUrl, String... extra) {
        rule("ip-open", "IP", "/**", "algorithm=TOKEN_BUCKET", "failure-mode=FAIL_OPEN",
                "params.capacity=1000000", "params.refill-per-sec=1000000");
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--management.server.port=0",
                "--gateway.redis.url=" + redisUrl,
                "--gateway.auth.api-keys[0].key-hash=" + ApiKeyHash.of(API_KEY),
                "--gateway.auth.api-keys[0].user-id=alice",
                "--gateway.auth.api-keys[0].tier=free",
                "--gateway.proxy.routes[0].pattern=/api/images/**",
                "--gateway.proxy.routes[0].service=images",
                "--gateway.proxy.routes[0].instances[0]=" + upstream.url()));
        args.addAll(ruleArgs);
        args.addAll(List.of(extra));
        // only if the test sets none: an option given twice becomes one value, "500ms,100ms"
        if (args.stream().noneMatch(arg -> arg.startsWith("--gateway.redis.command-timeout="))) {
            args.add("--gateway.redis.command-timeout=500ms"); // generous, so a busy machine does not time out
        }
        ConfigurableApplicationContext gateway =
                new SpringApplicationBuilder(GatewayApplication.class).run(args.toArray(String[]::new));
        gateways.add(gateway);
        return gateway;
    }

    private int status(ConfigurableApplicationContext gateway, String ruleName) {
        int port = ((WebServerApplicationContext) gateway).getWebServer().getPort();
        return get(port, "/api/images/" + ruleName + "/a").statusCode();
    }

    private HttpResponse<String> get(int port, String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-API-Key", API_KEY).timeout(Duration.ofSeconds(10)).build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new AssertionError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private void send(ConfigurableApplicationContext gateway, String ruleName, int requests) {
        for (int i = 0; i < requests; i++) {
            status(gateway, ruleName);
        }
    }

    private String scrape(ConfigurableApplicationContext gateway) {
        return get(Integer.parseInt(gateway.getEnvironment().getProperty("local.management.port")), "/metrics").body();
    }

    private static double decisions(String scrape, String rule, String decision, String reason) {
        return value(scrape, "ratelimit_requests_total",
                "rule=\"" + rule + "\"", "decision=\"" + decision + "\"", "reason=\"" + reason + "\"");
    }

    private static double redisCalls(String scrape, String script, String outcome) {
        return value(scrape, "ratelimit_redis_call_seconds_count",
                "script=\"" + script + "\"", "outcome=\"" + outcome + "\"");
    }

    private static double fallbacks(String scrape, String rule, String failureMode) {
        return value(scrape, "ratelimit_fallback_total",
                "rule=\"" + rule + "\"", "failure_mode=\"" + failureMode + "\"");
    }

    private static double breakerState(String scrape) {
        return value(scrape, "ratelimit_circuit_breaker_state", "name=\"redis\"");
    }

    // ---- with Redis healthy ----

    @Test
    void decisionsAndTheRedisCallsBehindThemAreCounted() {
        userRule("bucket", "algorithm=TOKEN_BUCKET", "params.capacity=3", NO_REFILL);
        userRule("window", "algorithm=SLIDING_WINDOW_LOG", "params.limit=2", "params.window-ms=60000");
        userRule("leased", "algorithm=TOKEN_BUCKET", "mode=LOCAL_SYNC", "params.capacity=100", NO_REFILL);
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url());

            send(gateway, "bucket", 5);
            send(gateway, "window", 3);
            send(gateway, "leased", 4);
            String text = scrape(gateway);

            assertThat(decisions(text, "bucket", "allowed", "allowed")).isEqualTo(3);
            assertThat(decisions(text, "bucket", "rejected", "limit_exceeded")).isEqualTo(2);
            assertThat(decisions(text, "window", "allowed", "allowed")).isEqualTo(2);
            assertThat(decisions(text, "window", "rejected", "limit_exceeded")).isEqualTo(1);
            assertThat(decisions(text, "leased", "allowed", "allowed")).isEqualTo(4);
            assertThat(decisions(text, "ip-open", "allowed", "allowed")).as("the other stage").isEqualTo(12);
            assertThat(value(text, "ratelimit_requests_total", "rule=\"leased\"", "mode=\"local_sync\"")).isPositive();
            assertThat(value(text, "ratelimit_decision_seconds_count", "rule=\"bucket\"", "mode=\"strict\""))
                    .isEqualTo(5);
            assertThat(value(text, "ratelimit_decision_seconds_sum", "rule=\"bucket\"")).isPositive();

            // one call per STRICT decision: 5 for the bucket, and 12 for the IP rule, itself a token bucket
            assertThat(redisCalls(text, "token_bucket", "ok")).isEqualTo(17);
            assertThat(redisCalls(text, "sliding_window", "ok")).isEqualTo(3);
            assertThat(redisCalls(text, "token_lease", "ok")).as("fewer than the 4 requests").isBetween(1.0, 3.0);
            assertThat(redisCalls(text, "node_heartbeat", "ok")).isPositive();
            assertThat(text).as("nothing was decided without Redis").doesNotContain("ratelimit_fallback_total{");
            assertThat(breakerState(text)).isZero();
            assertThat(value(text, "ratelimit_circuit_breaker_openings_total", "name=\"redis\"")).isZero();
        }
    }

    @Test
    void aQueuedRequestCountsAsQueuedAndItsWaitIsNotDecisionTime() {
        userRule("queue", "algorithm=LEAKY_BUCKET_QUEUE", "params.drain-per-sec=5", "params.queue-capacity=5");
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url());
            long start = System.nanoTime();

            send(gateway, "queue", 4); // one after another: the first goes at once, the rest wait about 200 ms

            double elapsed = (System.nanoTime() - start) / 1e9;
            String text = scrape(gateway);
            assertThat(decisions(text, "queue", "allowed", "allowed")).isEqualTo(1);
            assertThat(decisions(text, "queue", "queued", "allowed")).isEqualTo(3);
            assertThat(elapsed).as("they did wait").isGreaterThan(0.5);
            assertThat(value(text, "ratelimit_decision_seconds_sum", "rule=\"queue\""))
                    .as("most of that time is not counted as deciding").isLessThan(elapsed - 0.4);
            assertThat(redisCalls(text, "leaky_bucket", "ok")).isEqualTo(4);
        }
    }

    @Test
    void aFullQueueCountsAsRejected() throws InterruptedException, ExecutionException {
        userRule("short", "algorithm=LEAKY_BUCKET_QUEUE", "params.drain-per-sec=1", "params.queue-capacity=1");
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url());
            send(gateway, "other", 1); // the first request of a gateway is slow; keep it out of the burst

            var statuses = new TreeMap<Integer, Integer>();
            List<Future<Integer>> sent = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 5; i++) {
                    sent.add(pool.submit(() -> status(gateway, "short")));
                }
            }
            for (Future<Integer> one : sent) {
                statuses.merge(one.get(), 1, Integer::sum);
            }

            String text = scrape(gateway);
            double admitted = decisions(text, "short", "allowed", "allowed") + decisions(text, "short", "queued", "allowed");
            assertThat(admitted).isEqualTo(statuses.get(200).doubleValue());
            assertThat(decisions(text, "short", "rejected", "queue_full"))
                    .isEqualTo(statuses.get(429).doubleValue()).isPositive();
        }
    }

    // ---- without Redis ----

    @Test
    void anOutageShowsAsFailedCallsAnOpenBreakerAndDecisionsMadeWithoutRedis() {
        userRule("open", "algorithm=TOKEN_BUCKET", "failure-mode=FAIL_OPEN", "params.capacity=5", NO_REFILL);
        userRule("closed", "algorithm=TOKEN_BUCKET", "failure-mode=FAIL_CLOSED", "params.capacity=5", NO_REFILL);
        userRule("shared", "algorithm=TOKEN_BUCKET", "failure-mode=LOCAL_FALLBACK", "params.capacity=5", NO_REFILL);
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url(), "--gateway.redis.breaker.open-for=60s");
            redis.stopServer();

            send(gateway, "open", 20);
            send(gateway, "closed", 8);
            send(gateway, "shared", 8);
            String text = scrape(gateway);

            assertThat(fallbacks(text, "open", "fail_open")).isEqualTo(20);
            assertThat(fallbacks(text, "closed", "fail_closed")).isEqualTo(8);
            assertThat(fallbacks(text, "shared", "local_fallback")).isEqualTo(8);
            assertThat(fallbacks(text, "ip-open", "fail_open")).isEqualTo(36);
            assertThat(decisions(text, "open", "allowed", "limiter_unavailable")).isEqualTo(20);
            assertThat(decisions(text, "closed", "rejected", "failed_closed")).isEqualTo(8);
            assertThat(decisions(text, "shared", "allowed", "allowed")).isEqualTo(5);
            assertThat(decisions(text, "shared", "rejected", "limit_exceeded")).isEqualTo(3);
            assertThat(breakerState(text)).isEqualTo(1);
            assertThat(value(text, "ratelimit_circuit_breaker_openings_total", "name=\"redis\"")).isEqualTo(1);
            double failed = redisCalls(text, "token_bucket", "error") + redisCalls(text, "token_bucket", "timeout");
            assertThat(failed).as("only until the breaker opened").isBetween(1.0, 20.0);

            send(gateway, "open", 20);

            String later = scrape(gateway);
            assertThat(fallbacks(later, "open", "fail_open")).isEqualTo(40);
            assertThat(redisCalls(later, "token_bucket", "error") + redisCalls(later, "token_bucket", "timeout"))
                    .as("skipped calls are not calls").isEqualTo(failed);
        }
    }

    @Test
    void aFrozenRedisShowsAsTimeoutsAndTheBreakerAsClosedAgainAfterwards() {
        userRule("open", "algorithm=TOKEN_BUCKET", "failure-mode=FAIL_OPEN", "params.capacity=1000", NO_REFILL);
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url(), "--gateway.redis.command-timeout=100ms",
                    "--gateway.redis.breaker.open-for=1s");
            send(gateway, "open", 3);

            redis.freeze();
            send(gateway, "open", 20);
            String frozen = scrape(gateway);

            assertThat(redisCalls(frozen, "token_bucket", "timeout")).isPositive();
            assertThat(value(frozen, "ratelimit_redis_call_seconds_sum", "script=\"token_bucket\"", "outcome=\"timeout\""))
                    .as("each waited the 100 ms timeout")
                    .isGreaterThanOrEqualTo(0.095 * redisCalls(frozen, "token_bucket", "timeout"));
            assertThat(breakerState(frozen)).as("open, or trying").isIn(1.0, 2.0);

            redis.unfreeze();

            await().atMost(Duration.ofSeconds(10)).until(() -> breakerState(scrape(gateway)) == 0);
            assertThat(value(scrape(gateway), "ratelimit_circuit_breaker_openings_total", "name=\"redis\""))
                    .as("one outage, however many rounds of trials").isEqualTo(1);
        }
    }

    @Test
    void withoutRedisThereAreDecisionsButNoBreaker() {
        userRule("memory", "algorithm=TOKEN_BUCKET", "params.capacity=2", NO_REFILL);
        var gateway = startGateway("");

        send(gateway, "memory", 3);
        String text = scrape(gateway);

        assertThat(decisions(text, "memory", "allowed", "allowed")).isEqualTo(2);
        assertThat(decisions(text, "memory", "rejected", "limit_exceeded")).isEqualTo(1);
        assertThat(text).doesNotContain("ratelimit_circuit_breaker", "ratelimit_redis_call", "ratelimit_fallback");
    }
}
