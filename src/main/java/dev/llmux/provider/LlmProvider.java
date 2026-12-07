package dev.llmux.provider;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;

public interface LlmProvider {
    ChatResponse chat(ChatRequest request);
}
