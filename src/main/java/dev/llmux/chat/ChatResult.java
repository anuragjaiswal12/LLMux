package dev.llmux.chat;

import dev.llmux.api.dto.ChatResponse;
import dev.llmux.ratelimit.RateLimitStatus;

/** The provider's answer plus what goes into the response headers. */
public record ChatResult(
        ChatResponse response,
        String providerCode,        // who answered
        RateLimitStatus rateLimitStatus,
        long budgetRemainingMicros
) {
}
