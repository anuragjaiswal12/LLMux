package dev.llmux.provider;

public record ProviderRow(long id, String code, String configJson, String encryptedSecret) {
}
