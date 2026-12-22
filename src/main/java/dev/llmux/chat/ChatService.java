package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import dev.llmux.budget.CostCalculator;
import dev.llmux.budget.Reservation;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Price;
import dev.llmux.routing.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ModelRegistry registry;
    private final TokenEstimator tokenEstimator;
    private final RateLimiter rateLimiter;
    private final CostCalculator costCalculator;
    private final BudgetService budgetService;

    public ChatService(
            ModelRegistry registry,
            TokenEstimator tokenEstimator,
            RateLimiter rateLimiter,
            CostCalculator costCalculator,
            BudgetService budgetService
    ){
        this.registry = registry;
        this.tokenEstimator = tokenEstimator;
        this.rateLimiter = rateLimiter;
        this.costCalculator = costCalculator;
        this.budgetService = budgetService;
    }

    public ChatResult chat(VirtualKey virtualKey, ChatRequest incoming){
        PreparedCall preparedCall = prepare(virtualKey, incoming);

        ChatResponse response;
        try{
            response = preparedCall.route().provider().chat(preparedCall.upstreamRequest());
        } catch (RuntimeException ex){
            // No usage to charge: give the whole hold back, then let the error reach the client
            release(preparedCall);
            throw ex;
        }

        long budgetRemaining = settle(preparedCall, response.usage());
        return new ChatResult(
                response.withModel(preparedCall.request().model()),
                preparedCall.rateLimits(),
                budgetRemaining
        );
    }

    /**
     * Every check that can still reject the request with a normal HTTP status, then the rate
     * limit and the budget hold. A stream must call this before its first byte: after that,
     * the 200 has already been sent.
     */
    public PreparedCall prepare(VirtualKey virtualKey, ChatRequest incoming){
        // One max_tokens for the TPM estimate, the budget reservation and the upstream call
        ChatRequest request = incoming.withDefaultMaxTokens(TokenEstimator.DEFAULT_MAX_TOKENS);

        if(!virtualKey.allows(request.model())){
            throw new GatewayException(
                    HttpStatus.FORBIDDEN,
                    "model_not_allowed",
                    "This key is not allowed to use the model '" + request.model() + "'"
            );
        }

        List<Route> routes = registry.routes(request.model());
        if (routes.isEmpty()){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "model_not_found",
                    "The model '" + request.model() + "' does not exist or has no active provider"
            );
        }

        Route route = routes.getFirst();
        // No price means no way to know the cost, so the request can't be budgeted: fail closed
        Price price = registry.currentPrice(route.providerId(), route.modelId())
                .orElseThrow(() -> new GatewayException(
                        HttpStatus.INTERNAL_SERVER_ERROR,
                        "pricing_not_configured",
                        "The model '" + request.model() + "' has no price for provider '"
                                + route.providerCode() + "'. Ask an admin to add one."
                ));

        long estimatedTokens = tokenEstimator.estimate(request);
        RateLimitStatus rateLimits = rateLimiter.check(virtualKey, estimatedTokens);
        Reservation reservation = budgetService.reserve(virtualKey, costCalculator.reservationCost(price, request));
        return new PreparedCall(
                request,
                route,
                price,
                rateLimits,
                reservation,
                estimatedTokens
        );
    }

    /** Replaces the hold with the real cost and corrects TPM. Returns the budget left. */
    private long settle(PreparedCall preparedCall, Usage usage){
        Reservation reservation = preparedCall.reservation();

        if(usage == null || usage.promptTokens() == null || usage.completionTokens() == null){
            // The real cost is unknown: charge the worst case we reserved, never less
            log.warn("Provider response has no usage; charging the full reservation {}", reservation.id());
            return budgetService.settle(reservation, reservation.amountMicros(), 0);
        }

        long promptTokens = usage.promptTokens();
        long completionTokens = usage.completionTokens();

        long actualCost = costCalculator.cost(preparedCall.price(), promptTokens, completionTokens);
        long tokenCorrection = promptTokens + completionTokens - preparedCall.estimatedTokens();
        return budgetService.settle(reservation, actualCost, tokenCorrection);
    }

    /** The call failed before any usage: give the whole hold back. */
    public void release(PreparedCall preparedCall){
        budgetService.release(preparedCall.reservation());
    }
}
