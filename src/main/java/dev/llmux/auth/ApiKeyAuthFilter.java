package dev.llmux.auth;

import dev.llmux.key.VirtualKey;
import dev.llmux.key.VirtualKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

@Component
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String KEY_ATTRIBUTE = "llmux.virtualKey";

    private final VirtualKeyService virtualKeyService;
    private final JsonMapper jsonMapper;

    public ApiKeyAuthFilter(VirtualKeyService virtualKeyService, JsonMapper jsonMapper){
        this.virtualKeyService = virtualKeyService;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String rawKey = AuthSupport.bearerToken(request);
        if (rawKey == null) {
            reject(response, "Missing API key. Send it as 'Authorization: Bearer sk-llmux-...'");
            return;
        }
        VirtualKey key = virtualKeyService.findByRawKey(rawKey).orElse(null);
        if (key == null) {
            reject(response, "Invalid API key");
            return;
        }
        if (!key.active()) {
            reject(response, "This API key has been revoked");
            return;
        }
        if (key.isExpired()) {
            reject(response, "This API key has expired");
            return;
        }

        request.setAttribute(KEY_ATTRIBUTE, key);
        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, String message) throws IOException{
        AuthSupport.reject(response, jsonMapper, HttpStatus.UNAUTHORIZED, "invalid_api_key", message);
    }
}
