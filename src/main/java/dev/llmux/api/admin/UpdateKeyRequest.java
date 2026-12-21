package dev.llmux.api.admin;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

// PUT replaces all three values, so all three are required
public record UpdateKeyRequest(
        @NotNull @PositiveOrZero Long budgetLimitMicros,
        @NotNull @Positive Integer rpmLimit,
        @NotNull @Positive Integer tpmLimit
) {
}
