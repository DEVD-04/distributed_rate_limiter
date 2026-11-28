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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Leaky queues, token borrowing and the state a node holds, in running gateways. */
@Testcontainers
class GatewayStateMetricsTests {

    private static final String USER = "state-user-who-must-not-appear";
    private static final String API_KEY = "state-api-key-that-must-not-appear";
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
                "--gateway.redis.command-timeout=500ms",
                "--gateway.auth.api-keys[0].key-hash=" + ApiKeyHash.of(API_KEY),
                "--gateway.auth.api-keys[0].user-id=" + USER,
                "--gateway.auth.api-keys[0].tier=free",
                "--gateway.proxy.routes[0].pattern=/api/images/**",
                "--gateway.proxy.routes[0].service=images",
                "--gateway.proxy.routes[0].instances[0]=" + upstream.url()));
        args.addAll(ruleArgs);
        args.addAll(List.of(extra));
        ConfigurableApplicationContext gateway =
                new SpringApplicationBuilder(GatewayApplication.class).run(args.toArray(String[]::new));
        gateways.add(gateway);
        return gateway;
    }

    private String get(int port, String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-API-Key", API_KEY).timeout(Duration.ofSeconds(15)).build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        } catch (IOException e) {
            throw new AssertionError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private void send(ConfigurableApplicationContext gateway, String ruleName, int requests) {
        int port = ((WebServerApplicationContext) gateway).getWebServer().getPort();
        for (int i = 0; i < requests; i++) {
            get(port, "/api/images/" + ruleName + "/a");
        }
    }

    private String scrape(ConfigurableApplicationContext gateway) {
        return get(Integer.parseInt(gateway.getEnvironment().getProperty("local.management.port")), "/metrics");
    }

    /** Counts the held state now, then reads the metrics. */
    private String countAndScrape(ConfigurableApplicationContext gateway) {
        gateway.getBean(HeldStateMetrics.class).refresh();
        return scrape(gateway);
    }

    private static double of(String scrape, String metric, String rule) {
        return value(scrape, metric, "rule=\"" + rule + "\"");
    }

    private static double leases(String scrape, String rule, String outcome) {
        return value(scrape, "ratelimit_lease_requests_total", "rule=\"" + rule + "\"", "outcome=\"" + outcome + "\"");
    }

    @Test
    void theLeakyQueueShowsWhoIsWaitingAndHowLongTheyWereToldToWait() {
        userRule("queue", "algorithm=LEAKY_BUCKET_QUEUE", "params.drain-per-sec=1", "params.queue-capacity=3");
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url());
            send(gateway, "warm-up", 1); // the first request of a gateway is slow

            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 3; i++) {
                    pool.submit(() -> send(gateway, "queue", 1)); // turns at 0, 1 and 2 s
                }
                await().atMost(Duration.ofSeconds(1))
                        .until(() -> of(scrape(gateway), "ratelimit_queue_depth", "queue") == 2);
                await().atMost(Duration.ofSeconds(3))
                        .until(() -> of(scrape(gateway), "ratelimit_queue_depth", "queue") == 1);
            }

            String text = scrape(gateway);
            assertThat(of(text, "ratelimit_queue_depth", "queue")).as("nobody is left waiting").isZero();
            assertThat(of(text, "ratelimit_queue_wait_seconds_count", "queue")).isEqualTo(3);
            assertThat(of(text, "ratelimit_queue_wait_seconds_sum", "queue"))
                    .as("about 0 + 1 + 2 s").isBetween(2.5, 3.01);
        }
    }

    @Test
    void borrowingShowsWhatWasAskedAndWhatTheNodeIsHolding() {
        userRule("leased", "algorithm=TOKEN_BUCKET", "mode=LOCAL_SYNC", "params.capacity=100", NO_REFILL);
        userRule("used-up", "algorithm=TOKEN_BUCKET", "mode=LOCAL_SYNC", "params.capacity=2", NO_REFILL);
        try (var redis = new LateRedis()) {
            redis.start();
            // batches of 50, spendable for a minute, and no refills in the background
            var gateway = startGateway(redis.url(), "--gateway.lease.min-batch=50", "--gateway.lease.horizon=30s",
                    "--gateway.lease.refill-below=0");
            assertThat(countAndScrape(gateway)).doesNotContain("ratelimit_active_keys{");

            send(gateway, "leased", 3);
            send(gateway, "used-up", 4);
            String text = countAndScrape(gateway);

            assertThat(leases(text, "leased", "granted")).isEqualTo(1);
            assertThat(of(text, "ratelimit_active_keys", "leased")).isEqualTo(1);
            assertThat(of(text, "ratelimit_active_tokens", "leased")).as("50 borrowed, 3 spent").isEqualTo(47);
            assertThat(leases(text, "used-up", "granted")).isPositive();
            assertThat(of(text, "ratelimit_active_tokens", "used-up")).isZero();
            assertThat(of(text, "ratelimit_sync_lag_seconds", "leased")).isZero();
            assertThat(text).as("STRICT state is in Redis")
                    .doesNotContain("ratelimit_active_keys{rule=\"ip-open\"}");
        }
    }

    @Test
    void anOutageShowsAsFailedBorrowingAGrowingLagAndLocalLimitsHeld() throws InterruptedException {
        userRule("leased", "algorithm=TOKEN_BUCKET", "mode=LOCAL_SYNC", "params.capacity=1000", NO_REFILL);
        userRule("window", "algorithm=SLIDING_WINDOW_LOG", "params.limit=50", "params.window-ms=60000");
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url(), "--gateway.redis.breaker.open-for=1s",
                    "--gateway.lease.horizon=100ms");
            send(gateway, "leased", 1);
            redis.stopServer();
            Thread.sleep(300); // what was borrowed expires

            for (int i = 0; i < 40; i++) {
                send(gateway, "leased", 1);
                Thread.sleep(20);
            }
            send(gateway, "window", 3);
            String first = countAndScrape(gateway);
            double lag = of(first, "ratelimit_sync_lag_seconds", "leased");
            Thread.sleep(1_000);
            double later = of(scrape(gateway), "ratelimit_sync_lag_seconds", "leased");

            assertThat(leases(first, "leased", "failed") + leases(first, "leased", "skipped")).isGreaterThan(10);
            assertThat(leases(first, "leased", "skipped")).as("once the breaker opened").isPositive();
            assertThat(lag).isGreaterThan(0.7);
            assertThat(later).isGreaterThanOrEqualTo(lag + 0.9);
            // the local fallback limits are state this node now holds
            assertThat(of(first, "ratelimit_active_keys", "window")).isEqualTo(1);
            assertThat(first).as("a window has no token balance")
                    .doesNotContain("ratelimit_active_tokens{rule=\"window\"}");
            assertThat(of(first, "ratelimit_active_keys", "leased")).as("borrowed-token state and fallback bucket")
                    .isEqualTo(2);

            redis.startServerAgain();
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(() -> {
                send(gateway, "leased", 1);
                return of(scrape(gateway), "ratelimit_sync_lag_seconds", "leased") == 0;
            });
        }
    }

    @Test
    void theHeldStateIsCountedByItselfEveryFewSeconds() {
        userRule("memory", "algorithm=TOKEN_BUCKET", "params.capacity=10", NO_REFILL);
        var gateway = startGateway("");

        send(gateway, "memory", 4);

        await().atMost(Duration.ofSeconds(8))
                .until(() -> of(scrape(gateway), "ratelimit_active_tokens", "memory") == 6);
        assertThat(of(scrape(gateway), "ratelimit_active_keys", "memory")).isEqualTo(1);
    }

    @Test
    void noneOfTheseMetricsCarriesAnythingFromTheClient() {
        userRule("leased", "algorithm=TOKEN_BUCKET", "mode=LOCAL_SYNC", "params.capacity=100", NO_REFILL);
        userRule("queue", "algorithm=LEAKY_BUCKET_QUEUE", "params.drain-per-sec=20", "params.queue-capacity=10");
        try (var redis = new LateRedis()) {
            redis.start();
            var gateway = startGateway(redis.url());
            send(gateway, "leased", 2);
            send(gateway, "queue", 3);

            String text = countAndScrape(gateway);

            assertThat(text).contains("ratelimit_queue_depth{", "ratelimit_queue_wait_seconds_count{",
                    "ratelimit_lease_requests_total{", "ratelimit_sync_lag_seconds{", "ratelimit_active_keys{",
                    "ratelimit_active_tokens{");
            assertThat(text).doesNotContain(USER, API_KEY, ApiKeyHash.of(API_KEY));
            Matcher labels = Pattern.compile("(?m)^(?:gateway|ratelimit)_\\w+\\{([^}]*)}").matcher(text);
            while (labels.find()) {
                Matcher name = Pattern.compile("(\\w+)=").matcher(labels.group(1));
                while (name.find()) {
                    assertThat(name.group(1)).isIn("route", "status_class", "service", "outcome", "reason", "le",
                            "rule", "decision", "mode", "failure_mode", "script", "name");
                }
            }
        }
    }
}
