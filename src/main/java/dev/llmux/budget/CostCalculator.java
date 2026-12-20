package dev.llmux.budget;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.Price;
import org.springframework.stereotype.Component;

/**
 * Turns token counts into money, in micro-USD (1 USD = 1,000,000 micros).
 * Prices are micro-USD per 1M tokens, so: cost = tokens × price ÷ 1,000,000, rounded up.
 */
@Component
public class CostCalculator {

    static final long TOKENS_PER_PRICE_UNIT = 1_000_000;

    private final TokenEstimator tokenEstimator;

    public CostCalculator(TokenEstimator tokenEstimator){
        this.tokenEstimator = tokenEstimator;
    }

    /** Worst case for this request, reserved before the call. Never below the real cost. */
    public long reservationCost(Price price, ChatRequest request){
        return cost(
                price,
                tokenEstimator.promptUpperBound(request),
                tokenEstimator.maxCompletionTokens(request)
        );
    }

    /** Cost of a known number of tokens: the reservation now, real usage at settle. */
    public long cost(Price price, long inputTokens, long outputTokens){
        if(inputTokens < 0 || outputTokens < 0){
            throw new IllegalArgumentException(
                    "Token counts can't be negative: " + inputTokens + ", " + outputTokens
            );
        }

        long total = Math.addExact(
                Math.multiplyExact(inputTokens, price.inputMicrosPerMillion()),
                Math.multiplyExact(outputTokens, price.outputMicrosPerMillion())
        );
        // Round once, at the end, and always up: never charge less than the real cost
        return Math.ceilDiv(total, TOKENS_PER_PRICE_UNIT);
    }
}
