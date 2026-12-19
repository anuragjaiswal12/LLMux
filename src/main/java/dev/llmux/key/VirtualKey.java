package dev.llmux.key;

import java.time.OffsetDateTime;
import java.util.Set;

public record VirtualKey(
        long id,
        long teamId,
        boolean active,
        OffsetDateTime expiresAt,
        Set<String> allowedModels,
        int rpmLimit,
        int tpmLimit,
        long budgetLimitMicros,
        long budgetSpentMicros
) {
    public boolean isExpired() {
        return expiresAt != null && !expiresAt.isAfter(OffsetDateTime.now());
    }

    public boolean allows(String model){
        return allowedModels.isEmpty() || allowedModels.contains(model);
    }
}
