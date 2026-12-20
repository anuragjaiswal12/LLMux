package dev.llmux.budget;

/** An open hold on a key's budget. Settle needs all three values. */
public record Reservation(
        long keyId,
        String id,
        long amountMicros
) {
}
