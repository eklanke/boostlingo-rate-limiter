package com.boostlingo.ratelimit;

import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Finite registry of supported HTTP method/template pairs and their quota categories.
 *
 * <p>Both routing and rate limiting use this registry. Concrete item IDs resolve to
 * {@code /items/{id}}, so every item shares the same method-specific endpoint bucket
 * within an organization. The filter supplies a decoded URI path without its query
 * string. Unknown paths or methods never create limiter keys.
 */
public enum Endpoint {
    /** Collection GET route using the read quota. */
    GET_ITEMS("GET", "/items", false),
    /** Collection HEAD route using a separate read bucket. */
    HEAD_ITEMS("HEAD", "/items", false),
    /** Item-creation route using the stricter write quota. */
    POST_ITEMS("POST", "/items", true),
    /** Item GET route using a read bucket shared across item IDs. */
    GET_ITEM("GET", "/items/{id}", false),
    /** Item HEAD route using a read bucket shared across item IDs. */
    HEAD_ITEM("HEAD", "/items/{id}", false),
    /** Item-replacement route using its own write bucket. */
    PUT_ITEM("PUT", "/items/{id}", true),
    /** Partial-update route using its own write bucket. */
    PATCH_ITEM("PATCH", "/items/{id}", true),
    /** Item-deletion route using its own write bucket. */
    DELETE_ITEM("DELETE", "/items/{id}", true);

    /** Exact HTTP method matched by the resolver. */
    private final String method;
    /** Canonical path shape used for routing and diagnostic keys. */
    private final String template;
    /** Whether this route consumes the policy's write rather than read allowance. */
    private final boolean write;

    /**
     * Defines a route and its quota category.
     *
     * @param method supported HTTP method
     * @param template canonical path template
     * @param write whether the endpoint uses the write quota
     */
    Endpoint(String method, String template, boolean write) {
        this.method = method;
        this.template = template;
        this.write = write;
    }

    /**
     * Returns the stable diagnostic label, independent of concrete item IDs.
     *
     * @return method and canonical template, for example {@code GET /items/{id}}
     */
    public String key() { return method + " " + template; }

    /**
     * Returns the method registered for this endpoint.
     *
     * @return the exact HTTP method name
     */
    public String method() { return method; }

    /**
     * Identifies which per-endpoint quota applies.
     *
     * @return {@code true} for a write route, or {@code false} for a read route
     */
    public boolean isWrite() { return write; }

    /**
     * Maps supported collection and single-item paths to canonical templates.
     *
     * @param path decoded URI path without a query string
     * @return the matching template, or {@code null} for an unsupported path
     */
    private static String templateFor(String path) {
        if ("/items".equals(path)) return "/items";
        // Accept exactly one nonempty item segment; deeper and trailing-slash paths are unsupported.
        if (path.startsWith("/items/") && path.length() > "/items/".length()
                && path.indexOf('/', "/items/".length()) == -1) return "/items/{id}";
        return null;
    }

    /**
     * Resolves a request to one of the predeclared counter keys.
     *
     * @param method HTTP method to match exactly
     * @param decodedPath decoded URI path, as returned by {@link java.net.URI#getPath()}
     * @return the registered endpoint, or an empty result for an unsupported method/path pair
     */
    public static Optional<Endpoint> resolve(String method, String decodedPath) {
        String template = templateFor(decodedPath);
        return Arrays.stream(values())
                .filter(e -> e.method.equals(method) && e.template.equals(template)).findFirst();
    }

    /**
     * Distinguishes an unknown resource from a known resource with an unsupported method.
     *
     * @param decodedPath decoded URI path without a query string
     * @return whether any registered endpoint matches the path
     */
    public static boolean hasPath(String decodedPath) { return templateFor(decodedPath) != null; }

    /**
     * Lists supported methods for the HTTP {@code Allow} response header.
     *
     * @param decodedPath decoded URI path without a query string
     * @return comma-separated methods in registry order, or an empty string for an unknown path
     */
    public static String allowedMethods(String decodedPath) {
        String template = templateFor(decodedPath);
        return Arrays.stream(values()).filter(e -> e.template.equals(template))
                .map(Endpoint::method).collect(Collectors.joining(", "));
    }
}
