package dev.llmux.ratelimit;

import dev.llmux.IntegrationTest;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

public class RateLimiterConcurrencyTest extends IntegrationTest {

    private static final int THREADS = 50;
    private static final int RPM_LIMIT = 10;

    @Autowired
    RateLimiter rateLimiter;

    @Test
//    @Disabled("Fails on purpose: shows the check-then-act race in the naive RateLimiter. Enabled in Step 6.")
    void parallelRequestsNeverExceedTheRpmLimit() throws Exception{
        // TPM high enough that only RPM can reject
        VirtualKey virtualKey = new VirtualKey(
                System.nanoTime(),
                1,
                true,
                null,
                Set.of(),
                RPM_LIMIT,
                1_000_000,
                1_000_000,  // budgetLimitMicros
                0                           // budgetSpentMicros
        );


        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try(ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < THREADS; i++) {
                pool.submit(() -> {
                    start.await();                      // every thread waits here...
                    try{
                        rateLimiter.check(virtualKey, 10);
                        allowed.incrementAndGet();
                    } catch (GatewayException ex){
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();                          // ...then all start at once
        }                                               // close() waits for every task to finish

        assertThat(allowed.get() + rejected.get())
                .as("every request finished with allowed or 429")
                .isEqualTo(THREADS);
        assertThat(allowed.get())
                .as("allowed requests")
                .isEqualTo(RPM_LIMIT);
    }
}
