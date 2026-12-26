package dev.llmux.api.dto;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ChatRequestTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void fillsTheDefaultWhenMaxTokensIsMissing(){
        assertThat(
                request(null)
                        .withDefaultMaxTokens(1024)
                        .maxTokens()
        ).isEqualTo(1024);
    }

    @Test
    void keepsTheClientsMaxTokens(){
        assertThat(
                request(100)
                        .withDefaultMaxTokens(1024)
                        .maxTokens()
        ).isEqualTo(100);
    }

    @Test
    void theDefaultIsSentUpstream(){
        String json = jsonMapper.writeValueAsString(
                request(null)
                        .withDefaultMaxTokens(1024)
        );

        assertThat(json).contains("\"max_tokens\":1024");
    }

    @Test
    void acceptsMaxCompletionTokens(){
        String body = """
                {"model": "m", "messages": [{"role": "user", "content": "hi"}],
                "max_completion_tokens": 50}
                """;
        assertThat(
                jsonMapper
                        .readValue(body, ChatRequest.class)
                        .maxTokens()
        ).isEqualTo(50);
    }

    @Test
    void aStreamAlwaysAsksTheProviderForUsage(){
        ChatRequest fromClient = jsonMapper.readValue("""
                {"model": "m", "messages": [{"role": "user", "content": "hi"}], "stream": true}
                """, ChatRequest.class);
        String json = jsonMapper.writeValueAsString(fromClient.forUpstream("provider-name"));

        assertThat(json)
                .contains("\"model\":\"provider-name\"")
                .contains("\"stream_options\":{\"include_usage\":true}");
    }

    @Test
    void aNormalCallNeverSendsStreamOptions(){
        ChatRequest fromClient = jsonMapper.readValue("""
                {"model": "m", "messages": [{"role": "user", "content": "hi"}],
                "stream_options": {"include_usage": true}}
                """, ChatRequest.class);
        String json = jsonMapper.writeValueAsString(fromClient.forUpstream("m"));

        assertThat(json).doesNotContain("stream_options");
    }

    @Test
    void readsWhetherTheClientWantsUsage(){
        ChatRequest withUsage = jsonMapper.readValue("""
                {"model": "m", "messages": [{"role": "user", "content": "hi"}], "stream": true,
                "stream_options": {"include_usage": true, "include_obfuscation": false}}
                """, ChatRequest.class);
        ChatRequest withoutUsage = jsonMapper.readValue("""
                {"model": "m", "messages": [{"role": "user", "content": "hi"}], "stream": true}
                """, ChatRequest.class);

        assertThat(withUsage.clientWantsUsage()).isTrue();
        assertThat(withoutUsage.clientWantsUsage()).isFalse();
    }

    private static ChatRequest request(Integer maxTokens){
        return new ChatRequest(
                "m",
                List.of(
                        new Message("user", "hi")
                ),
                null,
                maxTokens,
                null,
                null    // streamOptions
        );
    }
}
