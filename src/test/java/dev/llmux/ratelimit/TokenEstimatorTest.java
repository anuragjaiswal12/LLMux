package dev.llmux.ratelimit;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.llmux.ratelimit.TokenEstimator.DEFAULT_MAX_TOKENS;
import static dev.llmux.ratelimit.TokenEstimator.REPLY_PRIMING_TOKENS;
import static dev.llmux.ratelimit.TokenEstimator.TOKENS_PER_MESSAGE;
import static org.assertj.core.api.Assertions.assertThat;

public class TokenEstimatorTest {

    // Fixed tokens for a request with one message
    private static final long OVERHEAD = REPLY_PRIMING_TOKENS + TOKENS_PER_MESSAGE;

    private final TokenEstimator estimator = new TokenEstimator();

    // ---- estimate(): for the TPM limit ----

    @Test
    void shortMessage() {
        // "hi" is 2 bytes → 1 token
        assertThat(estimator.estimate(request(100, "hi"))).isEqualTo(OVERHEAD + 1 + 100);
    }

    @Test
    void roundsUpPartialTokens() {
        // "hello" is 5 bytes → 2 tokens
        assertThat(estimator.estimate(request(100, "hello"))).isEqualTo(OVERHEAD + 2 + 100);
    }

    @Test
    void countsEveryMessage() {
        assertThat(estimator.estimate(request(100, "hi", "hi")))
                .isEqualTo(TokenEstimator.REPLY_PRIMING_TOKENS + 2 * (TOKENS_PER_MESSAGE + 1) + 100);
    }

    @Test
    void missingMaxTokensUsesDefault() {
        assertThat(estimator.estimate(request(null, "hi"))).isEqualTo(OVERHEAD + 1 + DEFAULT_MAX_TOKENS);
    }

    @Test
    void nullContentCountsOnlyOverhead() {
        ChatRequest request = new ChatRequest(
                "m",
                List.of(new Message("assistant", null)),
                null,
                100,
                null,
                null
        );
        assertThat(estimator.estimate(request)).isEqualTo(OVERHEAD + 100);
    }

    @Test
    void countsBytesNotCharacters() {
        // 4 characters but 12 UTF-8 bytes → 3 tokens
        assertThat(estimator.estimate(request(100, "€€€€"))).isEqualTo(OVERHEAD + 3 + 100);
    }

    @Test
    void hugeMaxTokensDoesNotOverflow() {
        assertThat(estimator.estimate(request(Integer.MAX_VALUE, "hi")))
                .isEqualTo(OVERHEAD + 1 + Integer.MAX_VALUE);
    }

    // ---- promptUpperBound() and maxCompletionTokens(): for budget reservations ----

    @Test
    void upperBoundCountsOneTokenPerByte() {
        assertThat(estimator.promptUpperBound(request(100, "hello"))).isEqualTo(OVERHEAD + 5);
        assertThat(estimator.promptUpperBound(request(100, "€€€€"))).isEqualTo(OVERHEAD + 12);
    }

    @Test
    void maxCompletionTokensUsesRequestOrDefault() {
        assertThat(estimator.maxCompletionTokens(request(100, "hi"))).isEqualTo(100);
        assertThat(estimator.maxCompletionTokens(request(null, "hi"))).isEqualTo(DEFAULT_MAX_TOKENS);
    }

    private static ChatRequest request(Integer maxTokens, String... contents) {
        List<Message> messages = new ArrayList<>();
        for (String content : contents) {
            messages.add(new Message("user", content));
        }
        return new ChatRequest("m", messages, null, maxTokens, null, null);
    }
}
