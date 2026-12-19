package dev.llmux.api;

import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.error.GatewayException;
import dev.llmux.chat.ChatService;
import dev.llmux.key.VirtualKey;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.provider.LlmProvider;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Route;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.Mockito.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import({ChatService.class, TokenEstimator.class})      // the real service, so the allowlist check is tested too, real estimator: plain logic
@WebMvcTest(ChatController.class)
public class ChatAuthTest {

    private static final String RAW_KEY = "sk-llmux-test";
    private static final String BODY = """
            {"model": "llama3.2:1b", "messages": [{"role": "user", "content": "hi"}]}
            """;

    @Autowired
    MockMvc mvc;

    @MockitoBean
    VirtualKeyService virtualKeyService;

    @MockitoBean
    RateLimiter rateLimiter;    // needs Redis, so mock it; the mock's check() does nothing

    @MockitoBean
    ModelRegistry modelRegistry;

    @Test
    void missingKeyIs401() throws Exception{
        mvc.perform(
                post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
        )
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.type").value("invalid_api_key"));
        verifyNoInteractions(virtualKeyService);
    }

    @Test
    void unknownKeyIs401() throws Exception{
        when(
                virtualKeyService.findByRawKey(RAW_KEY)
        )
                .thenReturn(Optional.empty());
        callWithKey()
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.message").value("Invalid API key"));
    }

    @Test
    void revokedKeyIs401() throws Exception{
        givenKey(
                new VirtualKey(
                        1,
                        1,
                        false,
                        null,
                        Set.of(),
                        100,
                        100_000,
                        1_000_000,
                        0
                )
        );
        callWithKey()
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.message").value("This API key has been revoked"));
    }

    @Test
    void expiredKeyIs401() throws Exception{
        givenKey(
                new VirtualKey(
                        1,
                        1,
                        true,
                        OffsetDateTime.now().minusHours(1),
                        Set.of(),
                        100,
                        100_000,
                        1_000_000,
                        0
                )
        );
        callWithKey()
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.message").value("This API key has expired"));
    }

    @Test
    void modelOutsideAllowlistIs403() throws Exception{
        givenKey(
                new VirtualKey(
                        1,
                        1,
                        true,
                        null,
                        Set.of("qwen2.5:0.5b"),
                        100,
                        100_000,
                        1_000_000,
                        0
                )
        );
        callWithKey()
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.type").value("model_not_allowed"));
        verifyNoInteractions(modelRegistry);
    }

    @Test
    void validKeyReachesProvider() throws Exception{
        givenKey(
                new VirtualKey(
                        1,
                        1,
                        true,
                        null,
                        Set.of(),
                        100,
                        100_000,
                        1_000_000,
                        0
                )
        );
        LlmProvider llmProvider = mock(LlmProvider.class);
        when(llmProvider.chat(any()))
                .thenReturn(
                        new ChatResponse(
                                "id-1",
                                "chat.completion",
                                0L,
                                "llama3.2:1b",
                                List.of(),
                                null
                        )
                );
        when(modelRegistry.routes("llama3.2:1b"))
                .thenReturn(
                        List.of(
                                new Route(
                                        1,
                                        "llama3.2:1b",
                                        1,
                                        "ollama",
                                        "llama3.2:1b",
                                        1,
                                        llmProvider
                                )
                        )
                );
        when(rateLimiter.check(any(), anyLong()))
                .thenReturn(new RateLimitStatus(
                        100,
                        100_000,
                        99,
                        99_000,
                        60
                ));
        callWithKey()
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("llama3.2:1b"))
                .andExpect(header().string("x-ratelimit-remaining-requests", "99"));
    }

    @Test
    void zeroMaxTokensIs400() throws Exception{
        givenKey(
                new VirtualKey(
                        1,
                        1,
                        true,
                        null,
                        Set.of(),
                        100,
                        100_000,
                        1_000_000,
                        0
                )
        );
        mvc.perform(
                post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + RAW_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model": "llama3.2:1b",
                                "messages": [{"role": "user", "content": "hi"}],
                                "max_tokens": 0}
                                """)
        )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.message").value(containsString("maxTokens")));
        verifyNoInteractions(modelRegistry);
    }

    @Test
    void rateLimitedIs429WithRetryAfter() throws Exception{
        givenKey(new VirtualKey(
                1,
                1,
                true,
                null,
                Set.of(),
                100,
                100_000,
                1_000_000,
                0
        ));
        when(modelRegistry.routes("llama3.2:1b"))
                .thenReturn(
                        List.of(
                                new Route(
                                        1,
                                        "llama3.2:1b",
                                        1,
                                        "ollama",
                                        "llama3.2:1b",
                                        1,
                                        mock(LlmProvider.class)
                                )
                        )
                );

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "42");
        when(rateLimiter.check(any(), anyLong()))
                .thenThrow(new GatewayException(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "rate_limit_exceeded",
                        "Rate limit reached",
                        headers
                ));
        callWithKey()
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After","42"))
                .andExpect(jsonPath("$.error.type").value("rate_limit_exceeded"));
    }

    private void givenKey(VirtualKey virtualKey){
        when(virtualKeyService.findByRawKey(RAW_KEY)).thenReturn(Optional.of(virtualKey));
    }

    private ResultActions callWithKey() throws Exception{
        return mvc.perform(
                post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + RAW_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
        );
    }
}
