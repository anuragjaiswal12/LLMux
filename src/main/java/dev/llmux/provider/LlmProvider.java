package dev.llmux.provider;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;

import java.util.function.Consumer;

public interface LlmProvider {
    ChatResponse chat(ChatRequest request);

    /**
     * Sends a streaming request and hands each SSE payload (the text after "data:") to onData,
     * in order, until the provider sends [DONE]. Blocks for the whole stream. Throws if the
     * provider fails, closes early, or onData throws.
     */
    void stream(ChatRequest request, Consumer<String> onData);
}
