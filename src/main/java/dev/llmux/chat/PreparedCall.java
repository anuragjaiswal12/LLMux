package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.budget.Reservation;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.routing.PricedRoute;
import dev.llmux.routing.Route;

import java.time.Instant;
import java.util.List;

/**
 * A request that passed every check and holds its budget, ready for the provider call.
 * Whoever holds one must end it with exactly one settle or release.
 */
public record PreparedCall(
        String requestId,
        VirtualKey virtualKey,
        Instant startedAt,
        ChatRequest request,        // max_tokens already defaulted
        List<PricedRoute> routes,   // priority order, never empty
        RateLimitStatus rateLimits,
        Reservation reservation,    // covers the most expensive route
        long estimatedTokens
) {
    /** What goes upstream: the provider's own name for the model. */
    public ChatRequest upstreamRequest(Route route){
        return request.forUpstream(route.providerModelName());
    }
}
