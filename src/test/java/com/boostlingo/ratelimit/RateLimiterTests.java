package com.boostlingo.ratelimit;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Executable walkthrough of quota semantics, configuration validation, and HTTP integration.
 *
 * <p>Read the direct engine tests first, then the coordinated worker tests, configuration
 * checks, and finally the {@code http...} tests. Engine tests use an injected nanosecond
 * clock so window boundaries require no sleeps. HTTP tests bind real ephemeral loopback
 * ports and verify both responses and whether business handling was reached.
 *
 * <p>Each scenario owns its limiter or server. Shared helpers construct fixtures and make
 * assertions explicit; an {@link AssertionError} fails a JUnit test without JVM assertion
 * flags. Servers, worker pools, and temporary configuration files are cleaned up on failure.
 */
public final class RateLimiterTests {
    /** Shared HTTP transport; quota state belongs to each test's separately created server. */
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();

    /**
     * Fails a scenario when an invariant is false, independently of the JVM's {@code -ea} flag.
     *
     * @param condition invariant that must hold
     * @param message explanation included in the failing assertion
     * @throws AssertionError if {@code condition} is false
     */
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /**
     * Builds a trusted client with explicit quotas so each test controls its limiting ceiling.
     *
     * @param id organization identifier
     * @param total organization-wide allowance
     * @param read allowance for each read endpoint
     * @param write allowance for each write endpoint, strictly below {@code read}
     * @return a client with a validated effective policy
     */
    private static Client client(String id, int total, int read, int write) {
        return new Client(id, new Policy(total, read, write));
    }

    /**
     * Creates the common one-minute engine fixture with enough state for 1000 organizations.
     *
     * @param clock mutable nanosecond reading controlled by the test
     * @return an empty limiter whose origin is the clock's current value
     */
    private static InMemoryRateLimiter limiter(AtomicLong clock) {
        return new InMemoryRateLimiter(60, 1000, clock::get);
    }

    /**
     * Consumes an expected number of allowed requests, failing at the first unexpected denial.
     *
     * @param l limiter under test
     * @param c trusted organization and policy
     * @param e endpoint whose quota should be consumed
     * @param n number of expected admissions
     */
    private static void admit(InMemoryRateLimiter l, Client c, Endpoint e, int n) {
        for (int i = 0; i < n; i++) check(l.acquire(c, e).allowed(), "Request " + i + " should pass");
    }

    /**
     * Exhausts one organization's total across routes and proves another organization is isolated.
     * The read ceiling remains above the total so the first rejection must have organization scope.
     */
    @Test
    void orgThresholdAndIsolation() {
        var l = limiter(new AtomicLong());
        Client a = client("a", 3, 10, 2);
        admit(l, a, Endpoint.GET_ITEMS, 3);
        var denied = l.acquire(a, Endpoint.GET_ITEM);
        check(!denied.allowed() && denied.violations().get(0).scope().equals("org"), "Org limit");
        check(l.acquire(client("b", 3, 10, 2), Endpoint.GET_ITEMS).allowed(), "Org isolation");
    }

    /**
     * Proves the engine enforces each supplied effective total for standard, premium, and custom clients.
     * Configuration inheritance itself is checked separately by {@link #loadConfig()}.
     */
    @Test
    void premiumAndOrgOverride() {
        var l = limiter(new AtomicLong());
        Client standard = client("standard", 2, 10, 1);
        Client premium = client("premium", 4, 10, 2);
        Client custom = client("custom", 3, 10, 1);
        admit(l, standard, Endpoint.GET_ITEMS, 2);
        admit(l, premium, Endpoint.GET_ITEMS, 4);
        admit(l, custom, Endpoint.GET_ITEMS, 3);
        check(!l.acquire(standard, Endpoint.GET_ITEMS).allowed(), "Standard threshold");
        check(!l.acquire(premium, Endpoint.GET_ITEMS).allowed(), "Premium threshold");
        check(!l.acquire(custom, Endpoint.GET_ITEMS).allowed(), "Override threshold");
    }

