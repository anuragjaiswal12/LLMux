package dev.llmux.ratelimit;

import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class RateLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    // Loaded once; Spring sends it to Redis with EVALSHA, and only sends the full script if Redis doesn't have it yet
    private static final RedisScript<Long> SCRIPT = RedisScript.of(new ClassPathResource("scripts/rate_limit.lua"), Long.class);

    private final StringRedisTemplate redisTemplate;

    public RateLimiter(StringRedisTemplate redisTemplate){
        this.redisTemplate = redisTemplate;
    }

    /** Checks and counts the request in one atomic step. Throws 429 if the key is over either limit. */
    public void check(VirtualKey virtualKey, long estimatedTokens){
        // StringRedisTemplate sends every argument as a string, so convert them here
        long result = redisTemplate.execute(
                SCRIPT,
                List.of("rl:{" + virtualKey.id() + "}"),
                String.valueOf(virtualKey.rpmLimit()),
                String.valueOf(virtualKey.tpmLimit()),
                String.valueOf(estimatedTokens),
                String.valueOf(WINDOW.toSeconds())
        );

        if(result == 1){
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    "Rate limit reached: " + virtualKey.rpmLimit() + " requests per minute"
            );
        }

        if(result == 2){
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    "Rate Limit reached: " + virtualKey.tpmLimit() + " tokens per minute"
            );
        }
    }
}
