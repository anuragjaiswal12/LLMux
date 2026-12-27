package dev.llmux.provider;

import dev.llmux.provider.ProviderException.Kind;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Runs provider calls with a retry inside one circuit breaker per provider.
 * The breakers live here, not in the adapters: ModelRegistry rebuilds those every 30 s,
 * which would wipe the failure counts.
 */
@Component
public class ProviderGuard {

    private static final Logger log = LoggerFactory.getLogger(ProviderGuard.class);

    private final int maxAttempts;
    private final Duration backOff;
    private final CircuitBreakerRegistry breakerRegistry;

    public ProviderGuard(
            @Value("${llmux.retry.max-attempts}") int maxAttempts,
            @Value("${llmux.retry.backoff}") Duration backoff,
            @Value("${llmux.circuit-breaker.window}") Duration window,
            @Value("${llmux.circuit-breaker.min-calls}") int minCalls,
            @Value("${llmux.circuit-breaker.failure-rate}") float failureRate,
            @Value("${llmux.circuit-breaker.open-for}") Duration openFor
    ){
        this.maxAttempts = maxAttempts;
        this.backOff = backoff;

        CircuitBreakerConfig breakerConfig = CircuitBreakerConfig
                .custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.TIME_BASED)
                .slidingWindowSize((int) window.toSeconds())
                .minimumNumberOfCalls(minCalls)
                .failureRateThreshold(failureRate)
                .waitDurationInOpenState(openFor)
                .permittedNumberOfCallsInHalfOpenState(1)       // one trial call decides
                // Ignored = neither a success nor a failure
                .ignoreException(ex -> !isProviderFailure(ex))
                // Long answers are normal for an LLM, so never open for slowness alone
                .slowCallDurationThreshold(Duration.ofMinutes(10))
                .build();

        this.breakerRegistry = CircuitBreakerRegistry.of(breakerConfig);

        // Log every state change of every breaker, as each one is created
        breakerRegistry
                .getEventPublisher()
                .onEntryAdded(added ->
                        added
                                .getAddedEntry()
                                .getEventPublisher()
                                .onStateTransition(event ->
                                        log.warn("Circuit breaker {}: {}", event.getCircuitBreakerName(), event.getStateTransition())
                                )
                );
    }

    /** Runs the call. No retry starts after lastStart, so the budget hold can't expire mid-call. */
    public <T> T call(String providerCode, Instant lastStart, Supplier<T> call){
        CircuitBreaker circuitBreaker = breakerRegistry.circuitBreaker(providerCode);       // created on first use

        // One per call because lastStart differs. A Retry only holds settings, so it's cheap.
        Retry retry = Retry.of(
                providerCode,
                RetryConfig
                        .custom()
                        .maxAttempts(maxAttempts)
                        .waitDuration(backOff)
                        .retryOnException(ex -> isRetryable(ex) && Instant.now().isBefore(lastStart))
                        .build()
        );
        retry
                .getEventPublisher()
                .onRetry(event ->
                        log.info("Retrying {} after: {}", providerCode, event.getLastThrowable().getMessage())
                );

        try{
            return circuitBreaker.executeSupplier(() -> retry.executeSupplier(call));
        } catch(CallNotPermittedException ex){
            throw new ProviderException(Kind.CIRCUIT_OPEN, "Circuit breaker is open", ex);
        }
    }

    private static boolean isRetryable(Throwable ex){
        return ex instanceof ProviderException failure && failure.kind() == Kind.RETRY;
    }

    /** Only these mean the provider itself is unhealthy. */
    private static boolean isProviderFailure(Throwable ex){
        return ex instanceof ProviderException failure
                && (failure.kind() == Kind.RETRY
                || failure.kind() == Kind.TIMEOUT
                || failure.kind() == Kind.BROKEN_STREAM);
    }
}
