package dev.llmux.usage;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Reads usage events from Kafka and saves them. Runs on its own threads, never on a request. */
@Component
public class UsageConsumer {

    private final UsageLogService usageLogService;
    private final JsonMapper jsonMapper;

    public UsageConsumer(UsageLogService usageLogService, JsonMapper jsonMapper){
        this.usageLogService = usageLogService;
        this.jsonMapper = jsonMapper;
    }

    // The offset is committed only after this returns, so a crash means "again", never "lost"
    @KafkaListener(topics = UsageTopicConfig.TOPIC)
    public void onEvent(String json){
        usageLogService.save(jsonMapper.readValue(json, UsageEvent.class));
    }
}
