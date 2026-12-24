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
import java.util.concurrent.atomic.AtomicBoolean;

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

        SseEmitter emitter = new SseEmitter(streamTimeout.toMillis());      // total stream time, not idle time
        AtomicBoolean ended = new AtomicBoolean();      // the client gets exactly one ending: [DONE] or an error
        StreamStopper streamStopper = new StreamStopper();
        Map<String, String> mdc = MDC.getCopyOfContextMap();    // MDC is per thread: hand the request id over

        try{
            streamStopper.attach(
                streamExecutor.submit(() -> {
                    if(mdc != null){
                        MDC.setContextMap(mdc);
                    }
                    try{
                        relay(preparedCall, emitter, ended, streamStopper);
                    } catch(RuntimeException ex){
                        // submit() keeps a task's exception in its Future, which nobody reads: log it here
                        log.error("Stream crashed", ex);
                    } finally {
                        MDC.clear();
                    }
                })
            );
        } catch(RejectedExecutionException ex){
            // Shutting down: the stream never starts, so give the hold back
            chatService.release(preparedCall);
            throw ex;
        }

        // These only stop the stream thread. Billing stays on that thread, so it runs exactly once.
        emitter.onTimeout(() -> {
            end(emitter, ended, error("timeout", "The stream took longer than " + streamTimeout));
            streamStopper.stop();
        });

        emitter.onError(ex -> streamStopper.stop());        // the container noticed the client has gone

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

    private void relay(
            PreparedCall preparedCall,
            SseEmitter emitter,
            AtomicBoolean ended,
            StreamStopper streamStopper
    ){
        StreamState streamState = new StreamState(
                jsonMapper,
                preparedCall.request().model(),
                preparedCall.request().clientWantsUsage()
        );

        RuntimeException failure = null;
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
            // A provider error, a failed send (client gone), or a stop from the timeout or disconnect callback
            failure = ex;
        }

        streamStopper.startBilling();
        bill(preparedCall, streamState);        // exactly once, however the stream ended

        if(failure == null){
            end(emitter, ended, "[DONE]");
        } else {
            log.warn("Stream from {} ended early: {}", preparedCall.route().providerCode(), failure.toString());
            end(emitter, ended, error("provider_error", "The provider failed during the stream"));
        }
    }

    /** Nothing if the provider never answered; otherwise its usage, or our count of what was streamed. */
    private void bill(PreparedCall preparedCall, StreamState streamState){
        try{
            if(!streamState.started()){
                // Refused, an error status, or stopped before the first chunk: nothing was streamed
                chatService.release(preparedCall);
                return;
            }
            Usage usage = streamState.usage();

            if(usage == null){
                // No final chunk: the provider doesn't send one, or the stream ended early
                usage = tokenCounter.count(preparedCall.request(), streamState.completionText());
                log.info(
                        "Charging a counted {} prompt + {} completion tokens",
                        usage.promptTokens(),
                        usage.completionTokens()
                );
            }
            chatService.settle(preparedCall, usage);
        } catch(RuntimeException ex){
            // Redis unreachable: the hold is released when its TTL passes, and this stream goes uncharged
            log.error("Could not bill reservation {}: {}", preparedCall.reservation().id(), ex.toString());
        }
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

    /** The stream's one ending. Whoever calls first wins; later calls do nothing. */
    private static void end(SseEmitter emitter, AtomicBoolean ended, String lastEvent){
        if(!ended.compareAndSet(false, true)){
            return;
        }
        try{
            emitter.send(SseEmitter.event().data(lastEvent));
            emitter.complete();
        } catch(IOException | IllegalStateException ex){
            // The client is gone, or the container has already closed the response
        }
    }

    /** The OpenAI SDK raises APIError on this. Generic message: provider details go to the log. */
    private String error(String type, String message){
        return jsonMapper.writeValueAsString(ErrorResponse.of(type, message));
    }
}
