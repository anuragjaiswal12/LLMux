package dev.llmux.api;

import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import dev.llmux.budget.CostCalculator;
import dev.llmux.budget.Reservation;
import dev.llmux.chat.ChatService;
import dev.llmux.chat.StreamRelay;
import dev.llmux.key.VirtualKey;
import dev.llmux.key.VirtualKeyService;
import dev.llmux.provider.LlmProvider;
import dev.llmux.provider.ProviderException;
import dev.llmux.provider.ProviderGuard;
import dev.llmux.ratelimit.RateLimitStatus;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Price;
import dev.llmux.routing.Route;
import dev.llmux.usage.UsagePublisher;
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

import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Import({ChatService.class, TokenEstimator.class, CostCalculator.class, ProviderGuard.class})      // the real service, so the allowlist check is tested too, real estimator: plain logic
@WebMvcTest(ChatController.class)
public class ChatAuthTest {

    private static final String RAW_KEY = "sk-llmux-test";
    private static final String BODY = """
            {"model": "llama3.2:1b", "messages": [{"role": "user", "content": "hi"}]}
            """;
    private static final Price PRICE = new Price(100_000, 200_000);
    private static final Reservation RESERVATION = new Reservation(1, "r-1", 500, 10_000);

    @Autowired
    MockMvc mvc;

    @MockitoBean
    VirtualKeyService virtualKeyService;
    @MockitoBean
    RateLimiter rateLimiter;    // needs Redis, so mock it; the mock's check() does nothing
    @MockitoBean
    ModelRegistry modelRegistry;
    @MockitoBean
    BudgetService budgetService;    // needs Redis, so mock it
    @MockitoBean
    StreamRelay streamRelay;
    @MockitoBean
    UsagePublisher usagePublisher;  // needs Kafka, so mock it

    @Test
    void missingKeyIs401() throws Exception{
        mvc.perform(
                post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY)
        )
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("x-request-id"))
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
        givenKey(activeKey());
        givenRoute(providerReturning(null));
        givenRateLimitPasses();
        when(budgetService.reserve(any(), anyLong())).thenReturn(RESERVATION);
        when(budgetService.settle(any(), anyLong(), anyLong())).thenReturn(12_345L);

        callWithKey()
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("llama3.2:1b"))
                .andExpect(header().string("x-ratelimit-remaining-requests", "99"))
                .andExpect(header().string("x-llmux-budget-remaining", "12345"))
                .andExpect(header().string("x-llmux-provider", "ollama"))
                .andExpect(header().exists("x-request-id"));

        // No usage in the response: charge the whole hold
        verify(budgetService).settle(RESERVATION, 500, 0);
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
        givenKey(activeKey());
        givenRoute(mock(LlmProvider.class));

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

    @Test
    void settlesTheRealCostFromUsage() throws Exception{
        givenKey(activeKey());
        givenRoute(providerReturning(new Usage(10, 5, 15)));
        givenRateLimitPasses();
        when(budgetService.reserve(any(), anyLong())).thenReturn(RESERVATION);

        callWithKey().andExpect(status().isOk());

        // 10 × 100,000 + 5 × 200,000 = 2,000,000 → 2 micros. BudgetServiceTest covers the TPM correction.
        verify(budgetService).settle(eq(RESERVATION), eq(2L), anyLong());
    }

    @Test
    void providerFailureReleasesTheReservation() throws Exception{
        // A GatewayException so MockMvc gets a response; real RestClient errors are plain
        // RuntimeExceptions, which the same catch handles
        LlmProvider failing = mock(LlmProvider.class);
        when(failing.chat(any()))
                .thenThrow(new ProviderException(
                        ProviderException.Kind.RETRY,
                        "http://internal-host refused",
                        null
                ));
        givenKey(activeKey());
        givenRoute(failing);
        givenRateLimitPasses();
        when(budgetService.reserve(any(), anyLong())).thenReturn(RESERVATION);

        callWithKey()
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.type").value("provider_error"))
                .andExpect(content().string(not(containsString("internal-host"))));

        verify(budgetService).release(RESERVATION);
        verify(budgetService, never()).settle(any(), anyLong(), anyLong());
    }

    @Test
    void aRequestTheProviderRejectsIs400WithItsReason() throws Exception{
        LlmProvider rejecting = mock(LlmProvider.class);
        when(rejecting.chat(any()))
                .thenThrow(new ProviderException(ProviderException.Kind.BAD_REQUEST, "context too long", null));
        givenKey(activeKey());
        givenRoute(rejecting);
        givenRateLimitPasses();
        when(budgetService.reserve(any(), anyLong())).thenReturn(RESERVATION);

        callWithKey()
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.message").value(containsString("context too long")));
        verify(budgetService).release(RESERVATION);
    }

    @Test
    void outOfBudgetIs402AndTheProviderIsNeverCalled() throws Exception{
        LlmProvider provider = mock(LlmProvider.class);
        givenKey(activeKey());
        givenRoute(provider);
        givenRateLimitPasses();
        when(budgetService.reserve(any(), anyLong()))
                .thenThrow(new GatewayException(
                        HttpStatus.PAYMENT_REQUIRED,
                        "insufficient_quota",
                        "Budget used up"
                ));

        callWithKey()
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error.type").value("insufficient_quota"));

        verifyNoInteractions(provider);
    }

    @Test
    void missingPriceIs500AndNothingIsCountedOrReserved() throws Exception{
        givenKey(activeKey());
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
        // No currentPrice stub: a Mockito mock returns Optional.empty() for Optional methods

        callWithKey()
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error.type").value("pricing_not_configured"));
        verifyNoInteractions(rateLimiter, budgetService);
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

    private static VirtualKey activeKey(){
        return new VirtualKey(
                1,
                1,
                true,
                null,
                Set.of(),
                100,
                100_000,
                1_000_000,
                0
        );
    }

    private void givenRoute(LlmProvider provider){
        when(modelRegistry.routes("llama3.2:1b"))
                .thenReturn(List.of(
                        new Route(
                                1,
                                "llama3.2:1b",
                                1,
                                "ollama",
                                "llama3.2:1b",
                                1,
                                provider
                        )
                ));
        when(modelRegistry.currentPrice(1,1))
                .thenReturn(Optional.of(PRICE));
    }

    private void givenRateLimitPasses(){
        when(rateLimiter.check(any(), anyLong()))
                .thenReturn(new RateLimitStatus(
                        100,
                        100_000,
                        99,
                        99_000,
                        60
                ));
    }

    private static LlmProvider providerReturning(Usage usage){
        LlmProvider provider = mock(LlmProvider.class);
        when(provider.chat(any()))
                .thenReturn(new ChatResponse(
                        "id-1",
                        "chat.completion",
                        0L,
                        "llama3.2:1b",
                        List.of(),
                        usage
                ));
        return provider;
    }
}
