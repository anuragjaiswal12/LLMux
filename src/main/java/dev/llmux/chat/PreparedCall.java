package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.budget.Reservation;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.routing.Price;
import dev.llmux.routing.Route;

/**
 * A request that passed every check and holds its budget, ready for the provider call.
 * Whoever holds one must end it with exactly one settle or release.
 */
public record PreparedCall(
        ChatRequest request,        // max_tokens already defaulted
        Route route,
        Price price,
        RateLimitStatus rateLimits,
        Reservation reservation,
        long estimatedTokens
) {
    /** What goes upstream: the provider's own name for the model. */
    public ChatRequest upstreamRequest(){
        return request.forUpstream(route.providerModelName());
    }
}
