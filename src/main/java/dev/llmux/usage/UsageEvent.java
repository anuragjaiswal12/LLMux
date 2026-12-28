package dev.llmux.usage;

import java.time.Instant;

/** One request that got past authentication and validation, whether it was answered, failed or rejected. */
public record UsageEvent(
        String requestId,           // the x-request-id the client got
        long keyId,
        long teamId,
        String model,               // as the client sent it
        String providerCode,        // who answered; null if nobody did
        String status,              // "success", or the error type
        Integer promptTokens,       // null if unknown
        Integer completionTokens,
        long costMicros,            // 0 when nothing was charged
        boolean streamed,
        long latencyMs,
        Instant createdAt
) {
    public static final String SUCCESS = "success";
}
