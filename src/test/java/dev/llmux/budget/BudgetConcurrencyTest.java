package dev.llmux.budget;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class BudgetConcurrencyTest extends IntegrationTest {

    private static final int THREADS = 100;
    private static final long LIMIT = 1_000;    // micro-USD
    private static final long RESERVED = 100;   // worst case per request: the budget holds 10 at once
    private static final long ACTUAL = 60;      // real cost, never above the reservation, as in ChatService

    @Autowired
    BudgetService budgetService;
    @Autowired
    StringRedisTemplate redisTemplate;

    @RepeatedTest(10)       // the Sprint 5 demo: 10 runs in a row
    void parallelRequestsNeverOverspend() throws Exception{
        // New id each run: Redis is shared by every test
        VirtualKey virtualKey = new VirtualKey(
                System.nanoTime(),
                1,
                true,
                null,
                Set.of(),
                1_000,
                1_000_000,
                LIMIT,
                0
        );

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger settled = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try(ExecutorService pool = Executors.newFixedThreadPool(THREADS)){
            for(int i = 0; i < THREADS; i++){
                pool.submit(() -> {
                    start.await();
                    Reservation reservation;
                    try{
                        reservation = budgetService.reserve(virtualKey, RESERVED);
                    } catch (GatewayException ex){
                        rejected.incrementAndGet();             // 402
                        return null;
                    }
                    Thread.sleep(20);                     // the "provider call": holds overlap
                    budgetService.settle(reservation, ACTUAL, 0);
                    settled.incrementAndGet();
                    return null;
                });
            }
            start.countDown();
        }

        Map<Object, Object> budget = redisTemplate
                .opsForHash()
                .entries(BudgetService.budgetKey(virtualKey.id()));
        long spent = Long.parseLong((String) budget.get("spent"));

        assertThat(settled.get() + rejected.get())
                .as("every request settled or got 402")
                .isEqualTo(THREADS);
        assertThat(rejected.get())
                .as("402s")
                .isPositive();
        assertThat(spent)
                .as("spent")
                .isLessThanOrEqualTo(LIMIT)
                .isEqualTo(settled.get() * ACTUAL);         // no lost or double charge
        assertThat(budget)
                .containsEntry("reserved", "0");
        assertThat(budget.keySet())
                .as("open holds")
                .noneMatch(field -> field.toString().startsWith("r:"));
        assertThat(
                redisTemplate
                        .opsForZSet()
                        .size(BudgetService.expiryKey(virtualKey.id()))
        )
                .as("expiry entries")
                .isZero();
    }
}
