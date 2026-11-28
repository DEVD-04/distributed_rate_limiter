package com.ratelimit.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.ratelimit.gateway.GatewayApplication;
import com.ratelimit.gateway.proxy.StubUpstream;
import com.ratelimit.gateway.rules.LiveRuleResolver;
import com.ratelimit.rules.ApiKeyHash;
import com.ratelimit.rules.snapshot.ConfigSnapshot;
import com.ratelimit.rules.snapshot.SnapshotCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementServerProperties;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * A running gateway read the way Prometheus reads it: over HTTP, from its metrics port. The tests share
 * one gateway, so each compares the numbers before and after its own requests.
 */
class GatewayMetricsTests {

    private static final String USER = "user-who-must-not-appear";
    private static final String API_KEY = "api-key-that-must-not-appear";
    private static final String PRIVATE_PATH_PART = "customer-8675309";

    static StubUpstream upstream;
    static ConfigurableApplicationContext gateway;

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws IOException {
        upstream = new StubUpstream("images");
        gateway = new SpringApplicationBuilder(GatewayApplication.class).run(
                "--server.port=0",
                "--management.server.port=0",
                "--gateway.proxy.read-timeout=500ms",
                "--gateway.auth.api-keys[0].key-hash=" + ApiKeyHash.of(API_KEY),
                "--gateway.auth.api-keys[0].user-id=" + USER,
                "--gateway.auth.api-keys[0].tier=free",
                "--gateway.proxy.routes[0].pattern=/api/images/**",
                "--gateway.proxy.routes[0].service=images",
                "--gateway.proxy.routes[0].instances[0]=" + upstream.url(),
                "--gateway.proxy.routes[1].pattern=/api/gone/**",
                "--gateway.proxy.routes[1].service=gone",
                "--gateway.proxy.routes[1].instances[0]=" + nobodyListening(),
                // generous, so that these tests' requests are never refused by the rate limit
                "--gateway.ratelimit.rules[0].id=1",
                "--gateway.ratelimit.rules[0].name=open",
                "--gateway.ratelimit.rules[0].limit-by=USER",
                "--gateway.ratelimit.rules[0].endpoint-pattern=/api/**",
                "--gateway.ratelimit.rules[0].algorithm=TOKEN_BUCKET",
                "--gateway.ratelimit.rules[0].params.capacity=100000",
                "--gateway.ratelimit.rules[0].params.refill-per-sec=100000");
    }

    @AfterAll
    static void stop() {
        gateway.close();
        upstream.close();
    }

    private static String nobodyListening() {
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int mainPort() {
        return ((WebServerApplicationContext) gateway).getWebServer().getPort();
    }

    private static int metricsPort() {
        return Integer.parseInt(gateway.getEnvironment().getProperty("local.management.port"));
    }

    private static HttpResponse<String> get(int port, String path, String... headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new AssertionError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static HttpResponse<String> call(String path) {
        return get(mainPort(), path, "X-API-Key", API_KEY);
    }

    private static String scrape() {
        HttpResponse<String> response = get(metricsPort(), "/metrics");
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    /** The value of the first series with this name that has all these among its labels; 0 if there is none. */
    static double value(String scrape, String name, String... labels) {
        for (String line : scrape.split("\n")) {
            if (!line.startsWith(name + "{") && !line.startsWith(name + " ")) {
                continue;
            }
            boolean all = true;
            for (String label : labels) {
                all &= line.contains(label);
            }
            if (all) {
                return Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1).trim());
            }
        }
        return 0;
    }

    private static double requests(String scrape, String route, String statusClass) {
        return value(scrape, "gateway_request_seconds_count",
                "route=\"" + route + "\"", "status_class=\"" + statusClass + "\"");
    }

    private static double upstreamCalls(String scrape, String service, String outcome) {
        return value(scrape, "gateway_upstream_seconds_count",
                "service=\"" + service + "\"", "outcome=\"" + outcome + "\"");
    }

    private static double authFailures(String scrape, String reason) {
        return value(scrape, "gateway_auth_failures_total", "reason=\"" + reason + "\"");
    }

    // ---- where the metrics are ----

    @Test
    void metricsAreServedOnTheirOwnPortWithoutCredentialsOrRateLimits() {
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> response = get(metricsPort(), "/metrics");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("text/plain");
            assertThat(response.headers().firstValue("X-RateLimit-Policy")).isEmpty();
        }
        assertThat(scrape()).contains("# TYPE gateway_auth_failures_total counter", "jvm_memory_used_bytes");
    }

