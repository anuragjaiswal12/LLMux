package dev.llmux.routing;

import dev.llmux.provider.LlmProvider;

public record Route(
        long modelId,
        String modelName,
        long providerId,
        String providerCode,
        String providerModelName,
        int priority,
        LlmProvider provider
) {
}
