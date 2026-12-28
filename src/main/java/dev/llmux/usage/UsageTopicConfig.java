package dev.llmux.usage;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class UsageTopicConfig {

    /** One event per request, keyed by virtual key id. */
    public static final String TOPIC = "llmux.usage";

    /** Created at startup if it doesn't exist. No replica count: the broker's default applies. */
    @Bean
    public NewTopic usageTopic(){
        return TopicBuilder.name(TOPIC).partitions(3).build();
    }
}
