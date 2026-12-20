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

    private static ChatRequest request(Integer maxTokens){
        return new ChatRequest(
                "m",
                List.of(
                        new Message("user", "hi")
                ),
                null,
                maxTokens,
                null
        );
    }
}
