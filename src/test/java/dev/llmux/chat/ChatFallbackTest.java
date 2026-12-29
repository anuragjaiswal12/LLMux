package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.dto.Message;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.GatewayException;
import dev.llmux.budget.BudgetService;
import dev.llmux.budget.CostCalculator;
import dev.llmux.budget.Reservation;
import dev.llmux.key.VirtualKey;
import dev.llmux.provider.LlmProvider;
import dev.llmux.provider.ProviderException;
import dev.llmux.provider.ProviderException.Kind;
import dev.llmux.provider.ProviderGuard;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Price;
import dev.llmux.routing.Route;
import dev.llmux.usage.UsageEvent;
import dev.llmux.usage.UsagePublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

public class ChatFallbackTest {

    private static final Price CHEAP = new Price(1_000_000, 2_000_000);     // 1 and 2 micros per token
    private static final Price DEAR = new Price(3_000_000, 6_000_000);      // 3 and 6 micros per token
    private static final Reservation HOLD = new Reservation(
            1,
            "r-1",
            5_000,
            10_000
    );
    private static final VirtualKey VIRTUAL_KEY = new VirtualKey(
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
    private static final ChatRequest CHAT_REQUEST = new ChatRequest(
            "m",
            List.of(
                    new Message("user", "hi")
            ),
            null,
            100,
            null,
            null
    );
    private final ProviderGuard providerGuard = new ProviderGuard(
            2,
            Duration.ofMillis(1),
            Duration.ofSeconds(10),
            5,
            50,
            Duration.ofSeconds(30)
    );
    private final ModelRegistry registry = mock(ModelRegistry.class);
    private final RateLimiter rateLimiter = mock(RateLimiter.class);
    private final BudgetService budgetService = mock(BudgetService.class);
    private final UsagePublisher usagePublisher = mock(UsagePublisher.class);
    private final TokenEstimator tokenEstimator = new TokenEstimator();
    private final CostCalculator costCalculator = new CostCalculator(tokenEstimator);

    private final LlmProvider first = mock(LlmProvider.class);
    private final LlmProvider second = mock(LlmProvider.class);

    @BeforeEach
    void setUp(){
        when(registry.routes("m"))
                .thenReturn(
                        List.of(
                                new Route(
                                        1,
                                        "m",
                                        1,
                                        "first",
                                        "m-first",
                                        1,
                                        first
                                ),
                                new Route(
                                        1,
                                        "m",
                                        2,
                                        "second",
                                        "m-second",
                                        2,
                                        second
                                )
                        )
                );
        when(registry.currentPrice(1, 1)).thenReturn(Optional.of(CHEAP));
        when(registry.currentPrice(2, 1)).thenReturn(Optional.of(DEAR));
        when(budgetService.reserve(any(), anyLong())).thenReturn(HOLD);
    }

    @Test
    void theNextProviderAnswersAndItsPriceIsCharged(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenReturn(answer());

        ChatResult chatResult = service(Duration.ofMinutes(2)).chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1");

        assertThat(chatResult.providerCode()).isEqualTo("second");
        // Held at the dear price even though the cheap route is first
        verify(budgetService).reserve(VIRTUAL_KEY, costCalculator.reservationCost(DEAR, CHAT_REQUEST));
        verify(budgetService).settle(eq(HOLD), eq(10L * 3 + 5L * 6), anyLong());
        verify(budgetService, never()).release(any());
    }

    @Test
    void theFirstProviderAnsweringMeansNoFallback(){
        when(first.chat(any())).thenReturn(answer());

        ChatResult chatResult = service(Duration.ofMinutes(2)).chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1");

        assertThat(chatResult.providerCode()).isEqualTo("first");
        verify(budgetService).settle(eq(HOLD), eq(10L + 5L * 2), anyLong());
        verifyNoInteractions(second);
    }

    @Test
    void aBadRequestIsNotTriedElsewhere(){
        when(first.chat(any())).thenThrow(failure(Kind.BAD_REQUEST));

        assertThatThrownBy(() ->
            service(Duration.ofMinutes(2))
                    .chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOf(ProviderException.class);

        verifyNoInteractions(second);
        verify(budgetService).release(HOLD);
    }

    @Test
    void whenEveryProviderFailsNothingIsCharged(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenThrow(failure(Kind.NEXT_ROUTE));

        assertThatThrownBy(() ->
                service(Duration.ofMinutes(2))
                        .chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOf(ProviderException.class);

        verify(budgetService).release(HOLD);
        verify(budgetService, never()).settle(any(), anyLong(), anyLong());
    }

    @Test
    void aRouteWithoutAPriceIsSkipped(){
        when(registry.currentPrice(1, 1)).thenReturn(Optional.empty());
        when(second.chat(any())).thenReturn(answer());

        assertThat(
                service(Duration.ofMinutes(2))
                        .chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
                        .providerCode()
        ).isEqualTo("second");
        verifyNoInteractions(first);
    }

    @Test
    void noNewProviderIsTriedAfterTheWindow(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));

        // Negative: the window is already over when the first provider fails
        assertThatThrownBy(() ->
                service(Duration.ofSeconds(-1))
                        .chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOf(ProviderException.class);
        verifyNoInteractions(second);
        verify(budgetService).release(HOLD);
    }

    @Test
    void whenEveryBreakerIsOpenNoProviderIsCalled(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenThrow(failure(Kind.RETRY));
        ChatService service = service(Duration.ofMinutes(2));

        for(int i = 0; i < 5; i++){
            assertThatThrownBy(() ->
                    service.chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
            ).isInstanceOf(ProviderException.class);
        }
        assertThatThrownBy(() ->
                service.chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOfSatisfying(
                ProviderException.class,
                ex -> assertThat(ex.kind()).isEqualTo(Kind.CIRCUIT_OPEN)
        );

        verify(first, times(10)).chat(any());       // 5 requests × 2 attempts; the 6th never got through
        verify(second, times(10)).chat(any());
        verify(budgetService, times(6)).release(HOLD);
    }

    @Test
    void aRealFailureIsReportedOverASkippedProvider(){
        // Five failures open the first provider's breaker; NEXT_ROUTE never opens the second's
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenThrow(failure(Kind.NEXT_ROUTE));
        ChatService chatService = service(Duration.ofMinutes(2));
        for(int i = 0; i < 5; i++){
            assertThatThrownBy(() ->
                    chatService.chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
            ).isInstanceOf(ProviderException.class);
        }

        // Now the first is skipped and the second really fails
        assertThatThrownBy(() ->
                chatService.chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOfSatisfying(
                ProviderException.class,
                ex -> assertThat(ex.kind()).isEqualTo(Kind.NEXT_ROUTE)
        );
    }

    @Test
    void anAnsweredRequestIsRecordedWithItsCost(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenReturn(answer());

        service(Duration.ofMinutes(2)).chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1");

        UsageEvent usageEvent = recordedEvent();
        assertThat(usageEvent.requestId()).isEqualTo("req-1");
        assertThat(usageEvent.status()).isEqualTo("success");
        assertThat(usageEvent.providerCode()).isEqualTo("second");
        assertThat(usageEvent.promptTokens()).isEqualTo(10);
        assertThat(usageEvent.completionTokens()).isEqualTo(5);
        assertThat(usageEvent.costMicros()).isEqualTo(10 * 3 + 5 * 6);
    }

    @Test
    void aFailedRequestIsRecordedAtNoCost(){
        when(first.chat(any())).thenThrow(failure(Kind.RETRY));
        when(second.chat(any())).thenThrow(failure(Kind.RETRY));

        assertThatThrownBy(() ->
                service(Duration.ofMinutes(2))
                        .chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOf(ProviderException.class);

        UsageEvent usageEvent = recordedEvent();
        assertThat(usageEvent.status()).isEqualTo("provider_error");
        assertThat(usageEvent.providerCode()).isNull();
        assertThat(usageEvent.costMicros()).isZero();
    }

    @Test
    void aRejectedRequestIsRecordedToo(){
        when(budgetService.reserve(any(), anyLong()))
                .thenThrow(
                        new GatewayException(
                                HttpStatus.PAYMENT_REQUIRED,
                                "insufficient_quota",
                                "Budget used up"
                        )
                );

        assertThatThrownBy(() ->
                service(Duration.ofMinutes(2)).chat(VIRTUAL_KEY, CHAT_REQUEST, "req-1")
        ).isInstanceOf(GatewayException.class);

        UsageEvent usageEvent = recordedEvent();
        assertThat(usageEvent.status()).isEqualTo("insufficient_quota");
        assertThat(usageEvent.costMicros()).isZero();
        verifyNoInteractions(first, second);
    }

    /** verify() also proves there was exactly one event. */
    private UsageEvent recordedEvent(){
        ArgumentCaptor<UsageEvent> usageEventArgumentCaptor = ArgumentCaptor.forClass(UsageEvent.class);
        verify(usagePublisher).publish(usageEventArgumentCaptor.capture());
        return usageEventArgumentCaptor.getValue();
    }

    private ChatService service(Duration fallbackWindow){
        return new ChatService(
                registry,
                tokenEstimator,
                rateLimiter,
                costCalculator,
                budgetService,
                providerGuard,
                usagePublisher,
                fallbackWindow
        );
    }

    private static ProviderException failure(Kind kind){
        return new ProviderException(kind, "failed", null);
    }

    private static ChatResponse answer(){
        return new ChatResponse(
                "id",
                "chat.completion",
                0L,
                "upstream",
                List.of(),
                new Usage(10, 5, 15)
        );
    }
}
