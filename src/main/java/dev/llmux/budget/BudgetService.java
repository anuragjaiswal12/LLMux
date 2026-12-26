package dev.llmux.budget;

import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Component
public class BudgetService {

    /** Micro-USD left on the key after this request. */
    public static final String REMAINING_HEADER = "x-llmux-budget-remaining";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE =
            RedisScript.of(new ClassPathResource("scripts/reserve.lua"), List.class);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SETTLE =
            RedisScript.of(new ClassPathResource("scripts/settle.lua"), List.class);

    private static final Logger log = LoggerFactory.getLogger(BudgetService.class);

    private final StringRedisTemplate redisTemplate;
    private final Duration reservationTtl;

    public BudgetService(StringRedisTemplate redisTemplate,
                         @Value("${llmux.reservation-ttl}") Duration reservationTtl){
        this.redisTemplate = redisTemplate;
        this.reservationTtl = reservationTtl;
    }

    /** Holds the worst-case cost against the key's budget, or throws 402. */
    public Reservation reserve(VirtualKey virtualKey, long costMicros){
        String id = UUID.randomUUID().toString();

        List<?> result = redisTemplate.execute(
                RESERVE,
                List.of(budgetKey(virtualKey.id()), expiryKey(virtualKey.id())),
                String.valueOf(virtualKey.budgetLimitMicros()),
                String.valueOf(virtualKey.budgetSpentMicros()),
                id,
                String.valueOf(costMicros),
                String.valueOf(reservationTtl.toMillis())
        );

        long allowed = (Long) result.get(0);
        long remaining = (Long) result.get(1);

        if(allowed == 0){
            HttpHeaders headers = new HttpHeaders();
            headers.set(REMAINING_HEADER, String.valueOf(Math.max(0, remaining)));
            throw new GatewayException(
                    HttpStatus.PAYMENT_REQUIRED,
                    "insufficient_quota",
                    "This key's budget is used up: the request needs up to " + costMicros
                    + " micro-USD and " + Math.max(0, remaining) + " are left.",
                    headers
            );
        }
        return new Reservation(virtualKey.id(), id, costMicros, remaining);
    }

    /** Releases the hold, charges what the call really cost, corrects TPM. Returns the budget left. */
    public long settle(Reservation reservation, long actualMicros, long tokenCorrection){
        List<?> result = redisTemplate.execute(
                SETTLE,
                List.of(
                        budgetKey(reservation.keyId()),
                        expiryKey(reservation.keyId()),
                        RateLimiter.key(reservation.keyId())
                ),
                reservation.id(),
                String.valueOf(actualMicros),
                String.valueOf(tokenCorrection)
        );

        long stillHeld = (Long) result.get(0);
        long remaining = (Long) result.get(1);

        if(stillHeld == 0){
            // The call took longer than the TTL: for a while, someone else could spend this money
            log.warn(
                    "Reservation {} for key {} expired before settle; llmux.reservation-ttl may be too short",
                    reservation.id(),
                    reservation.keyId()
            );
        }
        // Negative after a late settle (the documented overspend case): never show a negative budget
        return Math.max(0, remaining);
    }

    /** The call failed: give the whole hold back and charge nothing. */
    public void release(Reservation reservation){
        settle(reservation, 0, 0);
    }

    /** Unconditional HSET: whether a reserve's HSETNX runs first or this does, the new limit wins. */
    public void updateLimit(long keyId, long limitMicros){
        redisTemplate
                .opsForHash()
                .put(budgetKey(keyId), "limit", String.valueOf(limitMicros));
    }

    static String budgetKey(long keyId) {
        return "budget:{" + keyId + "}";
    }

    static String expiryKey(long keyId) {
        return "budget:{" + keyId + "}:expiry";
    }
}
