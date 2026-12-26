package dev.llmux.provider;

/** A failed provider call. Every adapter translates its own errors into this. */
public class ProviderException extends RuntimeException{

    /** What the router should do about the failure. */
    public enum Kind{
        RETRY,          // timeout, no connection, 5xx: may work if tried again
        NEXT_ROUTE,     // 429, bad provider key, unknown model there: try another provider
        BAD_REQUEST     // the client's request is wrong: every provider would reject it
    }

    private final Kind kind;

    public ProviderException(Kind kind, String message, Throwable cause){
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
