package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.ErrorResponse;
import dev.llmux.budget.BudgetService;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.TokenCounter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

@Component
public class StreamRelay {

    private static final Logger log = LoggerFactory.getLogger(StreamRelay.class);

    private final ChatService chatService;
    private final ExecutorService streamExecutor;
    private final JsonMapper jsonMapper;
    private final Duration streamTimeout;
    private final TokenCounter tokenCounter;

    public StreamRelay(
            ChatService chatService,
            ExecutorService streamExecutor,
            JsonMapper jsonMapper,
            TokenCounter tokenCounter,
            @Value("${llmux.stream-timeout}") Duration streamTimeout,
            @Value("${llmux.reservation-ttl}") Duration reservationTtl
    ){
        // Fail at startup: if the hold expired mid-stream, someone else could spend that money
        if(streamTimeout.compareTo(reservationTtl) >= 0){
            throw new IllegalStateException(
                    "llmux.stream-timeout (" + streamTimeout
                    + ") must be shorter than llmux.reservation-ttl (" + reservationTtl + ")"
            );
        }
        this.chatService = chatService;
        this.streamExecutor = streamExecutor;
        this.jsonMapper = jsonMapper;
        this.tokenCounter = tokenCounter;
        this.streamTimeout = streamTimeout;
    }

    public ResponseEntity<SseEmitter> stream(VirtualKey virtualKey, ChatRequest incoming){
        // Every check runs here, on the request thread, so a 400/402/403/429 is still a normal response
        PreparedCall preparedCall = chatService.prepare(virtualKey, incoming);

        SseEmitter emitter = new SseEmitter(streamTimeout.toMillis());
        Map<String, String> mdc = MDC.getCopyOfContextMap();    // MDC is per thread: hand the request id over

        try{
            streamExecutor.execute(() -> {
                if(mdc != null){
                    MDC.setContextMap(mdc);
                }
                try{
                    relay(preparedCall, emitter);
                }finally {
                    MDC.clear();
                }
            });
        } catch(RejectedExecutionException ex){
            // Shutting down: the stream never starts, so give the hold back
            chatService.release(preparedCall);
            throw ex;
        }
        return ResponseEntity.ok()
                .headers(preparedCall.rateLimits().toHeaders())
                // A lower bound on streams: the hold is still at its worst case when headers go out
                .header(BudgetService.REMAINING_HEADER, String.valueOf(
                        preparedCall.reservation().remainingMicros()
                ))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .header("X-Accel-Buffering", "no")     // tells nginx to pass each event straight on
                .body(emitter);
    }

    private void relay(PreparedCall preparedCall, SseEmitter emitter){
        StreamState streamState = new StreamState(
                jsonMapper,
                preparedCall.request().model(),
                preparedCall.request().clientWantsUsage()
        );
        try{
            preparedCall
                    .route()
                    .provider()
                    .stream(
                            preparedCall.upstreamRequest(),
                            payload -> {
                                String chunk = streamState.process(payload);
                                if(chunk != null){
                                    send(emitter, chunk);
                                }
                            }
                    );
        } catch(RuntimeException ex){
            chatService.release(preparedCall);
            log.warn("Stream from {} failed: {}", preparedCall.route().providerCode(), ex.toString());
            sendError(emitter);
            return;
        }
        // The provider's usage if it sent any, otherwise our own count of what was streamed
        Usage usage = streamState.usage();
        if(usage == null){
            usage = tokenCounter.count(preparedCall.request(), streamState.completionText());
            log.warn(
                    "No usage from {}; charging a counted {} prompt + {} completion tokens",
                    preparedCall.route().providerCode(),
                    usage.promptTokens(),
                    usage.completionTokens()
            );
        }
        chatService.settle(preparedCall, usage);
        finish(emitter);
    }

    /** Forwards one chunk. A failed write means the client has gone. */
    private static void send(SseEmitter emitter, String payload){
        try{
            emitter.send(SseEmitter.event().data(payload));
        } catch(IOException ex){
            // Unchecked, so it escapes the provider's read loop, which closes the upstream connection
            throw new UncheckedIOException(ex);
        }
    }

    private static void finish(SseEmitter emitter){
        try{
            emitter.send(SseEmitter.event().data("[DONE]"));        // what OpenAI clients wait for
            emitter.complete();
        } catch(IOException ex){
            // The client left after the last chunk; it's already billed
        }
    }

    private void sendError(SseEmitter emitter){
        // The 200 is already sent, so the error goes inside the stream. The OpenAI SDK raises
        // APIError on it. Generic message: provider details go to the log, not to the client.
        String body = jsonMapper.writeValueAsString(
                ErrorResponse.of(
                        "provider_error",
                        "The provider failed during the stream"
                )
        );
        try{
            emitter.send(SseEmitter.event().data(body));
            emitter.complete();
        } catch(IOException ex){
            // The client is gone too
        }
    }
}
