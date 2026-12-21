package dev.llmux.key;

import dev.llmux.api.admin.CreateKeyRequest;
import dev.llmux.api.admin.UpdateKeyRequest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.*;

@Service
public class VirtualKeyService {

    private static final int RANDOM_BYTES = 32;
    private static final int DISPLAY_EXTRA_CHARS = 4;

    private final JdbcClient jdbc;
    private final BudgetService budgetService;
    private final String keyPrefix;

    private static final SecureRandom RANDOM = new SecureRandom();

    private record KeyRow(
            long id,
            long teamId,
            boolean active,
            OffsetDateTime expiresAt,
            int rpmLimit,
            int tpmLimit,
            long budgetLimitMicros,
            long budgetSpentMicros
    ){}

    public VirtualKeyService(JdbcClient jdbc, BudgetService budgetService, @Value("${llmux.key-prefix}") String keyPrefix){
        if(!keyPrefix.matches("[A-Za-z0-9_]{1,12}")){
            throw new IllegalStateException("llmux.key-prefix must be 1-12 characters of A-Z, a-z, 0-9 or _, got '" + keyPrefix + "'");
        }
        if(keyPrefix.startsWith("sk-") || keyPrefix.startsWith("pk-")){
            throw new IllegalStateException("llmux.key-prefix must not start with sk- or pk-");
        }
        this.jdbc = jdbc;
        this.budgetService = budgetService;
        this.keyPrefix = "sk-" + keyPrefix + "-";
    }

    public Optional<VirtualKey> findByRawKey(String rawKey){
        // No prefix check: keys issued under an older prefix must keep working.
        // The hash is the lookup, so the prefix is never compared here.
        return jdbc.sql("""
                SELECT
                id, team_id, is_active AS active, expires_at, rpm_limit, tpm_limit, budget_limit_micros, budget_spent_micros
                FROM virtual_keys
                WHERE key_hash = :hash
                """)
                .param("hash", sha256Hex(rawKey))
                .query(KeyRow.class)
                .optional()
                .map(keyRow -> new VirtualKey(
                        keyRow.id(),
                        keyRow.teamId(),
                        keyRow.active(),
                        keyRow.expiresAt(),
                        allowedModels(keyRow.id()),
                        keyRow.rpmLimit(),
                        keyRow.tpmLimit(),
                        keyRow.budgetLimitMicros(),
                        keyRow.budgetSpentMicros()
                ));
    }

    @Transactional
    public CreatedKey create(CreateKeyRequest request){
        boolean teamExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM teams WHERE id = :id)")
                .param("id", request.teamId())
                .query(Boolean.class)
                .single();

        if(!teamExists){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "team_not_found",
                    "No team with id " + request.teamId()
            );
        }

        // De-duplicate: the table's primary key would reject the same model twice
        List<String> models = request.allowedModels() == null
                ? List.of()
                : List.copyOf(new LinkedHashSet<>(request.allowedModels()));

        List<Long> modelIds = new ArrayList<>();
        for(String name : models){
            long modelId = jdbc.sql("SELECT id FROM models WHERE name = :name")
                    .param("name", name)
                    .query(Long.class)
                    .optional()
                    .orElseThrow(() -> new GatewayException(
                            HttpStatus.BAD_REQUEST,
                            "model_not_found",
                            "Unknown model '" + name + "'"
                    ));
            modelIds.add(modelId);
        }

        String rawKey = generateKey();
        long keyId = jdbc.sql("""
                        INSERT INTO virtual_keys (key_hash, key_prefix, team_id, owner_id,
                                                  budget_limit_micros, rpm_limit, tpm_limit, expires_at)
                        VALUES (:hash, :prefix, :teamId, :ownerId, :budget, :rpm, :tpm, :expiresAt)
                        RETURNING id
                """)
                .param("hash", sha256Hex(rawKey))
                .param("prefix", displayPrefix(rawKey))
                .param("teamId", request.teamId())
                .param("ownerId", request.ownerId())
                .param("budget", request.budgetLimitMicros())
                .param("rpm", request.rpmLimit())
                .param("tpm", request.tpmLimit())
                .param("expiresAt", request.expiresAt())
                .query(Long.class)
                .single();
        for (long modelId : modelIds){
            jdbc.sql("INSERT INTO virtual_key_allowed_models (virtual_key_id, model_id) VALUES (:keyId, :modelId)")
                    .param("keyId", keyId)
                    .param("modelId", modelId)
                    .update();
        }

        return new CreatedKey(keyId, rawKey, displayPrefix(rawKey), request.teamId(), models, request.expiresAt());
    }

    public void revoke(long keyId){
        int updated = jdbc.sql("UPDATE virtual_keys SET is_active = FALSE WHERE id = :id")
                .param("id", keyId)
                .update();
        if(updated == 0){
            throw new GatewayException(
                    HttpStatus.NOT_FOUND,
                    "key_not_found",
                    "No key with id " + keyId
            );
        }
    }

    /** PostgreSQL first (the source of truth), then Redis. Not @Transactional: Redis can't take part. */
    public void updateLimits(long keyId, UpdateKeyRequest request){
        int updated = jdbc.sql("""
                UPDATE virtual_keys
                SET budget_limit_micros = :budget, rpm_limit = :rpm, tpm_limit = :tpm
                WHERE id = :id
                """)
                .param("budget", request.budgetLimitMicros())
                .param("rpm", request.rpmLimit())
                .param("tpm", request.tpmLimit())
                .param("id", keyId)
                .update();
        if(updated == 0){
            throw new GatewayException(
                    HttpStatus.NOT_FOUND,
                    "key_not_found",
                    "No key with id " + keyId
            );
        }
        // RPM and TPM need nothing more: every request reads them from PostgreSQL.
        // The budget limit lives in Redis after the first request, so it changes there too.
        budgetService.updateLimit(keyId, request.budgetLimitMicros());
    }

    private Set<String> allowedModels(long keyId){
        return Set.copyOf(
                jdbc.sql("""
                        SELECT m.name
                        FROM virtual_key_allowed_models a
                        JOIN models m ON m.id = a.model_id
                        WHERE a.virtual_key_id = :id
                        """)
                        .param("id", keyId)
                        .query(String.class)
                        .list()
        );
    }

    String generateKey(){
        byte[] bytes = new byte[RANDOM_BYTES];
        RANDOM.nextBytes(bytes);
        return keyPrefix + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    String displayPrefix(String rawKey){
        return rawKey.substring(0, keyPrefix.length() + DISPLAY_EXTRA_CHARS);
    }

    static String sha256Hex(String rawKey){
        try{
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawKey.getBytes(StandardCharsets.UTF_8)));
        } catch(NoSuchAlgorithmException ex){
            throw new IllegalStateException("SHA-256 is always available on the JVM", ex);
        }
    }
}
