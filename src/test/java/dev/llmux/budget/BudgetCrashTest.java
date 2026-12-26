package dev.llmux.budget;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// A short TTL through the real property, so the test also proves the config reaches the bean
@TestPropertySource(properties = {"llmux.reservation-ttl=2s", "llmux.stream-timeout=1s"})
public class BudgetCrashTest extends IntegrationTest {

    @Autowired
    BudgetService budgetService;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void aCrashedCallsHoldIsReleasedAfterTheTtl() throws InterruptedException{
        VirtualKey virtualKey = new VirtualKey(
                System.nanoTime(),
                1,
                true,
                null,
                Set.of(),
                1_000,
                1_000_000,
                1_000,
                0
        );

        // The gateway reserves, then dies before it can settle
        Reservation lost = budgetService.reserve(virtualKey, 800);

        // Before the TTL the hold is real: 800 + 800 > 1000
        assertThatThrownBy(() -> budgetService.reserve(virtualKey, 800))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        ex -> assertThat(ex.status()).isEqualTo(HttpStatus.PAYMENT_REQUIRED)
                );

        Thread.sleep(2_500);    // past the 2 s TTL

        // The next reserve releases the dead hold first, so this one fits
        Reservation next = budgetService.reserve(virtualKey, 800);

        Map<Object, Object> budget = redisTemplate
                .opsForHash()
                .entries(BudgetService.budgetKey(virtualKey.id()));

        assertThat(budget)
                .containsEntry("reserved", "800")       // only the new hold
                .containsEntry("spent", "0")            // the crashed call charged nothing
                .doesNotContainKey("r:" + lost.id())
                .containsKey("r:" + next.id());

        assertThat(
                redisTemplate
                        .opsForZSet()
                        .score(BudgetService.expiryKey(virtualKey.id()), lost.id())
        )
                .isNull();
    }
}
