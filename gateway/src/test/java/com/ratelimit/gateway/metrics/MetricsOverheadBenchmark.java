package com.ratelimit.gateway.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.ratelimit.gateway.proxy.ProxyProperties;
import com.ratelimit.gateway.proxy.RouteTable;
import com.ratelimit.gateway.ratelimit.TestRules;
import com.ratelimit.gateway.ratelimit.api.Decision;
import com.ratelimit.rules.Rule;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * What recording the metrics costs one request, and what one scrape costs. A measurement, not a test of
 * behaviour, so it only runs when {@code RUN_BENCHMARKS=1} and asserts nothing about speed. Results go to
 * {@code build/benchmarks/}.
 *
 * <p>The "request" here is the recording an admitted, proxied request with two {@code STRICT} limit checks
 * causes: its route and total time, two limit decisions, two Redis calls and one downstream call.
 */
@EnabledIfEnvironmentVariable(named = "RUN_BENCHMARKS", matches = "1")
class MetricsOverheadBenchmark {

    private static final int RULES = 10;
    private static final int WARMUP = 300_000;
    private static final int PER_THREAD = 1_000_000;
    private static final int ROUNDS = 5;

    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final GatewayMetrics metrics = new GatewayMetrics(registry);
    private final RouteTable routes = RouteTable.of(new ProxyProperties(List.of(
            new ProxyProperties.RouteEntry("/api/images/**", "image-service", List.of(URI.create("http://a:1"))),
            new ProxyProperties.RouteEntry("/api/text/**", "text-service", List.of(URI.create("http://b:1")))),
            Duration.ofSeconds(1), Duration.ofSeconds(10),
            new ProxyProperties.Ejection(3, Duration.ofSeconds(10))), System::nanoTime);
    private final Rule[] rules = new Rule[RULES];

    private void recordOneRequest(int n) {
        // a spread of durations, so that different histogram buckets are hit
        long nanos = ThreadLocalRandom.current().nextLong(50_000, 20_000_000);
        for (int check = 0; check < 2; check++) {
            Rule rule = rules[(n + check) % RULES];
            metrics.called("token_bucket", null, nanos / 4);
            metrics.decision(rule, Decision.allowed(100, 99, 10), nanos / 3);
        }
        metrics.upstream("image-service", GatewayMetrics.UpstreamOutcome.OK, nanos / 2);
        String route = routes.patternFor("/api/images/cat.png").orElse("unmatched");
        metrics.request(route, "2xx", Duration.ofNanos(nanos));
    }

    private void run(int count) {
        for (int i = 0; i < count; i++) {
            recordOneRequest(i);
        }
    }

    /** @return nanoseconds of wall-clock time each thread spent per request */
    private double timePerRequest(int threads) throws Exception {
        var go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                all.add(pool.submit(() -> {
                    go.await();
                    run(PER_THREAD);
                    return null;
                }));
            }
            long start = System.nanoTime();
            go.countDown();
            for (Future<?> f : all) {
                f.get();
            }
            return (System.nanoTime() - start) / (double) PER_THREAD;
        }
    }

    @Test
    void measureTheCostOfRecordingAndOfAScrape() throws Exception {
        for (int i = 0; i < RULES; i++) {
            rules[i] = TestRules.tokenBucket(i + 1, 100, 10);
        }
        run(WARMUP);

        List<String> report = new ArrayList<>();
        int cores = Runtime.getRuntime().availableProcessors();
        for (int threads : new int[] {1, cores}) {
            List<Double> results = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                results.add(timePerRequest(threads));
            }
            results.sort(null);
            report.add(String.format("%2d thread(s), all recording without pause: %6.0f ns per request on each thread "
                    + "(median of %d rounds; %.0f to %.0f)", threads, results.get(ROUNDS / 2), ROUNDS,
                    results.getFirst(), results.getLast()));
        }

        var threadBean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threadBean.getCurrentThreadAllocatedBytes();
        run(PER_THREAD);
        report.add(String.format("memory allocated: %.0f bytes per request",
                (threadBean.getCurrentThreadAllocatedBytes() - before) / (double) PER_THREAD));

        String page = "";
        long[] scrapes = new long[200];
        for (int i = 0; i < scrapes.length; i++) {
            long start = System.nanoTime();
            page = registry.scrape();
            scrapes[i] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(scrapes);
        report.add(String.format("one scrape of the gateway's own metrics, %d rules: %.1f ms median, %d KB, %d lines",
                RULES, scrapes[scrapes.length / 2] / 1e6, page.length() / 1024, page.lines().count()));

        write(report);
        assertThat(page).contains("ratelimit_requests_total", "gateway_request_seconds_bucket");
    }

    private static void write(List<String> report) throws IOException {
        Path out = Path.of("build", "benchmarks", "metrics-overhead.txt");
        Files.createDirectories(out.getParent());
        Files.write(out, report);
        report.forEach(System.out::println);
    }
}
