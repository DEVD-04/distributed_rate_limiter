package com.ratelimit.gateway.metrics;

import com.ratelimit.gateway.proxy.RouteTable;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Times every request, whichever part of the pipeline answers it: refused ones count too. It runs just
 * after the request id is assigned, so everything else is inside the measurement.
 *
 * <p>A request that ends in an exception (a downstream service breaking off mid-body, a client going
 * away) is counted as {@code aborted}, whatever status had already been sent.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestMetricsFilter extends OncePerRequestFilter {

    static final String UNMATCHED = "unmatched";
    static final String ABORTED = "aborted";

    private final GatewayMetrics metrics;
    private final RouteTable routes;

    public RequestMetricsFilter(GatewayMetrics metrics, RouteTable routes) {
        this.metrics = metrics;
        this.routes = routes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        String statusClass = ABORTED;
        try {
            chain.doFilter(request, response);
            statusClass = response.getStatus() / 100 + "xx";
        } finally {
            metrics.request(route(request), statusClass, Duration.ofNanos(System.nanoTime() - start));
        }
    }

    private String route(HttpServletRequest request) {
        try {
            return routes.patternFor(request.getRequestURI()).orElse(UNMATCHED);
        } catch (IllegalArgumentException e) {
            return UNMATCHED; // a path too malformed to parse, which is refused further in
        }
    }
}
