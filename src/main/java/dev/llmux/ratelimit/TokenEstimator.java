package dev.llmux.ratelimit;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Token counts for a request, worked out before the call.
 *   estimate()            → rough total, for the TPM limit
 *   promptUpperBound()    → the prompt can't use more tokens than this, for budget reservations
 *   maxCompletionTokens() → the reply can't use more tokens than this
 */
@Component
public class TokenEstimator {
    static final int BYTES_PER_TOKEN = 4;        // rough average for English text
    // Chat-template tokens around each message. Common templates (OpenAI, ChatML, Llama 3)
    // use 3–5; 8 leaves room, so promptUpperBound() is still a true upper bound.
    static final int TOKENS_PER_MESSAGE = 8;
    static final int REPLY_PRIMING_TOKENS = 8;
    public static final int DEFAULT_MAX_TOKENS = 1024;  // sent upstream by ChatService

    /** For the TPM limit: a typical prompt size plus the longest possible reply. */
    public long estimate(ChatRequest request) {
        return promptTokens(request, BYTES_PER_TOKEN) + maxCompletionTokens(request);
    }

    /** For budget reservations: every token is at least one byte, so the prompt can't be bigger than this. */
    public long promptUpperBound(ChatRequest request) {
        return promptTokens(request, 1);
    }

    /** The provider never writes more than max_tokens. */
    public long maxCompletionTokens(ChatRequest request) {
        return request.maxTokens() != null ? request.maxTokens() : DEFAULT_MAX_TOKENS;
    }

    private static long promptTokens(ChatRequest request, int bytesPerToken) {
        long tokens = REPLY_PRIMING_TOKENS;
        for (Message message : request.messages()) {
            tokens += TOKENS_PER_MESSAGE + Math.ceilDiv(utf8Bytes(message.content()), bytesPerToken);
        }
        return tokens;
    }

    private static int utf8Bytes(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }
}
