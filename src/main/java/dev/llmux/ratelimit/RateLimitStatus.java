package dev.llmux.ratelimit;

import org.springframework.http.HttpHeaders;

/** A key's rate-limit state after a check, for the response headers. */
public record RateLimitStatus(
        int limitRequests,
        int limitTokens,
        long remainingRequests,
        long remainingTokens,
        long resetSeconds
) {
    /** OpenAI's header names, so clients that already read them work unchanged. */
    public HttpHeaders toHeaders(){
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-ratelimit-limit-requests", String.valueOf(limitRequests));
        headers.set("x-ratelimit-limit-tokens", String.valueOf(limitTokens));
        headers.set("x-ratelimit-remaining-requests", String.valueOf(remainingRequests));
        headers.set("x-ratelimit-remaining-tokens", String.valueOf(remainingTokens));
        return headers;
    }
}
