package dev.llmux.api;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.error.GatewayException;
import dev.llmux.auth.ApiKeyAuthFilter;
import dev.llmux.budget.BudgetService;
import dev.llmux.chat.ChatResult;
import dev.llmux.chat.ChatService;
import dev.llmux.key.VirtualKey;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService){
        this.chatService = chatService;
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<ChatResponse> chat(@RequestAttribute(ApiKeyAuthFilter.KEY_ATTRIBUTE) VirtualKey virtualKey,
                                             @Valid @RequestBody ChatRequest request){
        if(Boolean.TRUE.equals(request.stream())){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "invalid_request_error",
                    "Streaming is not supported yet"
            );
        }
        ChatResult result = chatService.chat(virtualKey, request);
        return ResponseEntity
                .ok()
                .headers(result.rateLimitStatus().toHeaders())
                .header(BudgetService.REMAINING_HEADER, String.valueOf(result.budgetRemainingMicros()))
                .body(result.response());
    }
}
