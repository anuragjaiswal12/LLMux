package dev.llmux.provider;

import dev.llmux.provider.ProviderException.Kind;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

public class ProviderGuardTest {

    // Opens after 5 calls, stays open for 200 ms
    private final ProviderGuard guard = new ProviderGuard(
            2, Duration.ofMillis(1), Duration.ofSeconds(10), 5, 50, Duration.ofMillis(200)
    );
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void aBlipIsRetriedOnce(){
        String result = guard.call("p", later(), () -> {
            if(calls.incrementAndGet() == 1){
                throw new ProviderException(Kind.RETRY, "blip", null);
            }
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
    }

    @Test
    void aTimeoutIsNotRetried(){
        assertThat(kindOf("p", later(), failing(Kind.TIMEOUT))).isEqualTo(Kind.TIMEOUT);
        assertThat(calls).hasValue(1);
    }

    @Test
    void nothingIsRetriedAfterTheWindow(){
        assertThat(kindOf("p", Instant.now().minusSeconds(1), failing(Kind.RETRY))).isEqualTo(Kind.RETRY);
        assertThat(calls).hasValue(1);
    }

    @Test
    void theBreakerOpensAndStopsCalling(){
        failFiveTimes("p");
        int callsBefore = calls.get();

        assertThat(kindOf("p", later(), failing(Kind.RETRY))).isEqualTo(Kind.CIRCUIT_OPEN);
        assertThat(calls).hasValue(callsBefore);        // the provider wasn't touched
    }

    @Test
    void eachProviderHasItsOwnBreaker(){
        failFiveTimes("broken");
        assertThat(guard.call("healthy", later(), () -> "ok")).isEqualTo("ok");
    }

    @Test
    void clientMistakesNeverOpenIt(){
        for(int i = 0; i < 10; i++){
            kindOf("p", later(), failing(Kind.BAD_REQUEST));
        }
        assertThat(guard.call("p", later(), () -> "ok")).isEqualTo("ok");
    }

    @Test
    void aSuccessfulTrialClosesIt() throws InterruptedException{
        failFiveTimes("p");
        Thread.sleep(300);      // past open-for: the next call is the trial

        assertThat(guard.call("p", later(), () -> "trial")).isEqualTo("trial");
        assertThat(guard.call("p", later(), () -> "closed again")).isEqualTo("closed again");
    }

    @Test
    void aFailedTrialOpensItAgain() throws InterruptedException{
        failFiveTimes("p");
        Thread.sleep(300);

        assertThat(kindOf("p", later(), failing(Kind.TIMEOUT))).isEqualTo(Kind.TIMEOUT);        // the trial
        assertThat(kindOf("p", later(), failing(Kind.TIMEOUT))).isEqualTo(Kind.CIRCUIT_OPEN);
    }

    private void failFiveTimes(String provider){
        for(int i = 0; i < 5; i++){
            kindOf(provider, later(), failing(Kind.RETRY));
        }
    }

    private Supplier<String> failing(Kind kind){
        return () -> {
            calls.incrementAndGet();
            throw new ProviderException(kind, "failed", null);
        };
    }

    private Kind kindOf(String provider, Instant lastStart, Supplier<String> call){
        Throwable thrown = catchThrowable(() -> guard.call(provider, lastStart, call));
        assertThat(thrown).isInstanceOf(ProviderException.class);
        return ((ProviderException) thrown).kind();
    }

    private static Instant later(){
        return Instant.now().plusSeconds(60);
    }
}