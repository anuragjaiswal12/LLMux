package dev.llmux.routing;

import dev.llmux.provider.LlmProvider;
import dev.llmux.provider.ProviderFactory;
import dev.llmux.provider.ProviderRow;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class ModelRegistry {

    private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);

    private static final String ROUTES_SQL = """
            SELECT m.id AS model_id, m.name AS model_name, r.provider_model_name, r.priority,
                   p.id AS provider_id, p.code AS provider_code,
                   p.config::text AS config_json, p.encrypted_secret
            FROM model_routes r
            JOIN models m    ON m.id = r.model_id
            JOIN providers p ON p.id = r.provider_id
            WHERE r.is_active AND m.is_active AND p.is_active
            ORDER BY m.name, r.priority
            """;

    // Newest row per (provider, model) that is already in effect
    private static final String PRICES_SQL = """
            SELECT DISTINCT ON (provider_id, model_id)
                   provider_id, model_id, input_micros_per_million, output_micros_per_million
            FROM pricing
            WHERE effective_from <= now()
            ORDER BY provider_id, model_id, effective_from DESC
            """;

    // Primitives: these columns are NOT NULL, so a null should fail at mapping time
    private record RouteRow(
            long modelId,
            String modelName,
            String providerModelName,
            int priority,
            long providerId,
            String providerCode,
            String configJson,
            String encryptedSecret
    ) {}

    private record PriceRow(
            long providerId,
            long modelId,
            long inputMicrosPerMillion,
            long outputMicrosPerMillion
    ) {}

    // Everything a request needs, swapped as one unit
    private record Snapshot(
            Map<String, List<Route>> routesByModel,
            Map<String, Price> prices
    ) {}

    private final JdbcClient jdbc;
    private final ProviderFactory providerFactory;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());

    public ModelRegistry(JdbcClient jdbc, ProviderFactory providerFactory) {
        this.jdbc = jdbc;
        this.providerFactory = providerFactory;
    }

    // Startup: no catch, so a broken query stops the app (and fails contextLoads)
    @PostConstruct
    void init() {
        snapshot = loadSnapshot();
    }

    // Every 30 s: a failure keeps the last good snapshot
    @Scheduled(fixedDelayString = "${llmux.registry-reload}", initialDelayString = "${llmux.registry-reload}")
    public void reload() {
        try {
            snapshot = loadSnapshot();
        } catch (RuntimeException ex) {
            log.error("Registry reload failed; keeping previous snapshot", ex);
        }
    }

    private Snapshot loadSnapshot() {
        Map<Long, LlmProvider> adapters = new HashMap<>();
        Map<String, List<Route>> routes = new HashMap<>();

        List<RouteRow> routeRows = jdbc.sql(ROUTES_SQL).query(RouteRow.class).list();
        for (RouteRow row : routeRows) {
            LlmProvider adapter = adapters.get(row.providerId());
            if (adapter == null) {
                try {
                    adapter = providerFactory.create(new ProviderRow(
                            row.providerId(),
                            row.providerCode(),
                            row.configJson(),
                            row.encryptedSecret()
                    ));
                    adapters.put(row.providerId(), adapter);
                } catch (RuntimeException ex) {
                    // One bad provider row shouldn't take down every other route
                    log.warn("Skipping route {} -> {}: {}", row.modelName(), row.providerCode(), ex.getMessage());
                    continue;
                }
            }
            routes.computeIfAbsent(row.modelName(), k -> new ArrayList<>())
                    .add(new Route(
                            row.modelId(),
                            row.modelName(),
                            row.providerId(),
                            row.providerCode(),
                            row.providerModelName(),
                            row.priority(),
                            adapter
                    ));
        }

        Map<String, Price> prices = new HashMap<>();
        List<PriceRow> priceRows = jdbc.sql(PRICES_SQL).query(PriceRow.class).list();
        for (PriceRow row : priceRows) {
            prices.put(
                    priceKey(row.providerId(), row.modelId()),
                    new Price(row.inputMicrosPerMillion(), row.outputMicrosPerMillion())
            );
        }

        routes.replaceAll((model, list) -> List.copyOf(list));
        log.debug("Registry loaded: {} models, {} prices", routes.size(), prices.size());
        return new Snapshot(Map.copyOf(routes), Map.copyOf(prices));
    }

    /** Active routes in priority order; empty if the model is unknown or has no active provider. */
    public List<Route> routes(String modelName) {
        return snapshot.routesByModel().getOrDefault(modelName, List.of());
    }

    public Optional<Price> currentPrice(long providerId, long modelId) {
        return Optional.ofNullable(snapshot.prices().get(priceKey(providerId, modelId)));
    }

    private static String priceKey(long providerId, long modelId) {
        return providerId + ":" + modelId;
    }
}