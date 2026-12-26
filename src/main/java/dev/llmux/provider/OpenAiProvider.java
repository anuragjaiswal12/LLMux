package dev.llmux.provider;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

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

    @Override
    public void stream(ChatRequest request, Consumer<String> onData) {
        restClient.post()
                .uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .body(request)
                .exchange((httpRequest, response) -> {       // closes the response when this returns or throws
                    if(response.getStatusCode().isError()) {
                        // The same exception type retrieve() throws, so Sprint 7's error handling covers both paths
                        throw new RestClientResponseException(
                                "Provider returned " + response.getStatusCode(),
                                response.getStatusCode(),
                                response.getStatusText(),
                                response.getHeaders(),
                                response.getBody().readAllBytes(),
                                StandardCharsets.UTF_8
                        );
                    }

                    // One reader for the whole body: it decodes UTF-8 across network packets.
                    // Decoding each packet on its own would split multi-byte characters like € or emoji.
                    BufferedReader bufferedReader = new BufferedReader(
                            new InputStreamReader(
                                    response.getBody(),
                                    StandardCharsets.UTF_8
                            )
                    );

                    String line;
                    while((line = bufferedReader.readLine()) != null){
                        if(!line.startsWith("data:")){
                            continue;   // blank lines between events, ": keep-alive" comments
                        }
                        String payload = line.substring("data:".length()).strip();
                        if(payload.equals("[DONE]")){
                            return null;
                        }
                        onData.accept(payload);
                    }
                    // A cut connection must not look like a finished answer
                    throw new IOException("Provider closed the stream before [DONE]");
                });
    }
}
