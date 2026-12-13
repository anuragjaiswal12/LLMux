package dev.llmux.auth;

import dev.llmux.api.error.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

final class AuthSupport {
    private AuthSupport(){}

    /** The token after "Bearer ", or null if the header is missing or malformed. */
    static  String bearerToken(HttpServletRequest request){
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);

        if(header == null || !header.startsWith("Bearer ")){
            return null;
        }
        String token = header.substring("Bearer ".length()).trim();
        return token.isEmpty() ? null : token;
    }

    /** Filters run before Spring MVC, so @RestControllerAdvice never sees their errors: write the JSON here. */
    static void reject(HttpServletResponse response,
                       JsonMapper jsonMapper,
                       HttpStatus status,
                       String type,
                       String message) throws IOException{
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        jsonMapper.writeValue(response.getOutputStream(), ErrorResponse.of(type, message));
    }
}
