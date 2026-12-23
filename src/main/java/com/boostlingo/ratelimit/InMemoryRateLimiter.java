package com.boostlingo.ratelimit;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Thread-safe, in-memory admission engine for organization and endpoint request quotas.
 *
 * <p>Each call to {@link #acquire(Client, Endpoint)} checks both ceilings and consumes
 * both allowances, or consumes neither. A single monitor protects the complete
 * operation, including time sampling and expiration. The caller receives an immutable
 * decision after the lock is released; response writing and handler work occur outside it.
 *
 * <p>Fixed windows are anchored to this instance's construction time. Organization state
 * is bounded and cleared lazily on the first request in a new window. Active entries
 * are never evicted to make room, because eviction would grant fresh quota. State is
 * local to this instance and disappears on restart; separate replicas do not share limits.
 */
public final class InMemoryRateLimiter {
    /** Outcomes kept independent of HTTP status codes so the engine remains transport-agnostic. */
    public enum Status {
        /** Both quotas admit the request and have been incremented. */
        ALLOWED,
        /** At least one request quota is exhausted; neither counter was incremented. */
        RATE_LIMITED,
        /** A new organization's state cannot fit within the current window's capacity. */
        CAPACITY_UNAVAILABLE
    }

    /**
     * Describes one exhausted quota for a denied request.
     *
     * @param scope {@code org} for a shared total or {@code endpoint} for a method/template quota
     * @param limit configured ceiling that has been reached
     * @param endpoint canonical endpoint label, or {@code null} for an organization-wide violation
     */
    public record Violation(String scope, int limit, String endpoint) { }

    /**
     * Immutable admission result returned to the filter.
     *
     * @param status admission, quota exhaustion, or state-capacity exhaustion
     * @param violations exhausted quotas; empty for allowed and capacity-unavailable results
     * @param retryAfterSeconds whole seconds until the next window, rounded up; zero when allowed
     */
    public record Decision(Status status, List<Violation> violations, long retryAfterSeconds) {
        /**
         * Copies violation details so callers cannot mutate a published decision.
         *
         * @param status admission outcome
         * @param violations violation details to snapshot
         * @param retryAfterSeconds delay until a retry may be admitted
         * @throws NullPointerException if the violation list or an element is {@code null}
         */
        public Decision { violations = List.copyOf(violations); }

        /**
         * Indicates whether the caller may proceed with business handling.
         *
         * @return whether this decision has {@link Status#ALLOWED} status
         */
        public boolean allowed() { return status == Status.ALLOWED; }
    }

    /** Mutable counters for one organization, guarded by the owning limiter's monitor. */
    private static final class Counts {
        /** Requests admitted across every endpoint in the current window. */
        int total;
        /** Only registered endpoints can appear, keeping per-organization state finite. */
        final EnumMap<Endpoint, Integer> endpoints = new EnumMap<>(Endpoint.class);
    }

    /** Shared duration for both organization-wide and per-endpoint quotas. */
    private final long windowNanos;
    /** Maximum distinct organizations retained during a window. */
    private final int maxActiveOrgs;
    /** Injected monotonic nanosecond source; tests can advance it without sleeping. */
    private final LongSupplier clock;
    /** Clock reading captured at construction, anchoring all windows for this instance. */
    private final long origin;
    /** Current-window organization counters; accessed only while holding this instance's monitor. */
    private final Map<String, Counts> states = new HashMap<>();
    /** Current window index relative to the origin, guarded by this instance's monitor. */
    private long windowId;

    /**
     * Creates an empty limiter and captures its window origin.
     *
     * @param windowSeconds fixed-window duration from one to 3600 seconds
     * @param maxActiveOrgs organization-state capacity from one to 100,000
     * @param clock monotonic nanosecond supplier, normally {@link System#nanoTime()}
     * @throws IllegalArgumentException if the window or state capacity is outside its bounds
     * @throws NullPointerException if {@code clock} is {@code null}
     */
    public InMemoryRateLimiter(int windowSeconds, int maxActiveOrgs, LongSupplier clock) {
        if (windowSeconds < 1 || windowSeconds > 3600 || maxActiveOrgs < 1 || maxActiveOrgs > 100_000) {
            throw new IllegalArgumentException("Invalid limiter bounds");
        }
        this.windowNanos = windowSeconds * 1_000_000_000L;
        this.maxActiveOrgs = maxActiveOrgs;
        this.clock = Objects.requireNonNull(clock);
        this.origin = clock.getAsLong();
    }

    /**
     * Atomically checks and, only when allowed, consumes both request quotas.
     *
     * <p>Expired state is reclaimed before capacity and quota checks. A full state map
     * rejects only previously unseen organizations; already-tracked organizations keep
     * their counters. All exhausted quota scopes are reported together. A denied result's
     * retry delay reaches the next window, without reserving capacity there.
     *
     * <p>An admitted request remains charged even if its handler later fails. This method
     * has no refund operation and never runs business handlers or writes responses under its lock.
     *
     * @param client trusted organization identity and effective policy
     * @param endpoint registered method/template pair
     * @return a decision with both counters consumed on admission, or neither on denial
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalStateException if a clock sample precedes the captured origin
     */
    public synchronized Decision acquire(Client client, Endpoint endpoint) {
        Objects.requireNonNull(client);
        Objects.requireNonNull(endpoint);
        // Read time under the same lock as counters: queued callers cannot apply stale windows.
        long elapsed = clock.getAsLong() - origin;
        if (elapsed < 0) throw new IllegalStateException("Monotonic clock moved backwards");
        long nextWindow = elapsed / windowNanos;
        if (nextWindow != windowId) {
            states.clear(); // Only expired counters are removed; active entries are never evicted.
            windowId = nextWindow;
        }
        long remaining = windowNanos - elapsed % windowNanos;
        // Round up so even one remaining nanosecond produces a positive Retry-After value.
        long retrySeconds = (remaining + 999_999_999L) / 1_000_000_000L;
        Counts counts = states.get(client.orgId());
        if (counts == null) {
            if (states.size() >= maxActiveOrgs) {
                // Capacity exhaustion is separate from exceeding a configured request quota.
                return new Decision(Status.CAPACITY_UNAVAILABLE, List.of(), retrySeconds);
            }
            counts = new Counts();
            states.put(client.orgId(), counts);
        }
        int endpointCount = counts.endpoints.getOrDefault(endpoint, 0);
        Policy policy = client.policy();
        // Gather both failures before deciding; independent increments could partially charge a denial.
        List<Violation> violations = new ArrayList<>(2);
        if (counts.total >= policy.total()) {
            violations.add(new Violation("org", policy.total(), null));
        }
        int endpointLimit = policy.forEndpoint(endpoint);
        if (endpointCount >= endpointLimit) {
            violations.add(new Violation("endpoint", endpointLimit, endpoint.key()));
        }
        if (!violations.isEmpty()) return new Decision(Status.RATE_LIMITED, violations, retrySeconds);

        // The only consumption point: both checks passed under the same monitor.
        counts.total++;
        counts.endpoints.put(endpoint, endpointCount + 1);
        return new Decision(Status.ALLOWED, List.of(), 0);
    }
}
