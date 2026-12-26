package dev.llmux.api;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.auth.ApiKeyAuthFilter;
import dev.llmux.budget.BudgetService;
import dev.llmux.chat.ChatResult;
import dev.llmux.chat.ChatService;
import dev.llmux.chat.StreamRelay;
import dev.llmux.key.VirtualKey;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ChatController {

    private final ChatService chatService;
    private final StreamRelay streamRelay;

    /** Which provider answered. */
    public static final String PROVIDER_HEADER = "x-llmux-provider";

    public ChatController(ChatService chatService, StreamRelay streamRelay){
        this.chatService = chatService;
        this.streamRelay = streamRelay;
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<?> chat(@RequestAttribute(ApiKeyAuthFilter.KEY_ATTRIBUTE) VirtualKey virtualKey,
                                             @Valid @RequestBody ChatRequest request){
        if(request.streaming()){
            return streamRelay.stream(virtualKey, request);
        }
        ChatResult result = chatService.chat(virtualKey, request);
        return ResponseEntity
                .ok()
                .headers(result.rateLimitStatus().toHeaders())
                .header(BudgetService.REMAINING_HEADER, String.valueOf(result.budgetRemainingMicros()))
                .header(PROVIDER_HEADER, result.providerCode())
                .body(result.response());
    }
}
