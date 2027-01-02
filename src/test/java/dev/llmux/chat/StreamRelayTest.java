package dev.llmux.chat;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.api.dto.Usage;
import dev.llmux.key.CreatedKey;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.ratelimit.TokenCounter;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.team.TeamService;
import dev.llmux.usage.UsageEvent;
import dev.llmux.usage.UsagePublisher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

// A real server: MockMvc can't show chunks arriving over time or a client hanging up.
// A 2 s stream timeout, so the timeout test doesn't take 4 minutes.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"llmux.stream-timeout=2s", "llmux.circuit-breaker.min-calls=1000"})
public class StreamRelayTest extends IntegrationTest {

    private static final String MODEL = "stream-test-model";

    private static final String BODY = """
            {"model": "stream-test-model", "stream": true, "messages": [{"role": "user", "content": "hi"}]}""";

    private static final String PRIMARY = "/v1/chat/completions";
    private static final String BACKUP = "/backup/v1/chat/completions";

    // The request as prepare() sees it (max_tokens defaulted), to work out what a count charges
    private static final ChatRequest PREPARED = new ChatRequest(
            MODEL,
            List.of(
                    new Message("user", "hi")
            ),
            null,
            1024,
            true,
            null
    );

    static final WireMockServer provider = new WireMockServer(wireMockConfig().dynamicPort());

    @BeforeAll
    static void startProvider(){
        provider.start();
    }

