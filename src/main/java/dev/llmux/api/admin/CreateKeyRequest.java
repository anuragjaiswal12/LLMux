package dev.llmux.api.admin;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.time.OffsetDateTime;
import java.util.List;

//Wrappers + @NotNull: a missing field must fail validation, not silently become 0
public record CreateKeyRequest(
        @NotNull Long teamId,
        String ownerId,
        @NotNull @PositiveOrZero Long budgetLimitMicros,
        @NotNull @Positive Integer rpmLimit,
        @NotNull @Positive Integer tpmLimit,
        OffsetDateTime expiresAt,           // optional, e.g. "2027-01-21T00:00:00Z"
        List<String> allowedModels          // optional; empty or missing = every model
) {
}
