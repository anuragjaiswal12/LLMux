package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import dev.llmux.budget.CostCalculator;
import dev.llmux.budget.Reservation;
import dev.llmux.key.VirtualKey;
import dev.llmux.provider.ProviderException;
import dev.llmux.provider.ProviderGuard;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Price;
import dev.llmux.routing.PricedRoute;
import dev.llmux.routing.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** Which provider answered. */
    public static final String PROVIDER_HEADER = "x-llmux-provider";

    private final ModelRegistry registry;
    private final TokenEstimator tokenEstimator;
    private final RateLimiter rateLimiter;
    private final CostCalculator costCalculator;
    private final BudgetService budgetService;
    private final ProviderGuard providerGuard;
    private final Duration fallbackWindow;

    public ChatService(
            ModelRegistry registry,
            TokenEstimator tokenEstimator,
            RateLimiter rateLimiter,
            CostCalculator costCalculator,
            BudgetService budgetService,
            ProviderGuard providerGuard,
            @Value("${llmux.fallback-window}") Duration fallbackWindow
    ){
        this.registry = registry;
        this.tokenEstimator = tokenEstimator;
        this.rateLimiter = rateLimiter;
        this.costCalculator = costCalculator;
        this.budgetService = budgetService;
        this.providerGuard = providerGuard;
        this.fallbackWindow =  fallbackWindow;
    }

    /** The response, and the route that produced it. */
    private record Answer(PricedRoute pricedRoute, ChatResponse response) {}

    public ChatResult chat(VirtualKey virtualKey, ChatRequest incoming){
        PreparedCall preparedCall = prepare(virtualKey, incoming);

        Answer answer;
        try{
            answer = tryRoutes(preparedCall, pricedRoute -> {
                Route route = pricedRoute.route();
                return new Answer(
                        pricedRoute,
                        route
                                .provider()
                                .chat(preparedCall.upstreamRequest(route))
                );
            });
        } catch (RuntimeException ex){
            // No usage to charge: give the whole hold back, then let the error reach the client
            release(preparedCall);
            throw ex;
        }

        long budgetRemaining = settle(preparedCall, answer.pricedRoute(), answer.response().usage());
        return new ChatResult(
                answer.response().withModel(preparedCall.request().model()),
                answer.pricedRoute().route().providerCode(),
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

        List<PricedRoute> routes = pricedRoutes(request.model());

        // Any route may end up answering, so hold enough for the most expensive one
        long worstCaseCost = 0;
        for(PricedRoute pricedRoute : routes){
            worstCaseCost =  Math.max(worstCaseCost, costCalculator.reservationCost(pricedRoute.price(), request));
        }

        long estimatedTokens = tokenEstimator.estimate(request);
        RateLimitStatus rateLimits = rateLimiter.check(virtualKey, estimatedTokens);
        Reservation reservation = budgetService.reserve(virtualKey, worstCaseCost);
        return new PreparedCall(
                request,
                routes,
                rateLimits,
                reservation,
                estimatedTokens
        );
    }

    /** Replaces the hold with the real cost and corrects TPM. Returns the budget left. */
    public long settle(PreparedCall preparedCall, PricedRoute answeredBy, Usage usage){
        Reservation reservation = preparedCall.reservation();

        if(usage == null || usage.promptTokens() == null || usage.completionTokens() == null){
            // The real cost is unknown: charge the worst case we reserved, never less
            log.warn("Provider response has no usage; charging the full reservation {}", reservation.id());
            return budgetService.settle(reservation, reservation.amountMicros(), 0);
        }

        long promptTokens = usage.promptTokens();
        long completionTokens = usage.completionTokens();

        long actualCost = costCalculator.cost(answeredBy.price(), promptTokens, completionTokens);
        long tokenCorrection = promptTokens + completionTokens - preparedCall.estimatedTokens();
        return budgetService.settle(reservation, actualCost, tokenCorrection);
    }

    /** The call failed before any usage: give the whole hold back. */
    public void release(PreparedCall preparedCall){
        budgetService.release(preparedCall.reservation());
    }

    /** Runs the call on each route in priority order until one succeeds. Used by streams too. */
    <T> T tryRoutes(PreparedCall preparedCall, Function<PricedRoute, T> call){
        Instant lastStart = Instant.now().plus(fallbackWindow);
        ProviderException lastFailure = null;

        for(PricedRoute pricedRoute : preparedCall.routes()){
            if(lastFailure != null && Instant.now().isAfter(lastStart)){
                log.warn("Fallback window of {} is over; not trying more providers", fallbackWindow);
                break;
            }

            Route route = pricedRoute.route();
            try {
                return providerGuard.call(route.providerCode(), lastStart, () -> call.apply(pricedRoute));
            } catch(ProviderException ex){
                if(ex.kind() == ProviderException.Kind.BAD_REQUEST
                        || ex.kind() == ProviderException.Kind.BROKEN_STREAM){
                    throw ex;   // another provider can't help
                }
                log.warn("Provider {} failed for {}: {}", route.providerCode(), route.modelName(), ex.getMessage());
                // A real failure says more than a skipped provider: only "all skipped" ends as CIRCUIT_OPEN
                if(lastFailure == null || ex.kind() != ProviderException.Kind.CIRCUIT_OPEN){
                    lastFailure = ex;
                }
            }
        }
        throw lastFailure;      // never null: there is always at least one route
    }

    /** The model's active routes that have a price, in priority order. */
    private List<PricedRoute> pricedRoutes(String model){
        List<Route> routes = registry.routes(model);
        if(routes.isEmpty()){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "model_not_found",
                    "The model '" + model + "' does not exist or has no active provider"
            );
        }

        List<PricedRoute> pricedRoutes = new ArrayList<>();
        for(Route route : routes){
            Optional<Price> price = registry.currentPrice(route.providerId(), route.modelId());
            if(price.isPresent()){
                pricedRoutes.add(new PricedRoute(route, price.get()));
            } else{
                log.warn("Skipping provider {} for {}: no price configured", route.providerCode(), model);
            }
        }

        // No price means no way to know the cost, so the request can't be budgeted: fail closed
        if(pricedRoutes.isEmpty()){
            throw new GatewayException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "pricing_not_configured",
                    "The model '" + model + "' has no price for any provider. Ask an admin to add one."
            );
        }

        return List.copyOf(pricedRoutes);
    }
}
