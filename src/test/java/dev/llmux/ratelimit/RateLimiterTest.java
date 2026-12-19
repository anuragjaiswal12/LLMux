package dev.llmux.ratelimit;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;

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

    @Test
    void reportsWhatIsLeft(){
        VirtualKey virtualKey = key(10, 1_000);
        RateLimitStatus status = rateLimiter.check(virtualKey, 100);

        assertThat(status.remainingRequests()).isEqualTo(9);
        assertThat(status.remainingTokens()).isEqualTo(900);
        assertThat(status.resetSeconds()).isBetween(1L, 60L);
    }

    @Test
    void rejectionCarriesRetryAfter(){
        VirtualKey virtualKey = key(1, 100_000);
        rateLimiter.check(virtualKey, 10);

        assertThatThrownBy(() -> rateLimiter.check(virtualKey, 2_000))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(Long.parseLong(ex.headers().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 60L);
                    assertThat(ex.headers().getFirst("x-ratelimit-remaining-requests")).isEqualTo("0");
                });
    }

    @Test
    void requestLargerThanTheWholeLimitIsRejectedWithoutRetryAfter(){
        VirtualKey virtualKey = key(10, 1_000);

        assertThatThrownBy(() -> rateLimiter.check(virtualKey, 2_000))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(ex.type()).isEqualTo("request_too_large");
                    assertThat(ex.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
                });
        assertThat(redisTemplate.hasKey("rl:{" + virtualKey.id() + "}")).isFalse();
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
                tpm,
                1_000_000,   // budgetLimitMicros
                0                           // budgetSpentMicros
        );
    }
}
