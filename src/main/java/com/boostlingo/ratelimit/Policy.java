package com.boostlingo.ratelimit;

/**
 * Immutable request quotas applied within one limiter window.
 *
 * <p>The total is shared across all of an organization's endpoints. Read and write
 * quotas apply separately to each method/template pair, so two write endpoints
 * do not share an endpoint counter. Either ceiling may reject a request; the total
 * need not be greater than the endpoint limits. These quotas do not measure CPU,
 * bandwidth, or concurrent work.
 *
 * @param total maximum admitted requests across all endpoints for one organization
 * @param read maximum admitted requests for each read endpoint for that organization
 * @param write maximum admitted requests for each write endpoint for that organization
 */
public record Policy(int total, int read, int write) {
    /**
     * Validates quota bounds and enforces stricter write limits.
     *
     * @param total organization-wide quota from one to 1,000,000
     * @param read per-read-endpoint quota from one to 1,000,000
     * @param write per-write-endpoint quota from one to 1,000,000, strictly below {@code read}
     * @throws IllegalArgumentException if a quota is out of range or writes are not stricter
     */
    public Policy {
        if (total < 1 || read < 1 || write < 1
                || total > 1_000_000 || read > 1_000_000 || write > 1_000_000) {
            throw new IllegalArgumentException("Quotas must be between 1 and 1000000");
        }
        if (write >= read) {
            throw new IllegalArgumentException("Write quota must be stricter than read quota");
        }
    }

    /**
     * Selects the endpoint ceiling using the server's route classification.
     *
     * @param endpoint resolved method/template pair
     * @return the write quota for a write endpoint, otherwise the read quota
     * @throws NullPointerException if {@code endpoint} is {@code null}
     */
    int forEndpoint(Endpoint endpoint) {
        return endpoint.isWrite() ? write : read;
    }
}
