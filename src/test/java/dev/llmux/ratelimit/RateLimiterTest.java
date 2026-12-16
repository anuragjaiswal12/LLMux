package dev.llmux.ratelimit;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RateLimiterTest extends IntegrationTest {

    @Autowired
    RateLimiter rateLimiter;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void rejectsTheRequestOverTheRpmLimit(){
        VirtualKey virtualKey = key(2, 100_000);

        rateLimiter.check(virtualKey, 10);
        rateLimiter.check(virtualKey, 10);

        assertThatThrownBy(() -> rateLimiter.check(virtualKey, 10))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("requests per minute");
    }

    @Test
    void rejectsTheRequestOverTheTpmLimit(){
        VirtualKey virtualKey = key(100, 1_000);

        rateLimiter.check(virtualKey, 600);

        assertThatThrownBy(() -> rateLimiter.check(virtualKey, 600))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("tokens per minute");

        // The rejected request wasn't counted, so a smaller one still fits: 600 + 300 ≤ 1000
        rateLimiter.check(virtualKey, 300);
    }

    @Test
    void countersExpireWithTheWindow(){
        VirtualKey virtualKey = key(100, 100_000);

        rateLimiter.check(virtualKey, 10);

        assertThat(redisTemplate.getExpire("rl:{" + virtualKey.id() + "}")).isBetween(1L, 60L);
    }

    // Unique id per test: Redis is shared by every test in the run
    private static VirtualKey key(int rpm, int tpm){
        return new VirtualKey(
                System.nanoTime(),
                1,
                true,
                null,
                Set.of(),
                rpm,
                tpm
        );
    }
}
