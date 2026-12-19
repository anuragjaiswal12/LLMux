package dev.llmux.budget;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class BudgetServiceTest extends IntegrationTest {

    @Autowired
    BudgetService budgetService;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void reservesAndRecordsTheHold(){
        VirtualKey virtualKey = key(1_000, 0);

        Reservation reservation = budgetService.reserve(virtualKey, 300);

        Map<Object, Object> budget = redisTemplate
                .opsForHash()
                .entries(BudgetService.budgetKey(virtualKey.id()));
        assertThat(budget)
                .containsEntry("limit", "1000")
                .containsEntry("spent", "0")
                .containsEntry("reserved", "300")
                .containsEntry("r:" + reservation.id(), "300");
        assertThat(
                redisTemplate
                        .opsForZSet()
                        .score(BudgetService.expiryKey(virtualKey.id()), reservation.id())
        ).isNotNull();
    }

    @Test
    void rejectsWhatDoesNotFitWith402() {
        VirtualKey virtualKey = key(1_000, 0);
        budgetService.reserve(virtualKey, 600);

        assertThatThrownBy(() -> budgetService.reserve(virtualKey, 600))
                .isInstanceOfSatisfying(GatewayException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(HttpStatus.PAYMENT_REQUIRED);
                    assertThat(ex.type()).isEqualTo("insufficient_quota");
                });

        // The rejected request reserved nothing, so a smaller one still fits: 600 + 400 ≤ 1000
        budgetService.reserve(virtualKey, 400);
    }

    @Test
    void databaseSpendIsLoadedOnlyOnce() {
        long id = System.nanoTime();
        budgetService.reserve(key(id, 1_000, 900), 50);   // first load: spent = 900

        // The database still says 0 (nothing writes it until Sprint 8). Redis must keep 900.
        assertThatThrownBy(() -> budgetService.reserve(key(id, 1_000, 0), 100))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void expiredReservationsAreReleased() throws InterruptedException {
        BudgetService shortTtl = new BudgetService(redisTemplate, Duration.ofMillis(50));
        VirtualKey virtualKey = key(1_000, 0);

        shortTtl.reserve(virtualKey, 600);   // never settled, like a crashed gateway
        Thread.sleep(100);
        shortTtl.reserve(virtualKey, 600);   // fits only if the first hold was released

        assertThat(redisTemplate.opsForHash().get(BudgetService.budgetKey(virtualKey.id()), "reserved"))
                .isEqualTo("600");
    }

    private static VirtualKey key(long limit, long spent) {
        return key(System.nanoTime(), limit, spent);
    }

    // Unique id per test: Redis is shared by every test in the run
    private static VirtualKey key(long id, long limit, long spent) {
        return new VirtualKey(
                id,
                1,
                true,
                null,
                Set.of(),
                100,
                100_000,
                limit,
                spent
        );
    }
}
