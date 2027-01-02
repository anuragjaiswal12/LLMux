package dev.llmux.usage;

import com.github.tomakehurst.wiremock.WireMockServer;
import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Message;
import dev.llmux.chat.ChatResult;
import dev.llmux.chat.ChatService;
import dev.llmux.key.CreatedKey;
import dev.llmux.key.VirtualKey;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.provider.ProviderException;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;

/** The whole path, with only the provider faked: request, Redis, Kafka, consumer, PostgreSQL. */
public class UsagePipelineTest extends IntegrationTest {

    private static final String MODEL = "pipeline-test-model";
    private static final String PATH = "/v1/chat/completions";
    private static final long LIMIT = 1_000_000;
    private static final long COST = 20;            // 10 prompt × 1 + 5 completion × 2 micro-USD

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

    static final WireMockServer provider = new WireMockServer(wireMockConfig().dynamicPort());

    @BeforeAll
    static void startProvider(){
        provider.start();
    }

    @AfterAll
    static void stopProvider(){
        provider.stop();
    }

    @Autowired
    ChatService chatService;
    @Autowired
    UsagePublisher usagePublisher;
    @Autowired
    VirtualKeyService virtualKeyService;
    @Autowired
    TeamService teamService;
    @Autowired
    ModelRegistry modelRegistry;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    JdbcClient jdbcClient;

    private long teamId;
    private CreatedKey createdKey;

    @BeforeEach
    void setUp(){
        provider.resetAll();
        givenRoute();
        teamId = teamService.create("pipeline-" + System.nanoTime()).id();
        createdKey = virtualKeyService.create(
                new CreateKeyRequest(
                        teamId,
                        null,
                        LIMIT,
                        100,
                        1_000_000,
                        null,
                        null
                )
        );
    }

    @Test
    void spendSurvivesARedisWipe(){
        givenProviderAnswers();
        chatService.chat(virtualKey(), CHAT_REQUEST, newRequestId());
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(spent()).isEqualTo(COST));

        // What a Redis restart does to this key
        redisTemplate.delete("budget:{" + createdKey.id() + "}");
        redisTemplate.delete("budget:{" + createdKey.id() + "}:expiry");

        ChatResult afterWipe = chatService.chat(virtualKey(), CHAT_REQUEST, newRequestId());

        // Both requests count. Before Sprint 8 the first one was forgotten here.
        assertThat(afterWipe.budgetRemainingMicros()).isEqualTo(LIMIT - 2 * COST);
    }

    @Test
    void aDuplicateEventIsChargedOnce(){
        UsageEvent usageEvent = event();
        UsageEvent lastEvent = event();

        usagePublisher.publish(usageEvent);
        usagePublisher.publish(usageEvent);
        usagePublisher.publish(lastEvent);

        // One key means one partition, read in order: once "last" is saved, the duplicate was handled too
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(rows(lastEvent.requestId())).isEqualTo(1));
        assertThat(rows(usageEvent.requestId())).isEqualTo(1);
        assertThat(spent()).isEqualTo(2 * COST);        // "usageEvent" once, plus "lastEvent"
    }

    @Test
    void aFailedRequestIsSavedAtNoCost(){
        provider.stubFor(
                post(
                        urlEqualTo(PATH)
                )
                        .willReturn(
                                aResponse()
                                        .withStatus(503)
                        )
        );

        String requestId = newRequestId();
         assertThatThrownBy(() ->
                 chatService.chat(virtualKey(), CHAT_REQUEST, requestId)
         ).isInstanceOf(ProviderException.class);

         await().atMost(Duration.ofSeconds(30))
                 .untilAsserted(() -> assertThat(rows(requestId)).isEqualTo(1));
         String status = jdbcClient.sql("SELECT status FROM usage_logs WHERE request_id = :id")
                 .param("id", requestId)
                 .query(String.class)
                 .single();
         assertThat(status).isEqualTo("provider_error");
         assertThat(spent()).isZero();
    }

    // ---- helpers ----

    /** Read again each time, as ApiKeyAuthFilter does on every request, so it carries the saved spend. */
    private VirtualKey virtualKey(){
        return virtualKeyService.findByRawKey(createdKey.key()).orElseThrow();
    }

    private static String newRequestId(){
        return UUID.randomUUID().toString();
    }

    private UsageEvent event(){
        return new UsageEvent(
                newRequestId(),
                createdKey.id(),
                teamId,
                MODEL,
                "wiremock",
                UsageEvent.SUCCESS,
                10,
                5,
                COST,
                false,
                100,
                Instant.now()
        );
    }

    private long rows(String requestId){
        return jdbcClient.sql("SELECT count(*) FROM usage_logs WHERE request_id = :id")
                .param("id", requestId)
                .query(Long.class)
                .single();
    }

    private long spent(){
        return jdbcClient.sql("SELECT budget_spent_micros FROM virtual_keys WHERE id = :id")
                .param("id", createdKey.id())
                .query(Long.class)
                .single();
    }

    private static void givenProviderAnswers(){
        provider.stubFor(
                post(urlEqualTo(PATH))
                        .willReturn(
                                aResponse()
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("""
                                                {"id":"c1","object":"chat.completion","created":1,"model":"upstream-model","choices":[],
                                                "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}""")
                        )
        );
    }

    /** One route to the fake provider, at 1 and 2 micro-USD per token. */
    private void givenRoute(){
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
        jdbcClient.sql("""
                INSERT INTO model_routes (model_id, provider_id, provider_model_name, priority)
                SELECT m.id, p.id, 'upstream-model', 1 FROM models m, providers p
                WHERE m.name = :model AND p.code = 'wiremock'
                ON CONFLICT (model_id, priority) DO NOTHING
                """)
                .param("model", MODEL)
                .update();
        jdbcClient.sql("""
                INSERT INTO pricing (provider_id, model_id, input_micros_per_million, output_micros_per_million, effective_from)
                SELECT p.id, m.id, 1000000, 2000000, TIMESTAMPTZ '2026-01-01 00:00:00+00' FROM models m, providers p
                WHERE m.name = :model AND p.code = 'wiremock'
                ON CONFLICT (provider_id, model_id, effective_from) DO NOTHING
                """)
                .param("model", MODEL)
                .update();
        modelRegistry.reload();
    }
}
