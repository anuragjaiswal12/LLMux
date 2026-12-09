package dev.llmux.api.error;

import org.springframework.http.HttpStatus;

public class GatewayException extends RuntimeException {

    private final HttpStatus status;
    private final String type;

    public GatewayException(HttpStatus status, String type, String message) {
        super(message);
        this.status = status;
        this.type = type;
    }

    public HttpStatus status(){
        return this.status;
    }

    public String type(){
        return this.type;
    }
}
