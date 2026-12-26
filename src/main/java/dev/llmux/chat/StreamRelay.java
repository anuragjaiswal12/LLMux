package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.Usage;
import dev.llmux.api.error.ErrorResponse;
import dev.llmux.budget.BudgetService;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.TokenCounter;
import dev.llmux.routing.PricedRoute;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;

@Component
public class StreamRelay {

    private static final Logger log = LoggerFactory.getLogger(StreamRelay.class);

    private final ChatService chatService;
    private final ExecutorService streamExecutor;
    private final JsonMapper jsonMapper;
    private final TokenCounter tokenCounter;
    private final TaskScheduler taskScheduler;
    private final Duration streamTimeout;

    public StreamRelay(
            ChatService chatService,
            ExecutorService streamExecutor,
            JsonMapper jsonMapper,
            TokenCounter tokenCounter,
            TaskScheduler taskScheduler,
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
        this.taskScheduler = taskScheduler;
        this.streamTimeout = streamTimeout;
    }

    public ResponseEntity<SseEmitter> stream(VirtualKey virtualKey, ChatRequest incoming){
        // Every check runs here, on the request thread, so a 400/402/403/429 is still a normal response
        PreparedCall preparedCall = chatService.prepare(virtualKey, incoming);

        // No SseEmitter timeout (-1): Spring marks the emitter completed before it calls onTimeout,
        // so a timeout event could never be sent from there. Our own deadline below replaces it.
        SseEmitter emitter = new SseEmitter(-1L);
        StreamStopper streamStopper = new StreamStopper();
        Map<String, String> mdc = MDC.getCopyOfContextMap();    // MDC is per thread: hand the request id over

        try{
            streamStopper.attach(
                streamExecutor.submit(() -> {
                    if(mdc != null){
                        MDC.setContextMap(mdc);
                    }
                    try{
                        relay(preparedCall, emitter, streamStopper);
                    } catch(RuntimeException ex){
                        // submit() keeps a task's exception in its Future, which nobody reads: log it here.
                        // And end the stream: with no emitter timeout, nothing else would.
                        log.error("Stream crashed", ex);
                        end(emitter, error("api_error", "The stream failed inside LLMux"));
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

        // The deadline only stops the stream thread. That thread still bills and sends the timeout
        // event itself, so billing and the stream's ending each happen in exactly one place.
        ScheduledFuture<?> deadline = taskScheduler.schedule(streamStopper::timeOut, Instant.now().plus(streamTimeout));
        emitter.onCompletion(() -> deadline.cancel(false));         // finished in time: drop the timer
        emitter.onError(ex -> streamStopper.stop());             // the container noticed the client has gone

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
            StreamStopper streamStopper
    ){
        PricedRoute pricedRoute = preparedCall.routes().getFirst();
        StreamState streamState = new StreamState(
                jsonMapper,
                preparedCall.request().model(),
                preparedCall.request().clientWantsUsage()
        );

        RuntimeException failure = null;
        try{
            pricedRoute
                    .route()
                    .provider()
                    .stream(
                            preparedCall.upstreamRequest(pricedRoute.route()),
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
        bill(preparedCall, pricedRoute, streamState);        // exactly once, however the stream ended

        if(failure == null){
            end(emitter, "[DONE]");
        } else if(streamStopper.wasTimedOut()){
            log.warn("Stream from {} passed its {} deadline", pricedRoute.route().providerCode(), streamTimeout);
            end(emitter, error("timeout", "The stream took longer than " + streamTimeout));
        } else {
            log.warn("Stream from {} ended early: {}", pricedRoute.route().providerCode(), failure.toString());
            end(emitter, error("provider_error", "The provider failed during the stream"));
        }
    }

    /** Nothing if the provider never answered; otherwise its usage, or our count of what was streamed. */
    private void bill(PreparedCall preparedCall, PricedRoute pricedRoute, StreamState streamState){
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
            chatService.settle(preparedCall, pricedRoute, usage);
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

    /** Sends the stream's last event, [DONE] or an error, and closes it. */
    private static void end(SseEmitter emitter, String lastEvent){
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
