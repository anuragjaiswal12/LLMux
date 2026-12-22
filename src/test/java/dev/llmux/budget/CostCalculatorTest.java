package dev.llmux.budget;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.Price;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CostCalculatorTest {

    // $0.10 per 1M input, $0.20 per 1M output (the dev seed's prices)
    private static final Price PRICE = new Price(100_000, 200_000);

    private final TokenEstimator tokenEstimator = new TokenEstimator();
    private final CostCalculator costCalculator = new CostCalculator(tokenEstimator);

    @Test
    void oneMillionInputTokensCostTheInputPrice(){
        assertThat(costCalculator.cost(PRICE, 1_000_000, 0)).isEqualTo(100_000);
    }

    @Test
    void addsInputAndOutput(){
        // 1,000 × 100,000 + 500 × 200,000 = 200,000,000 → ÷ 1M = 200 micros
        assertThat(costCalculator.cost(PRICE, 1_000, 500)).isEqualTo(200);
    }

    @Test
    void roundsUpFractionsOfAMicro(){
        // 1 × 100,000 ÷ 1M = 0.1 → 1
        assertThat(costCalculator.cost(PRICE, 1, 0)).isEqualTo(1);
    }

    @Test
    void roundsOnceNotPerPart(){
        // 0.3 + 0.6 = 0.9 → 1. Rounding each part first would give 1 + 1 = 2.
        assertThat(costCalculator.cost(PRICE, 3, 3)).isEqualTo(1);
    }

    @Test
    void zeroTokensCostNothing(){
        assertThat(costCalculator.cost(PRICE, 0, 0)).isZero();
    }

    @Test
    void freeModelCostsNothing(){
        assertThat(costCalculator.cost(new Price(0, 0), 10_000, 10_000)).isZero();
    }

    @Test
    void negativeTokensAreRejected(){
        assertThatThrownBy(() -> costCalculator.cost(PRICE, -1, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void overflowThrowsInsteadOfGoingNegative(){
        Price absurd = new Price(Long.MAX_VALUE / 2, 0);
        assertThatThrownBy(() -> costCalculator.cost(absurd, 3, 0))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void reservationUsesTheUpperBoundAndMaxTokens(){
        ChatRequest request = request(100, "hello");
        long expected = costCalculator.cost(
                PRICE,
                tokenEstimator.promptUpperBound(request),
                100
        );

        assertThat(costCalculator.reservationCost(PRICE, request)).isEqualTo(expected);
    }

    @Test
    void reservationUsesTheDefaultMaxTokensWhenNoneIsSet(){
        ChatRequest request = request(null, "hello");
        long expected = costCalculator.cost(
                PRICE,
                tokenEstimator.promptUpperBound(request),
                tokenEstimator.maxCompletionTokens(request)
        );

        assertThat(costCalculator.reservationCost(PRICE, request)).isEqualTo(expected);
    }

    private static ChatRequest request(Integer maxTokens, String content){
        return new ChatRequest(
                "m",
                List.of(
                        new Message("user", content)
                ),
                null,
                maxTokens,
                null,
                null        // streamOptions
        );
    }
}
