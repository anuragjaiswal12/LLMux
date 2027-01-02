package dev.llmux.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Service
public class UsageLogService {

    private static final Logger log = LoggerFactory.getLogger(UsageLogService.class);

    private final JdbcClient jdbcClient;

    public UsageLogService(JdbcClient jdbcClient){
        this.jdbcClient = jdbcClient;
    }

    /** Saves the event and adds its cost to the key, both or neither. Safe to call twice with the same event. */
    @Transactional
    public void save(UsageEvent usageEvent){
        int inserted = jdbcClient.sql("""
                INSERT INTO usage_logs (request_id, virtual_key_id, team_id, model, provider_code, status,
                                        prompt_tokens, completion_tokens, cost_micros, streamed, latency_ms, created_at)
                VALUES (:requestId, :keyId, :teamId, :model, :providerCode, :status,
                        :promptTokens, :completionTokens, :costMicros, :streamed, :latencyMs, :createdAt)
                ON CONFLICT (request_id) DO NOTHING
                """)
                .param("requestId", usageEvent.requestId())
                .param("keyId", usageEvent.keyId())
                .param("teamId", usageEvent.teamId())
                .param("model", usageEvent.model())
                .param("providerCode", usageEvent.providerCode())
                .param("status", usageEvent.status())
                .param("promptTokens", usageEvent.promptTokens())
                .param("completionTokens", usageEvent.completionTokens())
                .param("costMicros", usageEvent.costMicros())
                .param("streamed", usageEvent.streamed())
                .param("latencyMs", usageEvent.latencyMs())
                // The PostgreSQL driver takes an OffsetDateTime, not an Instant
                .param("createdAt", usageEvent.createdAt().atOffset(ZoneOffset.UTC))
                .update();

        if(inserted == 0){
            log.warn("Usage event {} was already saved; skipping it", usageEvent.requestId());
            return;
        }

        if(usageEvent.costMicros() > 0){
            // Added in SQL, not read and written back: two consumers can't overwrite each other
            jdbcClient.sql("""
                    UPDATE virtual_keys
                    SET budget_spent_micros = budget_spent_micros + :costMicros
                    WHERE id = :keyId
                    """)
                    .param("costMicros", usageEvent.costMicros())
                    .param("keyId", usageEvent.keyId())
                    .update();
        }
    }

    /** One key's requests, newest first. "from" is included, "to" is not. */
    public List<UsageLog> find(long keyId, OffsetDateTime from, OffsetDateTime to, int limit){
        return jdbcClient.sql("""
                SELECT request_id, virtual_key_id AS key_id, team_id, model, provider_code, status,
                       prompt_tokens, completion_tokens, cost_micros, streamed, latency_ms, created_at
                FROM usage_logs
                WHERE virtual_key_id = :keyId AND created_at >= :from AND created_at < :to
                ORDER BY created_at DESC, id DESC
                LIMIT :limit
                """)
                .param("keyId", keyId)
                .param("from", from)
                .param("to", to)
                .param("limit", limit)
                .query(UsageLog.class)
                .list();
    }
}
