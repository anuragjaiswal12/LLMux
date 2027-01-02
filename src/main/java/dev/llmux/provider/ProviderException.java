package dev.llmux.provider;

/** A failed provider call. Every adapter translates its own errors into this. */
public class ProviderException extends RuntimeException{

    /** What the router should do about the failure. */
    public enum Kind{
        RETRY,          // no connection, 5xx: may work if tried again
        TIMEOUT,        // too slow: another wait here costs too much, try another provider
        NEXT_ROUTE,     // 429, bad provider key, unknown model there: try another provider
        BAD_REQUEST,    // the client's request is wrong: every provider would reject it
        CIRCUIT_OPEN,    // not called at all: its breaker is open
        BROKEN_STREAM   // failed after the first chunk: too late to retry or switch provider
    }

    private final Kind kind;

    public ProviderException(Kind kind, String message, Throwable cause){
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }

    /** The error type the client sees, also stored as the request's status. */
    public String errorType(){
        return switch(kind){
            case BAD_REQUEST -> "invalid_request_error";
            case CIRCUIT_OPEN -> "provider_unavailable";
            default -> "provider_error";
        };
    }
}
