package dev.llmux.provider;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestFactory;
import dev.llmux.provider.ProviderException.Kind;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

public class OpenAiProvider implements LlmProvider{

    private final RestClient restClient;
    private final JsonMapper jsonMapper;

    public OpenAiProvider(String baseUrl, String apiKey, ClientHttpRequestFactory requestFactory, JsonMapper jsonMapper){
        this.jsonMapper = jsonMapper;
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
        ChatResponse response;
        try{
            response = restClient.post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(ChatResponse.class);
        } catch(RestClientException ex){
            throw toProviderException(ex);
        }
        if(response == null){
            throw new ProviderException(
                    Kind.NEXT_ROUTE,
                    "Provider returned an empty body",
                    null
            );
        }
        return response;
    }

    @Override
    public void stream(ChatRequest request, Consumer<String> onData) {
        try{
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
        } catch(RestClientException ex){
            // Only the provider's own failures. A failed send to our client is an
            // UncheckedIOException: it passes through, so the provider isn't blamed for it.
            throw toProviderException(ex);
        }
    }

    private ProviderException toProviderException(RestClientException ex){
        if(ex instanceof RestClientResponseException responseException){
            int status = responseException.getStatusCode().value();
            String message = "Provider returned " + status + ": " + errorMessage(responseException.getResponseBodyAsString());
            return new ProviderException(kindOf(status), message, ex);
        }
        if(ex.getCause() instanceof HttpTimeoutException){
            return new ProviderException(Kind.TIMEOUT, "Provider timed out: " + ex.getMessage(), ex);
        }
        if(ex instanceof ResourceAccessException){
            // Connection refused, connection cut
            return new ProviderException(Kind.RETRY, "Provider unreachable: " + ex.getMessage(), ex);
        }
        // A 200 whose body isn't a chat response
        return new ProviderException(Kind.NEXT_ROUTE, "Unreadable provider response: " + ex.getMessage(), ex);
    }

    private static Kind kindOf(int status){
        return switch(status){
            case 400, 413, 422 -> Kind.BAD_REQUEST;
            case 408 -> Kind.RETRY;
            default -> status >= 500 ? Kind.RETRY : Kind.NEXT_ROUTE;
        };
    }

    /** The message from an OpenAI-style error body. Proxies often send HTML instead. */
    private String errorMessage(String body){
        try{
            JsonNode message = jsonMapper.readTree(body).path("error").path("message");
            return message.isString() ? message.asString() : "no error message";
        } catch(JacksonException ex){
            return "no error message";
        }
    }
}
