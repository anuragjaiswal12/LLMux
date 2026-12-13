package dev.llmux.provider;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

public class OpenAiProvider implements LlmProvider{

    private final RestClient restClient;

    public OpenAiProvider(String baseUrl, String apiKey, ClientHttpRequestFactory requestFactory){
        RestClient.Builder builder= RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory);

        if(apiKey != null && !apiKey.isBlank()){
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
        }
        this.restClient = builder.build();
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        return restClient.post()
                .uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(ChatResponse.class);
    }
}
