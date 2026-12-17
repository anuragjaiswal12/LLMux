package dev.llmux.api.error;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

public class GatewayException extends RuntimeException {

    private final HttpStatus status;
    private final String type;
    private final HttpHeaders headers;

    public GatewayException(HttpStatus status, String type, String message) {
        this(status, type, message, new HttpHeaders());
    }

    public GatewayException(HttpStatus status, String type, String message, HttpHeaders headers){
        super(message);
        this.status = status;
        this.type = type;
        this.headers = headers;
    }

    public HttpStatus status(){
        return this.status;
    }

    public String type(){
        return this.type;
    }

    public HttpHeaders headers(){
        return headers;
    }
}
