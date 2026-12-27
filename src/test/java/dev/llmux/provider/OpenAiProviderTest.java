package dev.llmux.provider;

import dev.llmux.provider.ProviderException.Kind;
import com.github.tomakehurst.wiremock.WireMockServer;
import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

public class OpenAiProviderTest {

    private static final ChatRequest REQUEST = new ChatRequest(
            "m",
            List.of(
                    new Message(
                            "user",
                            "hi"
                    )
            ),
            null,
            10,
            null,
            null
    );

    static final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());

    private OpenAiProvider openAiProvider;

    @BeforeAll
    static void start(){
        server.start();
    }

    @AfterAll
    static void stop(){
        server.stop();
    }

    @BeforeEach
    void setUp(){
        server.resetAll();
        openAiProvider = providerAt("http://localhost:" + server.port() + "/v1");
    }

    @ParameterizedTest
    @CsvSource({
            "400, BAD_REQUEST", "413, BAD_REQUEST", "422, BAD_REQUEST",
            "401, NEXT_ROUTE", "403, NEXT_ROUTE", "404, NEXT_ROUTE", "429, NEXT_ROUTE",
            "408, RETRY", "500, RETRY", "503, RETRY"
    })
    void classifiesStatusCodesOnBothPaths(int status, Kind kind){
        givenResponse(status, "{\"error\":{\"message\":\"the reason\"}}");

        assertThatExceptionOfType(ProviderException.class)
                .isThrownBy(() -> openAiProvider.chat(REQUEST))
                .withMessageContaining("the reason")
                .satisfies(ex -> assertThat(ex.kind()).isEqualTo(kind));
        assertThatExceptionOfType(ProviderException.class)
                .isThrownBy(() -> openAiProvider.stream(REQUEST, payload -> {}))
                .withMessageContaining("the reason")
                .satisfies(ex -> assertThat(ex.kind()).isEqualTo(kind));
    }

    @Test
    void anHtmlErrorPageIsStillClassified(){
        givenResponse(502, "<html>Bad Gateway</html>");
        assertChatFailsWith(Kind.RETRY);
    }

    @Test
    void aTimeoutHasItsOwnKind(){
        server.stubFor(
                post(anyUrl())
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withFixedDelay(2000)
                        )
        );
        assertChatFailsWith(Kind.TIMEOUT);
    }

    @Test
    void connectionRefusedIsRetry(){
        openAiProvider = providerAt("http://localhost:1/v1");     // nothing listens on port 1
        assertChatFailsWith(Kind.RETRY);
    }

    @Test
    void anEmptyBodyIsNextRoute(){
        server.stubFor(
                post(anyUrl())
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                        )
        );
        assertChatFailsWith(Kind.NEXT_ROUTE);
    }

    @Test
    void aClientHangUpIsNotTheProvidersFailure(){
        givenResponse(200, "data: {}\n\ndata: [DONE]\n\n");

        assertThatExceptionOfType(UncheckedIOException.class)
                .isThrownBy(() -> openAiProvider.stream(REQUEST, payload -> {
                    throw new UncheckedIOException(new IOException("client gone"));
                }));
    }

    private void assertChatFailsWith(Kind kind){
        assertThatExceptionOfType(ProviderException.class)
                .isThrownBy(() -> openAiProvider.chat(REQUEST))
                .satisfies(ex -> assertThat(ex.kind()).isEqualTo(kind));
    }

    private static void givenResponse(int status, String body){
        server.stubFor(
                post(urlEqualTo("/v1/chat/completions"))
                        .willReturn(
                                aResponse()
                                        .withStatus(status)
                                        .withBody(body)
                        )
        );
    }

    private static OpenAiProvider providerAt(String baseUrl){
        HttpClient httpClient = HttpClient
                .newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(500));      // so the timeout test is quick
        return new OpenAiProvider(baseUrl, null, requestFactory, JsonMapper.builder().build());
    }
}
