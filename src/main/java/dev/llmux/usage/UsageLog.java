package dev.llmux.usage;

import java.time.OffsetDateTime;

/** One row of usage_logs, as the admin API returns it. */
public record UsageLog(
        String requestId,
        long keyId,
        long teamId,
        String model,
        String providerCode,        // null if no provider answered
        String status,
        Integer promptTokens,       // null if unknown
        Integer completionTokens,
        long costMicros,
        boolean streamed,
        long latencyMs,
        OffsetDateTime createdAt
) {
}
