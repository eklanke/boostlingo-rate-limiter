package com.boostlingo.ratelimit;

import java.util.Objects;

/**
 * Immutable organization identity and its effective, server-selected quotas.
 *
 * <p>{@link AppConfig} maps an allowlisted demo API key to this value. The filter
 * passes it to the limiter; request headers cannot replace its organization or policy.
 * Multiple clients with the same organization ID share counters in a limiter instance.
 *
 * @param orgId stable organization identifier used as the counter-map key
 * @param policy validated quotas after applying any organization overrides
 */
public record Client(String orgId, Policy policy) {
    /**
     * Validates the identity before it can be used to select organization counters.
     *
     * @param orgId one to 64 letters, digits, underscores, or hyphens
     * @param policy the organization's effective request quotas
     * @throws NullPointerException if either component is {@code null}
     * @throws IllegalArgumentException if the organization identifier has an invalid form
     */
    public Client {
        Objects.requireNonNull(orgId, "orgId");
        Objects.requireNonNull(policy, "policy");
        if (!orgId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Org ID must be 1-64 letters, digits, '_' or '-'");
        }
    }
}
