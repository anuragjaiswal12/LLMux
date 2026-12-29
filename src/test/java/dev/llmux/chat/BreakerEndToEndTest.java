package dev.llmux.chat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.key.CreatedKey;
import dev.llmux.key.VirtualKey;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

// The real beans and application.yml. Only open-for is shorter, so the test doesn't wait 30 s.
@TestPropertySource(properties = "llmux.circuit-breaker.open-for=2s")
public class BreakerEndToEndTest extends IntegrationTest {

    private static final String MODEL = "breaker-test-model";
    private static final String PRIMARY = "/v1/chat/completions";
    private static final String BACKUP = "/backup/v1/chat/completions";
    private static final ChatRequest CHAT_REQUEST = new ChatRequest(
            MODEL,
            List.of(
                    new Message("user", "hi")
            ),
            null,
            10,
            null,
            null
    );

    static final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());

    @BeforeAll
    static void start(){
        server.start();
    }

    @AfterAll
    static void stop(){
        server.stop();
    }

    @Autowired
    JdbcClient jdbcClient;
    @Autowired
    ModelRegistry modelRegistry;
    @Autowired
    TeamService teamService;
    @Autowired
    VirtualKeyService virtualKeyService;
    @Autowired
    ChatService chatService;

    @Test
    void opensSurvivesAReloadAndClosesAgain() throws InterruptedException{
        jdbcClient.sql("INSERT INTO models (name) VALUES (:model) ON CONFLICT (name) DO NOTHING")
                .param("model", MODEL)
                .update();
        givenRoute("wiremock", "/v1", 1);
        givenRoute("ollama", "/backup/v1", 2);
        modelRegistry.reload();
        VirtualKey virtualKey = newKey();

        server.stubFor(post(urlEqualTo(PRIMARY)).willReturn(aResponse().withStatus(503)));
        server.stubFor(post(urlEqualTo(BACKUP)).willReturn(answer()));

        // 5 failures: the clients never notice, and the breaker opens
        for(int i = 0; i < 5; i++){
            assertThat(providerFor(virtualKey)).isEqualTo("ollama");
        }
        server.verify(10, postRequestedFor(urlEqualTo(PRIMARY)));       // 5 requests × 2 attempts

        // The reload builds new adapters, but the breaker stays open
        modelRegistry.reload();
        assertThat(providerFor(virtualKey)).isEqualTo("ollama");
        server.verify(10, postRequestedFor(urlEqualTo(PRIMARY)));       // still 10: not called

        // The primary recovers: one trial call closes the breaker
        server.stubFor(post(urlEqualTo(PRIMARY)).willReturn(answer()));
        Thread.sleep(2500);
        assertThat(providerFor(virtualKey)).isEqualTo("wiremock");
        assertThat(providerFor(virtualKey)).isEqualTo("wiremock");
    }

    private String providerFor(VirtualKey virtualKey){
        return chatService.chat(virtualKey, CHAT_REQUEST, UUID.randomUUID().toString()).providerCode();
    }

    private void givenRoute(String provideCode, String path, int priority){
        jdbcClient.sql("""
                INSERT INTO providers (code, display_name, auth_scheme, config)
                VALUES (:code, :code, 'BEARER_TOKEN', CAST(:config AS jsonb))
                ON CONFLICT (code) DO UPDATE SET config = EXCLUDED.config, is_active = TRUE
                """)
                .param("code", provideCode)
                .param("config",  "{\"base_url\": \"http://localhost:" + server.port() + path + "\"}")
                .update();
        jdbcClient.sql("""
                INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
                SELECT m.id, p.id, 'upstream-model', :priority FROM models m, providers p
                WHERE m.name = :model AND p.code = :code
                ON CONFLICT (model_id, priority) DO NOTHING
                """)
                .param("model", MODEL)
                .param("code", provideCode)
                .param("priority", priority)
                .update();
        jdbcClient.sql("""
                INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
                SELECT p.id, m.id, 1000000, 2000000, TIMESTAMPTZ '2026-01-01 00:00:00+00' FROM models m, providers p
                WHERE m.name = :model AND p.code = :code
                ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING
                """)
                .param("model", MODEL)
                .param("code", provideCode)
                .update();
    }

    private VirtualKey newKey(){
        long teamId = teamService.create("breaker-" + System.nanoTime()).id();
        CreatedKey createdKey = virtualKeyService.create(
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
        return virtualKeyService.findByRawKey(createdKey.key()).orElseThrow();
    }

    private static ResponseDefinitionBuilder answer(){
        return aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"c1","object":"chat.completion","created":1,"model":"upstream-model","choices":[],
                        "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""");
    }
}
