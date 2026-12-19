package dev.llmux.budget;

import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Component
public class BudgetService {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE =
            RedisScript.of(new ClassPathResource("scripts/reserve.lua"), List.class);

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
            throw new GatewayException(
                    HttpStatus.PAYMENT_REQUIRED,
                    "insufficient_quota",
                    "This key's budget is used up: the request needs up to " + costMicros
                    + " micro-USD and " + Math.max(0, remaining) + " are left."
            );
        }
        return new Reservation(virtualKey.id(), id, costMicros);
    }

    static String budgetKey(long keyId) {
        return "budget:{" + keyId + "}";
    }

    static String expiryKey(long keyId) {
        return "budget:{" + keyId + "}:expiry";
    }
}
