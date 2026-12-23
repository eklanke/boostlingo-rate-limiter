package com.boostlingo.ratelimit;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Minimal HTTP integration showing where the rate-limit filter belongs in a request flow.
 *
 * <p>One root context delegates every request through {@link RateLimitFilter} before
 * business handling. The handler returns route metadata as a proof of integration;
 * it does not persist items or implement CRUD. A bounded worker queue limits queued
 * work independently of the request quotas.
 *
 * <p>Tests use try-with-resources to release the socket and workers. {@link Main}
 * instead closes the server from a JVM shutdown hook.
 */
public final class DemoServer implements AutoCloseable {
    /** Listening HTTP server and root context owner. */
    private final HttpServer server;
    /** Fixed worker pool with a bounded queue and caller-runs backpressure. */
    private final ThreadPoolExecutor executor;
    /** Counts business-handler executions so integration tests can prove middleware bypass. */
    private final AtomicLong handlerCalls = new AtomicLong();

    /**
     * Binds a server, configures workers, and installs the admission filter without starting it.
     *
     * @param config validated server settings and organization policies
     * @param clock monotonic nanosecond source shared with the limiter
     * @throws IOException if the listening socket cannot be created or bound
     */
    public DemoServer(AppConfig config, LongSupplier clock) throws IOException {
        server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 64);
        // Backlog 64 and queue capacity 128 bound different stages of incoming work.
        executor = new ThreadPoolExecutor(config.threads(), config.threads(), 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(128), new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(executor);
        var context = server.createContext("/", exchange -> {
            // Pure route resolution is shared with the filter; no rate-limiting code lives here.
            Endpoint endpoint = Endpoint.resolve(exchange.getRequestMethod(), exchange.getRequestURI().getPath())
                    .orElseThrow(() -> new IllegalStateException("Unrouted request reached handler"));
            handlerCalls.incrementAndGet();
            int status = endpoint == Endpoint.POST_ITEMS ? 201 : 200;
            JsonResponse.send(exchange, status, "{\"result\":\"ok\",\"endpoint\":"
                    + JsonResponse.quote(endpoint.key()) + "}");
        });
        var limiter = new InMemoryRateLimiter(config.windowSeconds(), config.maxActiveOrgs(), clock);
        // Register once at the context boundary so every business route has the same gate.
        context.getFilters().add(new RateLimitFilter(config, limiter));
    }

    /** Starts accepting requests using the configured executor. */
    public void start() { server.start(); }

    /**
     * Returns the bound port, including the port chosen when configuration requested zero.
     *
     * @return the actual local listening port
     */
    public int port() { return server.getAddress().getPort(); }

    /**
     * Exposes a thread-safe count used to verify that rejected requests never reach business code.
     *
     * @return the number of business-handler executions since construction
     */
    long handlerCalls() { return handlerCalls.get(); }

    /** Stops the HTTP server immediately and interrupts outstanding executor work. */
    @Override public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