    @AfterAll
    static void stopProvider(){
        provider.stop();
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbcClient;
    @Autowired
    ModelRegistry modelRegistry;
    @Autowired
    TeamService teamService;
    @Autowired
    VirtualKeyService virtualKeyService;
    @Autowired
    TokenCounter tokenCounter;
    @Autowired
    StringRedisTemplate redisTemplate;

    @MockitoBean
    UsagePublisher usagePublisher;

    private final HttpClient httpClient = HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    private CreatedKey createdKey;

    @BeforeEach
    void setUp(){
        provider.resetAll();

        // The provider code must be "wiremock" for ProviderFactory. Its port changes every run.
        jdbcClient.sql("""
                INSERT INTO providers (code, display_name, auth_scheme, config)
                VALUES ('wiremock', 'WireMock (test)', 'BEARER_TOKEN', CAST(:config AS jsonb))
                ON CONFLICT (code) DO UPDATE SET config = EXCLUDED.config, is_active = TRUE
                """)
                .param("config", "{\"base_url\": \"http://localhost:" + provider.port() + "/v1\"}")
                .update();
        jdbcClient.sql("INSERT INTO models (name) VALUES (:model) ON CONFLICT (name) DO NOTHING")
                .param("model", MODEL)
                .update();
        // A different upstream name, so the test can see LLMux put the client's name back
        jdbcClient.sql("""
                INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
                SELECT m.id, p.id, 'upstream-model', 1 FROM models m, providers p
                WHERE m.name = :model AND p.code = 'wiremock'
                ON CONFLICT (model_id, priority) DO NOTHING
                """)
                .param("model", MODEL)
                .update();
        // 1 and 2 micro-USD per token: every expected cost is prompt + 2 × completion, no rounding
        jdbcClient.sql("""
                INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
                SELECT p.id, m.id, 1000000, 2000000, TIMESTAMPTZ '2026-01-01 00:00:00+00' FROM models m, providers p
                WHERE m.name = :model AND p.code = 'wiremock'
                ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING
                """)
                .param("model", MODEL)
                .update();

        // A second route on the same WireMock server under /backup, at 3 and 6 micro-USD per token
        jdbcClient.sql("""
                INSERT INTO providers (code, display_name, auth_scheme, config)
                VALUES ('ollama', 'Backup (test)', 'BEARER_TOKEN', CAST(:config AS jsonb))
                ON CONFLICT (code) DO UPDATE SET config = EXCLUDED.config, is_active = TRUE
                """)
                .param("config", "{\"base_url\": \"http://localhost:" + provider.port() + "/backup/v1\"}")
                .update();
        jdbcClient.sql("""
                INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
                SELECT m.id, p.id, 'upstream-model', 2 FROM models m, providers p
                WHERE m.name = :model AND p.code = 'ollama'
                ON CONFLICT (model_id, priority) DO NOTHING
                """)
                .param("model", MODEL)
                .update();
        jdbcClient.sql("""
                INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
                SELECT p.id, m.id, 3000000, 6000000, TIMESTAMPTZ '2026-01-01 00:00:00+00' FROM models m, providers p
                WHERE m.name = :model AND p.code = 'ollama'
                ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING
                """)
                .param("model", MODEL)
                .update();

        modelRegistry.reload();
        // A fresh key per test, so each test starts with its own empty budget in Redis
        long teamId = teamService.create("stream-" + System.nanoTime()).id();
        createdKey = virtualKeyService.create(
                new CreateKeyRequest(
                        teamId,
                        null,
                        1_000_000L,
                        100,
                        1_000_000,
                        null,
                        null
                )
        );
    }

    @Test
    void streamsChunksAndBillsFromTheProvidersUsage() throws Exception{
        givenProviderStreams(sse(chunk("Hello"), chunk(" world"), USAGE));

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("Hello", " world")
                .contains("\"model\":\"" + MODEL + "\"")    // the client's name, not the provider's
                .doesNotContain("upstream-model")
                .doesNotContain("usage");                   // the client didn't ask for it
        assertThat(response.body().trim()).endsWith("[DONE]");
        assertThat(budget("spent")).isEqualTo(10 + 2 * 5);  // usage: 10 prompt, 5 completion
        assertThat(budget("reserved")).isZero();
        assertThat(recordedEvent().status()).isEqualTo("success");
    }

    @Test
    void noUsageChunkChargesTheCount() throws Exception{
        givenProviderStreams(sse(chunk("Hello"), chunk(" world")));

        httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(budget("spent")).isEqualTo(cost(tokenCounter.count(PREPARED, "Hello world")));
        assertThat(budget("reserved")).isZero();
    }

    @Test
    void aClientThatHangsUpPaysForWhatWasStreamed() throws Exception{
        givenProviderStreamsSlowly();

        HttpResponse<InputStream> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofInputStream());
        try(BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))){
            assertThat(bufferedReader.readLine()).startsWith("data:");      // the stream has started
        }   // closing here hangs up mid-stream

        awaitNoHold();
        assertThat(budget("spent"))
                .isPositive()
                .isLessThan(cost(tokenCounter.count(PREPARED, "word ".repeat(40))));
        assertThat(recordedEvent().status()).isEqualTo("client_disconnected");
    }

    @Test
    void aStreamPastItsDeadlineEndsWithATimeoutEvent() throws Exception{
        givenProviderStreamsSlowly();       // 5 s of chunks against a 2 s deadline

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.body())
                .contains("\"type\":\"timeout\"")
                .doesNotContain("[DONE]");
        awaitNoHold();
        assertThat(budget("spent")).isPositive();       // chunks arrived before the deadline, so they're charged
        assertThat(recordedEvent().status()).isEqualTo("timeout");
    }

    @Test
    void aProviderErrorBeforeTheFirstChunkChargesNothing() throws Exception{
        provider.stubFor(
                post(urlEqualTo("/v1/chat/completions"))
                        .willReturn(
                                aResponse()
                                        .withStatus(503)
                                        .withBody("{\"error\":{\"message\":\"overloaded\"}}")
                        )
        );

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(502);       // a real status: no headers were sent yet
        assertThat(response.body()).contains("provider_error");
        assertThat(budget("spent")).isZero();
        assertThat(budget("reserved")).isZero();
    }

    @Test
    void fallsBackBeforeTheFirstChunk() throws Exception{
        provider.stubFor(post(urlEqualTo(PRIMARY)).willReturn(aResponse().withStatus(503)));
        givenBackupStreams(sse(chunk("Hello"), USAGE));

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("x-llmux-provider")).hasValue("ollama");
        assertThat(response.body()).contains("Hello").doesNotContain("error");
        assertThat(response.body().trim()).endsWith("[DONE]");
        provider.verify(2, postRequestedFor(urlEqualTo(PRIMARY)));      // the call and one retry
        assertThat(budget("spent")).isEqualTo(10 * 3 + 5 * 6);          // the backup's price
        assertThat(budget("reserved")).isZero();
    }

    @Test
    void neverSwitchesProviderAfterTheFirstChunk() throws Exception{
        givenProviderStreams("data: " + chunk("Hello") + "\n\n");       // cut off: no [DONE]
        givenBackupStreams(sse(chunk("Different"), USAGE));

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("Hello", "provider_error")
                .doesNotContain("Different", "[DONE]");
        provider.verify(1, postRequestedFor(urlEqualTo(PRIMARY)));      // not retried either
        provider.verify(0, postRequestedFor(urlEqualTo(BACKUP)));
        assertThat(budget("spent")).isPositive();
        assertThat(budget("reserved")).isZero();
        assertThat(recordedEvent().status()).isEqualTo("provider_error");
    }

    @Test
    void aRejectedStreamIsA400() throws Exception{
        provider.stubFor(post(urlEqualTo(PRIMARY)).willReturn(
                aResponse().withStatus(400).withBody("{\"error\":{\"message\":\"context too long\"}}")
        ));

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("context too long");
        provider.verify(0, postRequestedFor(urlEqualTo(BACKUP)));
        assertThat(budget("reserved")).isZero();
    }

    @Test
    void noFirstChunkBeforeTheDeadlineIsA504() throws Exception{
        provider.stubFor(post(urlEqualTo(PRIMARY)).willReturn(aResponse().withStatus(200).withFixedDelay(5000)));

        HttpResponse<String> response = httpClient.send(request(), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(response.body()).contains("\"type\":\"timeout\"");
        provider.verify(0, postRequestedFor(urlEqualTo(BACKUP)));       // out of time: don't start another
        assertThat(budget("spent")).isZero();
        assertThat(budget("reserved")).isZero();
        assertThat(recordedEvent().status()).isEqualTo("timeout");
    }

    // ---- helpers ----
    /** Exactly one event per stream. Mockito.verify in full: WireMock has a static verify() too. */
    private UsageEvent recordedEvent(){
        ArgumentCaptor<UsageEvent> usageEventArgumentCaptor = ArgumentCaptor.forClass(UsageEvent.class);
        Mockito.verify(usagePublisher, Mockito.timeout(2000)).publish(usageEventArgumentCaptor.capture());
        return usageEventArgumentCaptor.getValue();
    }

    private static final String USAGE = """
            {"id":"c1","object":"chat.completion.chunk","model":"upstream-model","choices":[],
            "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""
            .replace("\n", "");

    private static String chunk(String content){
        return """
                {"id":"c1","object":"chat.completion.chunk","model":"upstream-model",
                "choices":[{"index":0,"delta":{"content":"%s"},"finish_reason":null}]}"""
                .replace("\n", "")
                .formatted(content);
    }

    /** An OpenAI-style SSE body: one data line per payload, then [DONE]. */
    private static String sse(String... payloads){
        StringBuilder body = new StringBuilder();
        for(String payload : payloads){
            body.append("data: ").append(payload).append("\n\n");
        }
        return body.append("data: [DONE]\n\n").toString();
    }

    private void givenProviderStreams(String body){
        provider.stubFor(
                post(urlEqualTo("/v1/chat/completions"))
                        .willReturn(
                                aResponse()
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(body)
                        )
        );
    }

    /** 40 chunks dribbled out over 5 s, cut at byte boundaries, not event boundaries. */
    private void givenProviderStreamsSlowly(){
        String[] chunks = new String[40];
        Arrays.fill(chunks, chunk("word "));
        provider.stubFor(
                post(urlEqualTo("/v1/chat/completions"))
                        .willReturn(
                                aResponse()
                                        .withHeader("Content-Type", "text/event-stream")
                                        .withBody(sse(chunks))
                                        .withChunkedDribbleDelay(20, 5000)
                        )
        );
    }

    private HttpRequest request(){
        return HttpRequest
                .newBuilder(URI.create("http://localhost:" + port + "/v1/chat/completions"))
                .header("Authorization", "Bearer " + createdKey.key())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(BODY))
                .build();
    }

    private long budget(String field){
        Object value = redisTemplate.opsForHash().get("budget:{" + createdKey.id() + "}", field);
        return value == null ? 0 : Long.parseLong(value.toString());
    }

    /** Billing runs on the stream thread. After a hang-up the test can't see when it ends, so wait. */
    private void awaitNoHold() throws InterruptedException{
        for(int i = 0; i < 100 && budget("reserved") != 0; i++){
            Thread.sleep(50);
        }
        assertThat(budget("reserved")).isZero();
    }

    private static long cost(Usage usage){
        return usage.promptTokens() + 2L * usage.completionTokens();
    }

    private void givenBackupStreams(String body){
        provider.stubFor(post(urlEqualTo(BACKUP)).willReturn(
                aResponse().withHeader("Content-Type", "text/event-stream").withBody(body)
        ));
    }
}
