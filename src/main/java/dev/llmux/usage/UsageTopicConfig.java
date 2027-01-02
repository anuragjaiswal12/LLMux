package dev.llmux.usage;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class UsageTopicConfig {

    /** One event per request, keyed by virtual key id. */
    public static final String TOPIC = "llmux.usage";

    /** Events that can never be saved, kept for someone to look at. */
    public static final String DEAD_LETTER_TOPIC = "llmux.usage.dlt";

    /** Created at startup if it doesn't exist. No replica count: the broker's default applies. */
    @Bean
    public NewTopic usageTopic(){
        return TopicBuilder.name(TOPIC).partitions(3).build();
    }

    @Bean
    public NewTopic usageDeadLetterTopic(){
        return TopicBuilder.name(DEAD_LETTER_TOPIC).partitions(1).build();
    }
}
