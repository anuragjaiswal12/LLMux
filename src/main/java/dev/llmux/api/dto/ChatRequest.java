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
        Boolean stream,
        @JsonProperty("stream_options") StreamOptions streamOptions
) {
    public boolean streaming(){
        return Boolean.TRUE.equals(stream);
    }
    /** Whether the client wants the final usage chunk. The provider is always asked for it. */
    public boolean clientWantsUsage(){
        return streamOptions != null && Boolean.TRUE.equals(streamOptions.includeUsage());
    }

    /**
     * The request as the provider gets it: the provider's own model name, and on a stream always
     * the usage chunk, because that is what the stream is billed from. Non-streaming calls never
     * carry stream_options: OpenAI rejects it there with a 400.
     */
    public ChatRequest forUpstream(String providerModelName){
        StreamOptions upstreamOptions = streaming() ? new StreamOptions(true) : null;
        return new ChatRequest(
                providerModelName,
                messages,
                temperature,
                maxTokens,
                stream,
                upstreamOptions
        );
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
                        stream,
                        streamOptions
                );
    }
}
