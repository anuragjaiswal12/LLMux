package dev.llmux.ratelimit;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.api.dto.Usage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

public class TokenCounterTest {

    private final TokenCounter tokenCounter = new TokenCounter();

    // Priming plus one message's template overhead
    private static final int OVERHEAD = TokenEstimator.REPLY_PRIMING_TOKENS + TokenEstimator.TOKENS_PER_MESSAGE;

    @Test
    void countsPromptAndCompletion(){
        // "hello world" is 2 tokens in o200k_base: "hello", " world"
        Usage usage = tokenCounter.count(request(100, "hello world"), "hello world");

        assertThat(usage).isEqualTo(new Usage(OVERHEAD + 2, 2, OVERHEAD + 4));
    }

    @Test
    void capsTheCompletionAtMaxTokens(){
        Usage usage = tokenCounter.count(request(5, "hi"), "word ".repeat(100));

        assertThat(usage.completionTokens()).isEqualTo(5);
    }

    @Test
    void promptNeverExceedsTheReservationBound(){
        ChatRequest request = request(100, "€€€€ naïve 日本語 hello");

        assertThat((long) tokenCounter.count(request, "").promptTokens())
                .isLessThanOrEqualTo(new TokenEstimator().promptUpperBound(request));
    }

    @Test
    void specialTokensInTheTextDoNotThrow(){
        Usage usage = tokenCounter.count(request(100, "<|endoftext|>"), "<|endoftext|>");

        assertThat(usage.completionTokens()).isPositive();
    }

    private static ChatRequest request(int maxTokens, String content){
        return new ChatRequest(
                "m",
                List.of(
                        new Message("user", content)
                ),
                null,
                maxTokens,
                null,
                null
        );
    }
}
