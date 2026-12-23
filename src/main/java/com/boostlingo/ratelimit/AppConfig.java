package com.boostlingo.ratelimit;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validated startup configuration shared by the HTTP server and rate-limit middleware.
 *
 * <p>{@link #load(Path)} resolves named policies, applies organization overrides, and
 * builds the API-key lookup before the server starts. The record retains an immutable
 * snapshot so request threads can read configuration without coordinating updates.
 * Changes to the external file take effect after a restart.
 *
 * @param host nonblank address on which to bind the HTTP server
 * @param port listening port from zero to 65535; zero requests an ephemeral port
 * @param threads number of HTTP worker threads, from one to 64
 * @param windowSeconds shared fixed-window duration, from one to 3600 seconds
 * @param maxActiveOrgs maximum organizations tracked per window, from one to 100,000
 * @param clientsByApiKey allowlisted demo API keys mapped to trusted organization identities
 */
public record AppConfig(String host, int port, int threads, int windowSeconds,
                        int maxActiveOrgs, Map<String, Client> clientsByApiKey) {
    /**
     * Checks server and limiter bounds and defensively copies the identity lookup.
     *
     * @param host bind address
     * @param port listening port, or zero for automatic allocation
     * @param threads HTTP worker count
     * @param windowSeconds duration shared by both quota scopes
     * @param maxActiveOrgs maximum organization counter entries
     * @param clientsByApiKey nonempty lookup with nonblank keys and non-null clients
     * @throws IllegalArgumentException if a bound, host, or API key is invalid
     * @throws NullPointerException if the lookup or any of its keys or values is {@code null}
     */
    public AppConfig {
        if (host == null || host.isBlank()) throw new IllegalArgumentException("Host required");
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid port");
        if (threads < 1 || threads > 64) throw new IllegalArgumentException("Threads must be 1-64");
        if (windowSeconds < 1 || windowSeconds > 3600) {
            throw new IllegalArgumentException("Window must be 1-3600 seconds");
        }
        if (maxActiveOrgs < 1 || maxActiveOrgs > 100_000) {
            throw new IllegalArgumentException("max.active.orgs must be 1-100000");
        }
        // Do not retain a caller-owned mutable map in configuration shared by request threads.
        clientsByApiKey = Map.copyOf(clientsByApiKey);
        if (clientsByApiKey.isEmpty() || clientsByApiKey.keySet().stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("At least one nonblank demo API key is required");
        }
    }

    /**
     * Reads an external UTF-8 properties file and resolves all effective client policies.
     *
     * <p>Named policies are loaded first so every organization can inherit their quotas.
     * Optional organization quotas replace individual inherited values; the resulting
     * {@link Policy} is validated again. Unconsumed keys are rejected to catch misspellings.
     *
     * @param path properties file to read
     * @return a validated configuration with an immutable API-key lookup
     * @throws IOException if the file cannot be opened or read
     * @throws IllegalArgumentException if settings are malformed, missing, unknown, or inconsistent
     */
    public static AppConfig load(Path path) throws IOException {
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) { p.load(reader); }
        // Each accessor records consumed keys; a final difference exposes unsupported settings.
        Set<String> used = new HashSet<>();
        Set<String> policyIds = ids(p, "policy");
        Map<String, Policy> policies = new HashMap<>();
        for (String id : policyIds) {
            String prefix = "policy." + id + ".";
            policies.put(id, new Policy(integer(p, used, prefix + "total", null),
                    integer(p, used, prefix + "read", null), integer(p, used, prefix + "write", null)));
        }
        // Resolve trusted identities once instead of parsing policies on each request.
        Map<String, Client> clients = new HashMap<>();
        for (String id : ids(p, "org")) {
            String prefix = "org." + id + ".";
            Policy base = policies.get(required(p, used, prefix + "policy"));
            if (base == null) throw new IllegalArgumentException("Unknown policy for org " + id);
            // Revalidation catches overrides that make a write quota equal to or above its read quota.
            Policy effective = new Policy(integer(p, used, prefix + "total", base.total()),
                    integer(p, used, prefix + "read", base.read()),
                    integer(p, used, prefix + "write", base.write()));
            String key = required(p, used, prefix + "api-key");
            // A single key must never ambiguously select two different organizations.
            if (clients.putIfAbsent(key, new Client(id, effective)) != null) {
                throw new IllegalArgumentException("Duplicate API key assignment");
            }
        }
        AppConfig config = new AppConfig(optional(p, used, "server.host", "127.0.0.1"),
                integer(p, used, "server.port", 8080), integer(p, used, "server.threads", 8),
                integer(p, used, "window.seconds", 60), integer(p, used, "max.active.orgs", 1000), clients);
        // Sorted unknown keys make startup diagnostics deterministic.
        Set<String> unknown = new TreeSet<>(p.stringPropertyNames());
        unknown.removeAll(used);
        if (!unknown.isEmpty()) throw new IllegalArgumentException("Unknown configuration keys: " + unknown);
        return config;
    }

    /**
     * Discovers policy or organization identifiers from structured property names.
     *
     * @param p properties being parsed
     * @param category namespace such as {@code policy} or {@code org}
     * @return distinct identifiers in sorted order for deterministic processing
     */
    private static Set<String> ids(Properties p, String category) {
        Pattern pattern = Pattern.compile(Pattern.quote(category) + "\\.([A-Za-z0-9_-]+)\\..+");
        Set<String> ids = new TreeSet<>();
        for (String key : p.stringPropertyNames()) {
            Matcher m = pattern.matcher(key);
            if (m.matches()) ids.add(m.group(1));
        }
        return ids;
    }

    /**
     * Records a consumed setting and returns its trimmed, nonblank value.
     *
     * @param p properties being parsed
     * @param used accumulator of recognized keys
     * @param key required property name
     * @return the trimmed property value
     * @throws IllegalArgumentException if the property is missing or blank
     */
    private static String required(Properties p, Set<String> used, String key) {
        used.add(key);
        String value = p.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing config: " + key);
        return value.trim();
    }

    /**
     * Reads an optional string, distinguishing an absent setting from an invalid blank one.
     *
     * @param p properties being parsed
     * @param used accumulator of recognized keys
     * @param key optional property name
     * @param fallback value used only when the property is absent
     * @return the supplied, trimmed value or the fallback
     * @throws IllegalArgumentException if an explicitly supplied value is blank
     */
    private static String optional(Properties p, Set<String> used, String key, String fallback) {
        return p.containsKey(key) ? required(p, used, key) : fallback;
    }

    /**
     * Parses an integer setting without silently accepting a malformed explicit value.
     *
     * @param p properties being parsed
     * @param used accumulator of recognized keys
     * @param key integer property name
     * @param fallback default or inherited value; {@code null} makes the setting required
     * @return the parsed value or the fallback when the property is absent
     * @throws IllegalArgumentException if a required value is absent, blank, or not an integer
     */
    private static int integer(Properties p, Set<String> used, String key, Integer fallback) {
        if (!p.containsKey(key) && fallback != null) return fallback;
        String value = required(p, used, key);
        try { return Integer.parseInt(value); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("Expected integer for " + key); }
    }
}
