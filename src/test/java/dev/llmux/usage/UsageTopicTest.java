package dev.llmux.usage;

import dev.llmux.IntegrationTest;
import org.apache.kafka.clients.admin.TopicDescription;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaAdmin;

import static org.assertj.core.api.Assertions.assertThat;

public class UsageTopicTest extends IntegrationTest {

    @Autowired
    KafkaAdmin kafkaAdmin;

    @Test
    void theTopicIsCreatedAtStartup(){
        TopicDescription topicDescription = kafkaAdmin
                .describeTopics(UsageTopicConfig.TOPIC)
                .get(UsageTopicConfig.TOPIC);

        assertThat(topicDescription.partitions()).hasSize(3);
    }
}
