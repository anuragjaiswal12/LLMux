package dev.llmux.key;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

@Service
public class VirtualKeyService {

    private static final int RANDOM_BYTES = 32;
    private static final int DISPLAY_EXTRA_CHARS = 4;

    private final JdbcClient jdbc;
    private final String keyPrefix;

    private static final SecureRandom RANDOM = new SecureRandom();

    private record KeyRow(long id, long teamId, boolean active, OffsetDateTime expiresAt){}

    public VirtualKeyService(JdbcClient jdbc, @Value("${llmux.key-prefix}") String keyPrefix){
        if(!keyPrefix.matches("[A-Za-z0-9_]{1,12}")){
            throw new IllegalStateException("llmux.key-prefix must be 1-12 characters of A-Z, a-z, 0-9 or _, got '" + keyPrefix + "'");
        }
        if(keyPrefix.startsWith("sk-") || keyPrefix.startsWith("pk-")){
            throw new IllegalStateException("llmux.key-prefix must not start with sk- or pk-");
        }
        this.jdbc = jdbc;
        this.keyPrefix = "sk-" + keyPrefix + "-";
    }

    public Optional<VirtualKey> findByRawKey(String rawKey){
        // No prefix check: keys issued under an older prefix must keep working.
        // The hash is the lookup, so the prefix is never compared here.
        return jdbc.sql("""
                SELECT id, team_id, is_active AS active, expires_at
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
                        allowedModels(keyRow.id())
                ));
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
        return rawKey.substring(0, DISPLAY_EXTRA_CHARS);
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
