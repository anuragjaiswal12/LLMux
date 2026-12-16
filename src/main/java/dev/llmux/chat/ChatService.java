package dev.llmux.chat;

import dev.llmux.api.dto.ChatRequest;
import dev.llmux.api.dto.ChatResponse;
import dev.llmux.api.error.GatewayException;
import dev.llmux.key.VirtualKey;
import dev.llmux.ratelimit.RateLimiter;
import dev.llmux.ratelimit.TokenEstimator;
import dev.llmux.routing.ModelRegistry;
import dev.llmux.routing.Route;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class ChatService {

    private final ModelRegistry registry;
    private final TokenEstimator tokenEstimator;
    private final RateLimiter rateLimiter;

    public ChatService(ModelRegistry registry, TokenEstimator tokenEstimator, RateLimiter rateLimiter){
        this.registry = registry;
        this.tokenEstimator = tokenEstimator;
        this.rateLimiter = rateLimiter;
    }

    public ChatResponse chat(VirtualKey virtualKey, ChatRequest request){
        if(!virtualKey.allows(request.model())){
            throw new GatewayException(
                    HttpStatus.FORBIDDEN,
                    "model_not_allowed",
                    "This key is not allowed to use the model '" + request.model() + "'"
            );
        }
        List<Route> routes = registry.routes(request.model());
        if (routes.isEmpty()){
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "model_not_found",
                    "The model '" + request.model() + "' does not exist or has no active provider"
            );
        }

        this.rateLimiter.check(virtualKey, tokenEstimator.estimate(request));

        Route route = routes.getFirst();

        ChatResponse response = route.provider().chat(request.withModel(route.providerModelName()));
        return response.withModel(request.model());
    }
}
