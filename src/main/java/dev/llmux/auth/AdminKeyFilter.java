package dev.llmux.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class AdminKeyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminKeyFilter.class);

    private final byte[] adminKey;
    private final JsonMapper jsonMapper;

    public AdminKeyFilter(@Value("${llmux.admin-key:}") String adminKey, JsonMapper jsonMapper){
        this.adminKey = adminKey.getBytes(StandardCharsets.UTF_8);
        this.jsonMapper = jsonMapper;
        if(adminKey.isBlank()){
            log.warn("llmux.admin-key is not set; every /api request will be rejected.");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request){
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        String token = AuthSupport.bearerToken(request);
        boolean isValid = this.adminKey.length > 0
                && token != null
                && MessageDigest.isEqual(this.adminKey, token.getBytes(StandardCharsets.UTF_8));
        if(!isValid){
            AuthSupport.reject(
                    response,
                    jsonMapper,
                    HttpStatus.UNAUTHORIZED,
                    "invalid_admin_key",
                    "Missing or invalid admin key");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