    /**
     * Exhausts POST while PUT and GET remain available, then reaches the total shared by all routes.
     * This distinguishes independent method/template buckets from the organization-wide ceiling.
     */
    @Test
    void endpointIsolation() {
        var l = limiter(new AtomicLong());
        Client c = client("a", 5, 10, 2);
        admit(l, c, Endpoint.POST_ITEMS, 2);
        check(!l.acquire(c, Endpoint.POST_ITEMS).allowed(), "POST exhausted");
        admit(l, c, Endpoint.PUT_ITEM, 2);
        check(l.acquire(c, Endpoint.GET_ITEMS).allowed(), "Read after writes");
        check(!l.acquire(c, Endpoint.GET_ITEM).allowed(), "All routes share total");
    }

    /**
     * Repeatedly rejects exhausted writes and proves the remaining total can still fund reads.
     * A final request to an unused write endpoint reports only the exhausted organization total.
     */
    @Test
    void denialChargesNeither() {
        var l = limiter(new AtomicLong());
        Client c = client("a", 4, 10, 2);
        admit(l, c, Endpoint.POST_ITEMS, 2);
        // These twenty rejections must not spend either of the two remaining total admissions.
        for (int i = 0; i < 20; i++) check(!l.acquire(c, Endpoint.POST_ITEMS).allowed(), "Reject POST");
        admit(l, c, Endpoint.GET_ITEMS, 2);
        var denied = l.acquire(c, Endpoint.DELETE_ITEM);
        check(denied.violations().size() == 1 && denied.violations().get(0).scope().equals("org"),
                "Rejected requests must not consume endpoint quota");
    }

    /**
     * Reaches organization and endpoint ceilings together and expects both violation scopes.
     * Also verifies that a caller cannot mutate the decision's published violation list.
     */
    @Test
    void bothScopes() {
        var l = limiter(new AtomicLong());
        Client c = client("a", 2, 5, 2);
        admit(l, c, Endpoint.POST_ITEMS, 2);
        var d = l.acquire(c, Endpoint.POST_ITEMS);
        check(new HashSet<>(d.violations().stream().map(InMemoryRateLimiter.Violation::scope).toList())
                .equals(new HashSet<>(List.of("org", "endpoint"))), "Report both scopes");
        try { d.violations().clear(); throw new AssertionError("Decision must be immutable"); }
        catch (UnsupportedOperationException expected) { /* Contract holds. */ }
    }

    /**
     * Exercises retry rounding, the exact reset boundary, and expiration after several idle windows.
     * A nonzero origin proves window arithmetic uses elapsed time relative to limiter construction.
     */
    @Test
    void timeBoundaries() {
        AtomicLong clock = new AtomicLong(1234);
        var l = limiter(clock);
        Client c = client("a", 1, 5, 2);
        admit(l, c, Endpoint.GET_ITEMS, 1);
        check(l.acquire(c, Endpoint.GET_ITEMS).retryAfterSeconds() == 60, "Full-window retry");
        clock.set(1234 + 58_900_000_000L);
        check(l.acquire(c, Endpoint.GET_ITEMS).retryAfterSeconds() == 2, "Round up fractional second");
        // One nanosecond before reset still requires a positive whole-second retry delay.
        clock.set(1234 + 59_999_999_999L);
        check(l.acquire(c, Endpoint.GET_ITEMS).retryAfterSeconds() == 1, "Positive retry at boundary");
        clock.incrementAndGet();
        check(l.acquire(c, Endpoint.GET_ITEMS).allowed(), "Reset exactly at boundary");
        clock.addAndGet(180_000_000_000L);
        check(l.acquire(c, Endpoint.GET_ITEMS).allowed(), "Idle multi-window expiration");
    }