    @Test
    void theApiPortDoesNotServeMetrics() {
        HttpResponse<String> anonymous = get(mainPort(), "/metrics");
        HttpResponse<String> authenticated = call("/metrics");

        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(authenticated.statusCode()).as("just a path with no route").isEqualTo(404);
        assertThat(anonymous.body() + authenticated.body()).doesNotContain("jvm_memory", "gateway_request");
    }

    @Test
    void theMetricsPortServesNothingElse() {
        int reached = upstream.requests();

        assertThat(get(metricsPort(), "/api/images/a", "X-API-Key", API_KEY).statusCode()).isEqualTo(404);
        for (String path : new String[] {"/", "/health", "/env", "/beans", "/configprops", "/heapdump", "/shutdown"}) {
            assertThat(get(metricsPort(), path).statusCode()).as(path).isEqualTo(404);
        }

        assertThat(upstream.requests()).as("no proxying from the metrics port").isEqualTo(reached);
    }

    @Test
    void byDefaultOnlyThisMachineCanReadThem() {
        InetAddress address = gateway.getBean(ManagementServerProperties.class).getAddress();

        assertThat(address).isNotNull();
        assertThat(address.isLoopbackAddress()).isTrue();
    }

    // ---- requests ----

    @Test
    void everyRequestIsTimedByRouteAndStatusClassWhoeverAnswersIt() {
        String before = scrape();

        for (int i = 0; i < 3; i++) {
            assertThat(call("/api/images/" + PRIVATE_PATH_PART).statusCode()).isEqualTo(200);
        }
        assertThat(get(mainPort(), "/api/images/a").statusCode()).isEqualTo(401);  // refused by authentication
        assertThat(call("/api/images/a;x=1").statusCode()).isEqualTo(400);         // refused by the path guard
        assertThat(call("/nowhere/" + PRIVATE_PATH_PART).statusCode()).isEqualTo(404);

        String after = scrape();
        assertThat(requests(after, "/api/images/**", "2xx") - requests(before, "/api/images/**", "2xx")).isEqualTo(3);
        double refused = requests(after, "/api/images/**", "4xx") + requests(after, "unmatched", "4xx")
                - requests(before, "/api/images/**", "4xx") - requests(before, "unmatched", "4xx");
        assertThat(refused).isEqualTo(3);
        assertThat(requests(after, "unmatched", "4xx")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void aRequestTheWebServerItselfRefusesNeverReachesTheGatewaySoIsNotTimed() {
        double before = allRequests(scrape());

        // an encoded slash: Tomcat answers 400 before any filter runs
        HttpResponse<String> response = call("/api/images/..%2f..");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.headers().firstValue("X-Request-Id")).as("no filter ran").isEmpty();
        assertThat(allRequests(scrape())).isEqualTo(before);
    }

    private static double allRequests(String scrape) {
        return scrape.lines().filter(line -> line.startsWith("gateway_request_seconds_count{"))
                .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1))).sum();
    }

    @Test
    void theHistogramsHaveBucketsForTheDesignsLatencyGoals() {
        call("/api/images/a");

        String text = scrape();

        for (String bound : new String[] {"0.003", "0.01"}) {
            assertThat(value(text, "gateway_request_seconds_bucket", "route=\"/api/images/**\"",
                    "status_class=\"2xx\"", "le=\"" + bound + "\"")).as(bound).isGreaterThanOrEqualTo(0);
            assertThat(text).contains("le=\"" + bound + "\"");
        }
        assertThat(value(text, "gateway_request_seconds_sum", "route=\"/api/images/**\"", "status_class=\"2xx\""))
                .isPositive();
    }

    // ---- downstream services ----

    @Test
    void callsToServicesAreTimedByHowTheyEnded() {
        String before = scrape();

        call("/api/images/a");
        call("/api/images/status/404");  // an answer below 500 is the service working
        call("/api/images/status/500");
        assertThat(call("/api/images/slow").statusCode()).isEqualTo(504);
        assertThat(call("/api/gone/a").statusCode()).isEqualTo(502);

        String after = scrape();
        assertThat(upstreamCalls(after, "images", "ok") - upstreamCalls(before, "images", "ok")).isEqualTo(2);
        assertThat(upstreamCalls(after, "images", "server_error") - upstreamCalls(before, "images", "server_error"))
                .isEqualTo(1);
        assertThat(upstreamCalls(after, "images", "timeout") - upstreamCalls(before, "images", "timeout"))
                .isEqualTo(1);
        assertThat(upstreamCalls(after, "gone", "unreachable") - upstreamCalls(before, "gone", "unreachable"))
                .as("one instance, so no second attempt").isEqualTo(1);
        double waited = value(after, "gateway_upstream_seconds_sum", "service=\"images\"", "outcome=\"timeout\"")
                - value(before, "gateway_upstream_seconds_sum", "service=\"images\"", "outcome=\"timeout\"");
        assertThat(waited).isBetween(0.45, 2.0); // the 500 ms read timeout
    }

    // ---- authentication ----

    @Test
    void authenticationFailuresAreCountedByReasonAndEveryReasonExistsFromTheStart() {
        String before = scrape();
        for (String reason : new String[] {"missing_credentials", "malformed", "unsupported_algorithm", "unknown_kid",
                "bad_signature", "expired", "not_yet_valid", "invalid_claims", "unknown_api_key"}) {
            assertThat(before).contains("gateway_auth_failures_total{reason=\"" + reason + "\"}");
        }

        get(mainPort(), "/api/images/a");
        get(mainPort(), "/api/images/a", "X-API-Key", "wrong-" + API_KEY);
        get(mainPort(), "/api/images/a", "X-API-Key", "also wrong");
        get(mainPort(), "/api/images/a", "Authorization", "Basic abc");
        call("/api/images/a"); // succeeds, so counts nowhere

        String after = scrape();
        assertThat(authFailures(after, "missing_credentials") - authFailures(before, "missing_credentials"))
                .isEqualTo(1);
        assertThat(authFailures(after, "unknown_api_key") - authFailures(before, "unknown_api_key")).isEqualTo(2);
        assertThat(authFailures(after, "malformed") - authFailures(before, "malformed")).isEqualTo(1);
    }

    // ---- rules ----

    @Test
    void theRulesVersionIsZeroUntilPublishedRulesApplyAndThenTheirs() {
        assertThat(scrape()).contains("ratelimit_rules_version 0.0");

        // the same configuration as in force, so that other tests are unaffected, under version 7
        var rules = gateway.getBean(LiveRuleResolver.class);
        String published = SnapshotCodec.encode(new ConfigSnapshot(7,
                rules.configured().rules().stream().filter(rule -> rule.ruleId() > 0).toList(),
                List.of(new ConfigSnapshot.ApiKeyEntry(ApiKeyHash.of(API_KEY), USER, "free"))));
        assertThat(rules.apply(published, LiveRuleResolver.Source.REDIS)).isEqualTo(LiveRuleResolver.Outcome.APPLIED);

        assertThat(scrape()).contains("ratelimit_rules_version 7.0");
    }

    // ---- what must never be there ----

    @Test
    void nothingAClientSentBecomesALabel() {
        get(mainPort(), "/api/images/" + PRIVATE_PATH_PART + "?token=" + PRIVATE_PATH_PART,
                "X-API-Key", API_KEY, "X-Request-Id", "request-id-" + PRIVATE_PATH_PART,
                "X-Forwarded-For", "203.0.113.77");
        get(mainPort(), "/" + PRIVATE_PATH_PART, "X-API-Key", "wrong-" + API_KEY);

        String text = scrape();

        assertThat(text).doesNotContain(USER, API_KEY, ApiKeyHash.of(API_KEY), PRIVATE_PATH_PART, "203.0.113.77");
        assertThat(text).as("Spring's own request metric, with labels outside the allowed set")
                .doesNotContain("http_server_requests");
        // our own metrics use only the labels the design allows (and status_class, which it names)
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
