package dev.llmux.ratelimit;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;
import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.api.dto.Usage;
import org.springframework.stereotype.Component;

/**
 * Counts tokens after the fact, for a stream whose provider sent no usage.
 * o200k_base (GPT-4o's tokenizer) stands in for every model, so for other model
 * families this is an estimate, not the provider's own count.
 */
@Component
public class TokenCounter {

    // One for all requests: an encoding holds no per-call state
    private final Encoding encoding = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);

    /**
     * Never above the reservation: each token is at least one byte, so the prompt is at most
     * promptUpperBound(), and the completion is capped at max_tokens.
     */
    public Usage count(ChatRequest request, String completionText){
        int prompt = TokenEstimator.REPLY_PRIMING_TOKENS;
        for(Message message : request.messages()){
            prompt += TokenEstimator.TOKENS_PER_MESSAGE + tokens(message.content());
        }
        // maxTokens is always set here: prepare() applies the default
        int completion = Math.min(tokens(completionText), request.maxTokens());
        return new Usage(prompt, completion, prompt + completion);
    }

    // "Ordinary": text like <|endoftext|> counts as plain text. The other variant throws on
    // it, and the prompt comes from the client.
    private int tokens(String text){
        return text == null ? 0 : encoding.countTokensOrdinary(text);
    }
}