    /**
     * Submits 200 attempts to 16 workers and releases the first worker wave through one start gate.
     *
     * <p>The remaining attempts run as workers become free; the test does not create 200
     * simultaneous threads. Bounded waits turn coordination failures into test failures.
     *
     * @param l limiter shared by all attempts
     * @param c organization and policy shared by all attempts
     * @param endpoint endpoint targeted by every attempt
     * @return the number of admitted attempts
     * @throws Exception if worker coordination or result retrieval fails
     */
    private static int race(InMemoryRateLimiter l, Client c, Endpoint endpoint) throws Exception {
        var pool = Executors.newFixedThreadPool(16);
        CountDownLatch ready = new CountDownLatch(16);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 200; i++) results.add(pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Start timeout");
                return l.acquire(c, endpoint).allowed();
            }));
            // Every worker in the first wave must be waiting before contention is released.
            check(ready.await(5, TimeUnit.SECONDS), "Workers ready");
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> result : results) if (result.get(5, TimeUnit.SECONDS)) admitted++;
            return admitted;
        } finally {
            // Release any blocked workers even when setup or an assertion fails.
            start.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * Proves contending workers cannot overshoot an organization total of ten.
     *
     * @throws Exception if concurrent attempts cannot complete
     */
    @Test
    void concurrentOrg() throws Exception {
        var l = limiter(new AtomicLong());
        check(race(l, client("a", 10, 100, 5), Endpoint.GET_ITEMS) == 10, "Exactly 10 admissions");
    }

    /**
     * Proves contending writes stop at three and leave seven admissions in the total of ten.
     * The follow-up reads expose partial total charging during rejected concurrent writes.
     *
     * @throws Exception if concurrent attempts cannot complete
     */
    @Test
    void concurrentEndpoint() throws Exception {
        var l = limiter(new AtomicLong());
        Client c = client("a", 10, 100, 3);
        check(race(l, c, Endpoint.POST_ITEMS) == 3, "Exactly 3 write admissions");
        admit(l, c, Endpoint.GET_ITEMS, 7);
        check(!l.acquire(c, Endpoint.GET_ITEMS).allowed(), "No partial charging during race");
    }

    /**
     * Fills a one-organization state map without evicting the existing organization's counters.
     * After the window expires, a previously rejected organization can occupy reclaimed state.
     */
    @Test
    void capacityBound() {
        AtomicLong clock = new AtomicLong();
        var l = new InMemoryRateLimiter(60, 1, clock::get);
        Client a = client("a", 1, 5, 2), b = client("b", 1, 5, 2);
        admit(l, a, Endpoint.GET_ITEMS, 1);
        check(l.acquire(b, Endpoint.GET_ITEMS).status() == InMemoryRateLimiter.Status.CAPACITY_UNAVAILABLE,
                "New org rejected when state full");
        check(l.acquire(a, Endpoint.GET_ITEMS).status() == InMemoryRateLimiter.Status.RATE_LIMITED,
                "Active counters are not evicted");
        clock.set(60_000_000_000L);
        check(l.acquire(b, Endpoint.GET_ITEMS).allowed(), "Expired state is reclaimed");
    }

    /**
     * Loads the shipped file and verifies its window, standard/premium totals, and custom override.
     *
     * @throws Exception if the supplied configuration cannot be read
     */
    @Test
    void loadConfig() throws Exception {
        var config = AppConfig.load(Path.of("config/rate-limiter.properties"));
        check(config.windowSeconds() == 60, "Window loaded");
        check(config.clientsByApiKey().get("demo-standard").policy().total() == 100, "Standard");
        check(config.clientsByApiKey().get("demo-premium").policy().total() == 500, "Premium");
        check(config.clientsByApiKey().get("demo-custom").policy().total() == 150, "Org override");
    }

    /**
     * Rejects zero quotas, unknown policy references, unknown keys, duplicate API-key assignments,
     * zero-length windows, and write quotas that are not stricter than read quotas.
     * Each invalid variant is isolated in a temporary file that is deleted even on failure.
     *
     * @throws Exception if a configuration fixture cannot be read, written, or removed
     */
    @Test
    void invalidConfig() throws Exception {
        String base = Files.readString(Path.of("config/rate-limiter.properties"));
        // Change one condition per fixture so acceptance would identify a specific validation gap.
        for (String bad : List.of(base.replace("policy.standard.total=100", "policy.standard.total=0"),
                base.replace("org.acme.policy=standard", "org.acme.policy=missing"),
                base + "\nwindow.second=10\n", base.replace("demo-premium", "demo-standard"),
                base.replace("window.seconds=60", "window.seconds=0"),
                base.replace("policy.standard.write=20", "policy.standard.write=100"))) {
            Path path = Files.createTempFile("rate-limit-invalid-", ".properties");
            try {
                Files.writeString(path, bad);
                try { AppConfig.load(path); throw new AssertionError("Invalid config accepted"); }
                catch (IllegalArgumentException expected) { /* Fail-fast config validation. */ }
            } finally { Files.deleteIfExists(path); }
        }
    }

    /**
     * Starts an isolated loopback server with configurable standard quotas and a second organization.
     *
     * @param total standard organization's total allowance
     * @param read standard organization's per-read-endpoint allowance
     * @param write standard organization's per-write-endpoint allowance
     * @param cap maximum organizations tracked in the common one-minute window
     * @param clock monotonic nanosecond supplier controlled by the scenario
     * @return a started server that the caller must close
     * @throws Exception if the server cannot be constructed or started
     */
    private static DemoServer start(int total, int read, int write, int cap, LongSupplier clock)
            throws Exception {
        // Port zero avoids fixed-port collisions; each scenario receives fresh limiter state.
        var config = new AppConfig("127.0.0.1", 0, 4, 60, cap,
                Map.of("standard", client("a", total, read, write),
                        "premium", client("b", 100, 100, 20)));
        DemoServer server = new DemoServer(config, clock);
        server.start();
        return server;
    }

    /**
     * Sends a bodyless real HTTP request and captures response headers and text.
     *
     * @param server started fixture whose actual port is used
     * @param method HTTP method, including unsupported methods used by routing tests
     * @param path request path, optionally including a query string
     * @param apiKey demo key, or {@code null} to omit the identity header
     * @param headers additional header name/value pairs, including spoofing attempts
     * @return the server's HTTP response
     * @throws Exception if request construction or the HTTP exchange fails
     */
    private static HttpResponse<String> request(DemoServer server, String method, String path,
                                                 String apiKey, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(3)).method(method, HttpRequest.BodyPublishers.noBody());
        if (apiKey != null) request.header("X-API-Key", apiKey);
        if (headers.length != 0) request.headers(headers);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Exercises the full write path: admission, endpoint 429, response metadata, handler bypass,
     * remaining read allowance, rounded retry delay, and admission after the exact window reset.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpGate() throws Exception {
        AtomicLong clock = new AtomicLong();
        try (var server = start(5, 5, 2, 100, clock::get)) {
            check(request(server, "POST", "/items", "standard").statusCode() == 201, "First write");
            check(request(server, "POST", "/items", "standard").statusCode() == 201, "Second write");
            var denied = request(server, "POST", "/items", "standard");
            check(denied.statusCode() == 429 && denied.body().contains("\"scope\":\"endpoint\""), "429 JSON");
            check(denied.headers().firstValue("Retry-After").orElseThrow().equals("60"), "Retry header");
            check(denied.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"), "JSON type");
            check(denied.headers().firstValue("Cache-Control").orElseThrow().equals("no-store"), "Do not cache");
            check(server.handlerCalls() == 2, "Denied request bypasses handler");
            check(request(server, "GET", "/items", "standard").statusCode() == 200, "GET still admitted");
            // Advance limiter time directly; HTTP requests are real but quota timing needs no sleeps.
            clock.set(59_500_000_000L);
            check(request(server, "POST", "/items", "standard").headers()
                    .firstValue("Retry-After").orElseThrow().equals("1"), "HTTP retry rounding");
            clock.set(60_000_000_000L);
            check(request(server, "POST", "/items", "standard").statusCode() == 201, "HTTP window reset");
        }
    }

    /**
     * Proves different item IDs and query strings share one canonical GET-item bucket.
     * The collection route retains its separate quota, and the rejected item skips the handler.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpNormalizedKeys() throws Exception {
        try (var server = start(10, 2, 1, 100, () -> 0)) {
            check(request(server, "GET", "/items/1?page=1", "standard").statusCode() == 200, "First ID");
            check(request(server, "GET", "/items/2?page=2", "standard").statusCode() == 200, "Second ID");
            var denied = request(server, "GET", "/items/3?page=3", "standard");
            check(denied.statusCode() == 429 && denied.body().contains("GET /items/{id}"), "Shared template");
            check(request(server, "GET", "/items?different=true", "standard").statusCode() == 200,
                    "Different registered route has its own quota");
            check(server.handlerCalls() == 3, "Handler bypass with route templates");
        }
    }

    /**
     * Rejects missing and unknown keys, then proves spoofed organization/tier headers cannot
     * upgrade an exhausted standard client. The separately authenticated premium client still passes.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpIdentity() throws Exception {
        try (var server = start(1, 5, 2, 100, () -> 0)) {
            check(request(server, "GET", "/items", null).statusCode() == 401, "Missing key");
            check(request(server, "GET", "/items", "unknown").statusCode() == 401, "Invalid key");
            check(request(server, "GET", "/items", "standard").statusCode() == 200, "Standard admission");
            check(request(server, "GET", "/items", "standard", "X-Org-Id", "b", "X-Tier", "premium")
                    .statusCode() == 429, "Client cannot select org or tier with spoofed headers");
            check(request(server, "GET", "/items", "premium").statusCode() == 200, "Premium isolated");
        }
    }

    /**
     * Verifies public health, authenticated 404, and authenticated 405 with an Allow header.
     * None reaches business handling or spends the standard client's sole total admission.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpRouting() throws Exception {
        try (var server = start(1, 5, 2, 100, () -> 0)) {
            check(request(server, "GET", "/health", null).statusCode() == 200, "Public health");
            check(request(server, "GET", "/unknown", "standard").statusCode() == 404, "Unknown route");
            var method = request(server, "DELETE", "/items", "standard");
            check(method.statusCode() == 405 && method.headers().firstValue("Allow").orElseThrow()
                    .contains("POST"), "405 identifies supported methods");
            check(server.handlerCalls() == 0, "Nonbusiness routes skip handler");
            check(request(server, "GET", "/items", "standard").statusCode() == 200,
                    "Unsupported routes did not consume quota");
        }
    }

    /**
     * Proves HEAD is metered and a denied HEAD remains bodyless while exposing its quota scope
     * in a response header, where clients can read it without a JSON body.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpHead() throws Exception {
        try (var server = start(1, 5, 2, 100, () -> 0)) {
            check(request(server, "HEAD", "/items", "standard").statusCode() == 200, "First HEAD");
            var denied = request(server, "HEAD", "/items", "standard");
            check(denied.statusCode() == 429 && denied.body().isEmpty(), "HEAD is bodyless");
            check(denied.headers().firstValue("X-RateLimit-Violations").orElseThrow().equals("org"), "HEAD scope");
        }
    }

    /**
     * Distinguishes an existing organization's exhausted total (429) from a new organization's
     * inability to obtain counter state (503), including retry metadata and handler bypass.
     *
     * @throws Exception if the server or HTTP exchange fails
     */
    @Test
    void httpOrgAndCapacity() throws Exception {
        try (var server = start(1, 5, 2, 1, () -> 0)) {
            check(request(server, "GET", "/items", "standard").statusCode() == 200, "Initial request");
            var org = request(server, "GET", "/items/1", "standard");
            check(org.statusCode() == 429 && org.body().contains("\"scope\":\"org\""), "Org JSON");
            var capacity = request(server, "GET", "/items", "premium");
            check(capacity.statusCode() == 503 && capacity.body().contains("rate_limiter_capacity_exceeded"),
                    "Capacity is not a false quota violation");
            check(capacity.headers().firstValue("Retry-After").orElseThrow().equals("60"), "Capacity retry");
            check(server.handlerCalls() == 1, "Both denial paths bypass handler");
        }
    }
}
