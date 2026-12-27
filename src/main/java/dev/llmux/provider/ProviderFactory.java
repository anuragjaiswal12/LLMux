package dev.llmux.provider;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpClient;
import java.time.Duration;

@Component
public class ProviderFactory {

    private final JsonMapper jsonMapper;
    private final ClientHttpRequestFactory requestFactory;

    public ProviderFactory(JsonMapper jsonMapper){
        this.jsonMapper = jsonMapper;

        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(120));
        this.requestFactory = factory;
    }

    public LlmProvider create(ProviderRow row){
        ProviderConfig config = jsonMapper.readValue(row.configJson(), ProviderConfig.class);

        // TODO Sprint 9: decrypt encryptedSecret with SecretCipher
        String secret = row.encryptedSecret();
        return switch (row.code()){
            case "openai", "ollama", "wiremock" -> new OpenAiProvider(config.baseUrl(), secret, requestFactory, jsonMapper);
            default -> throw new IllegalArgumentException("No adapter for provider code: " + row.code());
        };
    }
}
