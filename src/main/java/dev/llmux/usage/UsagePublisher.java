package dev.llmux.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Sends usage events to Kafka. A Kafka problem is logged, never thrown: it must not fail a chat request. */
@Component
public class UsagePublisher {

    private static final Logger log = LoggerFactory.getLogger(UsagePublisher.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final JsonMapper jsonMapper;

    public UsagePublisher(KafkaTemplate<String, String> kafkaTemplate, JsonMapper jsonMapper){
        this.kafkaTemplate = kafkaTemplate;
        this.jsonMapper = jsonMapper;
    }

    public void publish(UsageEvent usageEvent){
        String json = jsonMapper.writeValueAsString(usageEvent);
        try{
            kafkaTemplate
                    .send(UsageTopicConfig.TOPIC, String.valueOf(usageEvent.keyId()), json)
                    .whenComplete((result, ex) -> {
                        if(ex != null){
                            logLost(json, ex);          // queued, but never delivered
                        }
                    });
        } catch(RuntimeException ex){
            logLost(json, ex);      // could not even be queued
        }
    }

    /** The whole event goes into the log, so it can be put back by hand. */
    private static void logLost(String json, Throwable ex){
        log.error("Usage event not sent ({}): {}", ex.toString(), json);
    }
}
