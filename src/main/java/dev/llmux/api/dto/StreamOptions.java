package dev.llmux.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

// Nested types don't inherit ChatRequest's ignoreUnknown: OpenAI already has more fields here
@JsonIgnoreProperties(ignoreUnknown = true)
public record StreamOptions(
        @JsonProperty("include_usage") Boolean includeUsage
) {
}
