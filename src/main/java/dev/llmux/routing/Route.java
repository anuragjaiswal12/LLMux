package dev.llmux.routing;

import dev.llmux.provider.LlmProvider;

public record Route(
        Long modelId,
        String modelName,
        Long providerId,
        String providerCode,
        String providerModelName,
        Integer priority,
        LlmProvider provider
) {
}
