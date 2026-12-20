package dev.llmux.ratelimit;

import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class RateLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    // The script returns a list of numbers, so the result type is List. Redis integers arrive as Long.
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT = RedisScript.of(new ClassPathResource("scripts/rate_limit.lua"), List.class);

    private final StringRedisTemplate redisTemplate;

    public RateLimiter(StringRedisTemplate redisTemplate){
        this.redisTemplate = redisTemplate;
    }

    /** Checks and counts the request in one atomic step. Returns what's left, or throws 429. */
    public RateLimitStatus check(VirtualKey virtualKey, long estimatedTokens){
        // Bigger than a whole minute's allowance: it can never pass, so don't invite a retry.
        // Checked before Redis, so nothing is counted.
        if(estimatedTokens > virtualKey.tpmLimit()){
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "request_too_large",
                    "This request needs about " + estimatedTokens
                    + " tokens, but this key allows " + virtualKey.tpmLimit()
                    + " tokens per minute. Lower max_tokens or shorten the prompt."
            );
        }

        List<?> result = redisTemplate.execute(
                SCRIPT,
                List.of(key(virtualKey.id())),
                String.valueOf(virtualKey.rpmLimit()),
                String.valueOf(virtualKey.tpmLimit()),
                String.valueOf(estimatedTokens),
                String.valueOf(WINDOW.toSeconds())
        );

        long outcome = (Long) result.get(0);
        long requests = (Long) result.get(1);
        long tokens = (Long) result.get(2);
        long ttl = (Long) result.get(3);

        RateLimitStatus status = new RateLimitStatus(
                virtualKey.rpmLimit(),
                virtualKey.tpmLimit(),
                Math.max(0, virtualKey.rpmLimit() - requests),
                Math.max(0, virtualKey.tpmLimit() - tokens),
                ttl
        );

        if(outcome == 1){
            throw rateLimit(virtualKey.rpmLimit() + " requests per minute", status);
        }

        if(outcome == 2){
            throw rateLimit(virtualKey.tpmLimit() + " tokens per minute", status);
        }

        return status;
    }

    private static GatewayException rateLimit(String limit, RateLimitStatus status){
        HttpHeaders headers = status.toHeaders();
        // Never tell a client to retry in 0 seconds
        headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, status.resetSeconds())));
        return new GatewayException(
                HttpStatus.TOO_MANY_REQUESTS,
                "rate_limit_exceeded",
                "Rate limit reached: " + limit,
                headers
        );
    }

    public static String key(long keyId){
        return "rl:{" + keyId + "}";
    }
}
