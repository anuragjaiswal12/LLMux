package dev.llmux.api.error;

import dev.llmux.provider.ProviderException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(GatewayException.class)
    public ResponseEntity<ErrorResponse> handle(GatewayException ex){
        return ResponseEntity
                .status(ex.status())
                .headers(ex.headers())
                .body(ErrorResponse.of(ex.type(), ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleInvalid(MethodArgumentNotValidException ex){
        String message = ex
                .getBindingResult()
                .getFieldErrors()
                .stream()
                .map(e -> e.getField() + " " + e.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(ErrorResponse.of("invalid_request_error", message));
    }

    @ExceptionHandler(ProviderException.class)
    public ResponseEntity<ErrorResponse> handleProvider(ProviderException ex){
        if(ex.kind() == ProviderException.Kind.BAD_REQUEST){
            // The client has to fix this one, so it needs the provider's reason
            return ResponseEntity.badRequest().body(ErrorResponse.of("invalid_request_error", ex.getMessage()));
        }
        if(ex.kind() == ProviderException.Kind.CIRCUIT_OPEN){
            // Nothing was called: every provider for this model is known to be down
            return ResponseEntity
                    .status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ErrorResponse.of("provider_unavailable", "No provider is available right now. Please try again shortly."));
        }
        // Details (internal URLs, a provider's 401 text) go to the log only
        log.warn("Provider call failed: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.BAD_GATEWAY)
                .body(ErrorResponse.of("provider_error", "The provider failed to answer. Please try again."));
    }
}
