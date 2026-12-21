package dev.llmux.chat;

import dev.llmux.api.dto.ChatResponse;
import dev.llmux.ratelimit.RateLimitStatus;

/** The provider's answer plus what goes into the response headers. */
public record ChatResult(
        ChatResponse response,
        RateLimitStatus rateLimitStatus,
        long budgetRemainingMicros
) {
}
