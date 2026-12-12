package dev.llmux.key;

import java.time.OffsetDateTime;
import java.util.List;

/** The only response that ever contains a raw key. */
public record CreatedKey(
        long id,
        String key,
        String keyPrefix,
        long teamId,
        List<String> allowedModels,
        OffsetDateTime expiresAt
) {
}
