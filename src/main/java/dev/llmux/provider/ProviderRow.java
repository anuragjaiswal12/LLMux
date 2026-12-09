package dev.llmux.provider;

public record ProviderRow(Long id, String code, String configJson, String encryptedSecret) {
}
