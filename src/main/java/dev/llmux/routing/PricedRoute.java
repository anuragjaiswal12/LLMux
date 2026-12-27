package dev.llmux.routing;

/** A route with the price that applied when the request arrived, so a reload can't change it mid-call. */
public record PricedRoute(
        Route route,
        Price price
) {
}
