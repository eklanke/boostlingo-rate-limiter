package com.boostlingo.ratelimit;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * HTTP admission boundary that translates request identity and limiter decisions into responses.
 *
 * <p>The request order is public health handling, demo-key lookup, canonical route
 * resolution, atomic quota admission, then the downstream handler. Authentication and
 * routing failures consume no business quota. Only an allowed decision invokes the chain.
 *
 * <p>The limiter remains independent of HTTP: this filter maps quota exhaustion to 429
 * and state-capacity exhaustion to 503. It writes responses after the limiter releases
 * its monitor. Business handlers contain no quota logic.
 */
public final class RateLimitFilter extends Filter {
    /** Immutable server-side mapping from allowlisted demo keys to trusted clients. */
    private final Map<String, Client> clients;
    /** Shared admission engine used by all requests on this context. */
    private final InMemoryRateLimiter limiter;
    /** Window duration included in quota-violation response details. */
    private final int windowSeconds;

    /**
     * Connects the HTTP boundary to validated identities and one shared limiter instance.
     *
     * @param config immutable identity lookup and configured window duration
     * @param limiter admission engine protecting the business routes
     */
    public RateLimitFilter(AppConfig config, InMemoryRateLimiter limiter) {
        this.clients = config.clientsByApiKey();
        this.limiter = limiter;
        this.windowSeconds = config.windowSeconds();
    }

    /**
     * Describes this filter to the JDK HTTP server.
     *
     * @return a description of the two protected quota scopes
     */
    @Override public String description() { return "Atomic per-org and per-endpoint rate limits"; }

    /**
     * Admits a registered business request or completes its exchange with an error response.
     *
     * <p>GET and HEAD health checks are public and unmetered. Other requests require
     * exactly one recognized API-key header value. Unknown resources and unsupported
     * methods are rejected before counters are touched. Admitted requests remain charged
     * if the downstream chain subsequently fails.
     *
     * @param exchange current HTTP request and response
     * @param chain remaining filters and business handler
     * @throws IOException if a response cannot be written or downstream handling fails
     */
    @Override public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("/health".equals(path) && ("GET".equals(method) || "HEAD".equals(method))) {
            // Health checks bypass identity, quota state, and the business handler.
            JsonResponse.send(exchange, 200, "{\"status\":\"ok\"}");
            return;
        }
        // Demo-only identity: allowlisted keys select server-side org and policy, not arbitrary headers.
        List<String> apiKeys = exchange.getRequestHeaders().get("X-API-Key");
        Client client = apiKeys == null || apiKeys.size() != 1 ? null : clients.get(apiKeys.get(0));
        if (client == null) {
            JsonResponse.send(exchange, 401, "{\"error\":\"invalid_api_key\"}");
            return;
        }
        var endpoint = Endpoint.resolve(method, path);
        if (endpoint.isEmpty()) {
            // Known path + unsupported method is 405; an unknown resource is 404.
            boolean knownPath = Endpoint.hasPath(path);
            if (knownPath) exchange.getResponseHeaders().set("Allow", Endpoint.allowedMethods(path));
            JsonResponse.send(exchange, knownPath ? 405 : 404,
                    knownPath ? "{\"error\":\"method_not_allowed\"}" : "{\"error\":\"not_found\"}");
            return;
        }
        InMemoryRateLimiter.Decision decision = limiter.acquire(client, endpoint.get());
        if (decision.allowed()) {
            // Admission has consumed both quotas, and the limiter's lock is already released.
            chain.doFilter(exchange);
            return;
        }
        exchange.getResponseHeaders().set("Retry-After", Long.toString(decision.retryAfterSeconds()));
        if (decision.status() == InMemoryRateLimiter.Status.CAPACITY_UNAVAILABLE) {
            // A full counter map is a service-capacity issue, not a client's exceeded quota.
            JsonResponse.send(exchange, 503, "{\"error\":\"rate_limiter_capacity_exceeded\","
                    + "\"retryAfterSeconds\":" + decision.retryAfterSeconds() + "}");
            return;
        }
        String scopes = decision.violations().stream().map(InMemoryRateLimiter.Violation::scope)
                .collect(Collectors.joining(","));
        // HEAD has no response body, so scopes remain visible in a response header.
        exchange.getResponseHeaders().set("X-RateLimit-Violations", scopes);
        // Serialize every exhausted scope; a request can exceed both ceilings simultaneously.
        String violations = decision.violations().stream().map(v ->
                "{\"scope\":" + JsonResponse.quote(v.scope()) + ",\"limit\":" + v.limit()
                + ",\"windowSeconds\":" + windowSeconds
                + (v.endpoint() == null ? "" : ",\"endpoint\":" + JsonResponse.quote(v.endpoint())) + "}")
                .collect(Collectors.joining(","));
        JsonResponse.send(exchange, 429, "{\"error\":\"rate_limit_exceeded\",\"violations\":["
                + violations + "],\"retryAfterSeconds\":" + decision.retryAfterSeconds() + "}");
    }
}
