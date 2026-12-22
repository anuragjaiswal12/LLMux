package dev.llmux.budget;

/** An open hold on a key's budget. Settle needs all three values. */
public record Reservation(
        long keyId,
        String id,
        long amountMicros,
        long remainingMicros    // budget left with this hold in place: all a stream can send as a header
) {
}
