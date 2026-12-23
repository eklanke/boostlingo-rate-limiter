package com.boostlingo.ratelimit;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Shared JSON string escaping and HTTP response handling for the dependency-free demo.
 *
 * <p>The handler and filter use the same writer so successful and rejected responses
 * agree on encoding, cache headers, HEAD semantics, and exchange cleanup. This is a
 * small helper for the response shapes in this package, rather than an object serializer.
 */
final class JsonResponse {
    /** Prevents instantiation of this stateless response utility. */
    private JsonResponse() { }

    /**
     * Quotes a string and escapes characters that require escaping in a JSON string value.
     *
     * @param value non-null text to embed as a JSON string
     * @return the escaped text, including its surrounding double quotes
     * @throws NullPointerException if {@code value} is {@code null}
     */
    static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    // JSON forbids unescaped control characters, including those without short escapes.
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }

    /**
     * Sends a UTF-8 JSON response and closes its exchange, including on write failure.
     *
     * <p>HEAD requests receive status and headers without a body. Every response uses
     * {@code Cache-Control: no-store}, including identity and quota error responses.
     *
     * @param exchange request/response exchange owned by this response writer
     * @param status HTTP status code
     * @param body already-serialized JSON; callers must quote embedded strings
     * @throws IOException if response headers or body bytes cannot be written
     */
    static void send(HttpExchange exchange, int status, String body) throws IOException {
        // Content length must count UTF-8 bytes, not Java characters.
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        try {
            if ("HEAD".equals(exchange.getRequestMethod())) {
                // The JDK server uses -1 to indicate that no response body will follow.
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        } finally { exchange.close(); }
    }
}
