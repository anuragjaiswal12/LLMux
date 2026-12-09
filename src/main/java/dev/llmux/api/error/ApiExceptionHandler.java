package dev.llmux.api.error;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<ErrorResponse> handle(GatewayException ex){
        return ResponseEntity
                .status(ex.status())
                .body(ErrorResponse.of(ex.type(), ex.getMessage()));
    }
}
