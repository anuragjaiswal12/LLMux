package dev.llmux.usage;

import dev.llmux.IntegrationTest;
import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.team.TeamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.FLOAT_ARRAY;
import static org.awaitility.Awaitility.await;

public class UsageLogServiceTest extends IntegrationTest {

    @Autowired
    UsageLogService usageLogService;
    @Autowired
    UsagePublisher usagePublisher;
    @Autowired
    TeamService teamService;
    @Autowired
    VirtualKeyService virtualKeyService;
    @Autowired
    JdbcClient jdbcClient;

    private long teamId;
    private long keyId;

    @BeforeEach
    void setUp(){
        teamId = teamService.create("usage-" + System.nanoTime()).id();
        keyId = virtualKeyService.create(
                new CreateKeyRequest(
                        teamId,
                        null,
                        1_000_000L,
                        100,
                        100_000,
                        null,
                        null
                )
        ).id();
    }

    @Test
    void theSameEventTwiceIsChargedOnce(){
        UsageEvent usageEvent = event("ollama", UsageEvent.SUCCESS, 10, 5, 20);

        usageLogService.save(usageEvent);
        usageLogService.save(usageEvent);

        assertThat(rows(usageEvent)).isEqualTo(1);
        assertThat(spent()).isEqualTo(20);
    }

    @Test
    void aRejectedRequestIsSavedAtNoCost(){
        UsageEvent usageEvent = event(null, "rate_limit_exceeded", null, null, 0);

        usageLogService.save(usageEvent);

        assertThat(rows(usageEvent)).isEqualTo(1);
        assertThat(spent()).isZero();
    }

    @Test
    void aPublishedEventReachesTheDatabase(){
        UsageEvent usageEvent = event("ollama", UsageEvent.SUCCESS, 10, 5, 20);

        usagePublisher.publish(usageEvent);

        // The consumer runs on its own thread, and may first have to join its group
        await()
                .atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> {
                    assertThat(rows(usageEvent)).isEqualTo(1);
                    assertThat(spent()).isEqualTo(20);
                });
    }

    @Test
    void findReturnsOneKeysLogsInTheRangeNewestFirst(){
        Instant start = Instant.parse("2026-12-01T10:00:00Z");
        UsageEvent atStart = eventAt(start);
        UsageEvent oneHourLater = eventAt(start.plus(Duration.ofHours(1)));
        UsageEvent atEnd = eventAt(start.plus(Duration.ofHours(2)));

        usageLogService.save(atStart);
        usageLogService.save(oneHourLater);
        usageLogService.save(atEnd);

        assertThat(
                usageLogService.find(
                        keyId,
                        start.atOffset(ZoneOffset.UTC),
                        start.plus(Duration.ofHours(2)).atOffset(ZoneOffset.UTC),
                        100
                )
        )
                .extracting(UsageLog::requestId)
                .containsExactly(oneHourLater.requestId(), atStart.requestId());            // atEnd is not included
    }

    private UsageEvent event(
            String providerCode,
            String status,
            Integer promptTokens,
            Integer completionTokens,
            long costMicros
    ){
        return new UsageEvent(
                UUID.randomUUID().toString(),
                keyId,
                teamId,
                "m",
                providerCode,
                status,
                promptTokens,
                completionTokens,
                costMicros,
                false,
                100,
                Instant.now()
        );
    }

    private UsageEvent eventAt(Instant createdAt){
        return new UsageEvent(
                UUID.randomUUID().toString(),
                keyId,
                teamId,
                "m",
                "ollama",
                UsageEvent.SUCCESS,
                10,
                5,
                20,
                false,
                100,
                createdAt
        );
    }

    private long rows(UsageEvent usageEvent){
        return jdbcClient.sql("SELECT count(*) FROM usage_logs WHERE request_id = :id")
                .param("id", usageEvent.requestId())
                .query(Long.class)
                .single();
    }

    private long spent(){
        return jdbcClient.sql("SELECT budget_spent_micros FROM virtual_keys WHERE id = :id")
                .param("id", keyId)
                .query(Long.class)
                .single();
    }
}
