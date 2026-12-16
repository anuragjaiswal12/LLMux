package dev.llmux.ratelimit;

import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class RateLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final StringRedisTemplate redisTemplate;

    public RateLimiter(StringRedisTemplate redisTemplate){
        this.redisTemplate =  redisTemplate;
    }

    /**
     * NAIVE ON PURPOSE (Sprint 3, Step 4): read, compare, then write, as separate Redis calls.
     * Parallel requests can all read the same old counters and all pass.
     * Step 6 replaces this with one Lua script that Redis runs atomically.
     */
    public void check(VirtualKey virtualKey, long estimatedToken){
        String redisKey = "rl:{" + virtualKey.id() + "}";

        // 1. READ
        List<Object> counters = redisTemplate.opsForHash().multiGet(redisKey, List.of("requests", "tokens"));
        long requests = toLong(counters.get(0));
        long tokens = toLong(counters.get(1));

        // 2. COMPARE
        if(requests + 1 > virtualKey.rpmLimit()){
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    "Rate limit reached: " + virtualKey.rpmLimit() + " requests per minute"
            );
        }

        if(tokens + estimatedToken > virtualKey.tpmLimit()){
            throw new GatewayException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limit_exceeded",
                    "Rate limit reached: " + virtualKey.tpmLimit() + " tokens per minute"
            );
        }

        // 3. WRITE
        redisTemplate.opsForHash().increment(redisKey, "requests", 1);
        redisTemplate.opsForHash().increment(redisKey, "tokens", estimatedToken);

        if(requests == 0){
            redisTemplate.expire(redisKey, WINDOW);
        }
    }

    // Missing field = no requests yet this window
    private static long toLong(Object value){
        return value == null ? 0 : Long.parseLong((String) value);
    }
}
