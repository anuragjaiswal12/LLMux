package dev.llmux.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

public class StreamStopperTest {

    private final ExecutorService executorService = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void shutDown(){
        executorService.shutdownNow();
    }

    @Test
    void stopCancelsAStreamThatIsStillReading(){
        StreamStopper streamStopper = new StreamStopper();
        Future<?> task = executorService.submit(() -> {
            Thread.sleep(10_000);           // stands in for a blocked upstream read
            return null;
        });
        streamStopper.attach(task);
        streamStopper.stop();

        assertThat(task.isCancelled()).isTrue();
    }

    @Test
    void stopIsIgnoredOnceBillingHasStarted() throws Exception{
        StreamStopper streamStopper = new StreamStopper();
        CountDownLatch billingStarted = new CountDownLatch(1);
        CountDownLatch finishBilling = new CountDownLatch(1);
        Future<?> task = executorService.submit(() -> {
            streamStopper.startBilling();
            billingStarted.countDown();
            finishBilling.await();      // stands in for the Redis settle; an interrupt would throw here
            return null;
        });
        streamStopper.attach(task);
        billingStarted.await();

        streamStopper.stop();
        finishBilling.countDown();

        assertThat(task.isCancelled()).isFalse();
        task.get(1, TimeUnit.SECONDS);      // finished normally, never interrupted
    }

    @Test
    void startBillingClearsAnEarlierInterrupt(){
        StreamStopper stopper = new StreamStopper();
        Thread.currentThread().interrupt();

        stopper.startBilling();

        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void timeOutStopsTheStreamAndRemembersWhy(){
        StreamStopper stopper = new StreamStopper();
        Future<?> task = executorService.submit(() -> {
            Thread.sleep(10_000);
            return null;
        });
        stopper.attach(task);

        stopper.timeOut();

        assertThat(task.isCancelled()).isTrue();
        assertThat(stopper.wasTimedOut()).isTrue();
    }
}
