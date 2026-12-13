package dev.llmux.api.dto;

import java.util.List;

public record ChatResponse(
        String id,
        String object,
        Long created,
        String model,
        List<Choice> choices,
        Usage usage
) {
    public ChatResponse withModel(String newModel) {
        return new ChatResponse(id, object, created, newModel, choices, usage);
    }
}
