package com.boostlingo.ratelimit;

import java.nio.file.Path;

/**
 * Command-line entry point that loads configuration and owns the demo server lifecycle.
 *
 * <p>Start a walkthrough here, follow {@link AppConfig#load(Path)} to see how policies
 * become trusted clients, then visit {@link DemoServer} for middleware registration.
 * The HTTP server keeps serving after {@link #main(String[])} returns.
 */
public final class Main {
    /** Prevents instantiation of this entry-point utility class. */
    private Main() { }

    /**
     * Starts the server with an optional external properties file.
     *
     * @param args zero arguments for {@code config/rate-limiter.properties}, or one
     *             configuration path resolved relative to the working directory
     * @throws IllegalArgumentException if too many arguments or invalid settings are supplied
     * @throws Exception if configuration cannot be read or the server cannot be created
     */
    public static void main(String[] args) throws Exception {
        if (args.length > 1) throw new IllegalArgumentException("Usage: Main [config-file]");
        Path path = Path.of(args.length == 0 ? "config/rate-limiter.properties" : args[0]);
        // Validate all settings before opening a listening socket; there is no hot reload.
        AppConfig config = AppConfig.load(path);
        // Elapsed-time windows use a monotonic clock rather than adjustable wall-clock time.
        DemoServer server = new DemoServer(config, System::nanoTime);
        // Register cleanup before accepting requests so normal JVM shutdown releases resources.
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "server-shutdown"));
        server.start();
        System.out.printf("Listening on http://%s:%d using %s%n", config.host(), server.port(), path);
        System.out.println("Local proof of concept. Demo credentials are in the config file. Ctrl-C to stop.");
    }
}
