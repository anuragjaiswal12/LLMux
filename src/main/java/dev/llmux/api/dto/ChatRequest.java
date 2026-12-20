package dev.llmux.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Positive;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatRequest(
        @NotBlank String model,
        @NotEmpty @Valid List<@Valid Message> messages,
        Double temperature,
        @Positive
        @JsonProperty("max_tokens")
        @JsonAlias("max_completion_tokens")
        Integer maxTokens,
        Boolean stream
) {
    public ChatRequest withModel(String newModel) {
        return new ChatRequest(newModel, messages, temperature, maxTokens, stream);
    }

    /** The client's max_tokens if it set one, otherwise the default. */
    public ChatRequest withDefaultMaxTokens(int defaultMaxTokens){
        return maxTokens != null
                ? this
                : new ChatRequest(
                        model,
                        messages,
                        temperature,
                        defaultMaxTokens,
                        stream
                );
    }
}
