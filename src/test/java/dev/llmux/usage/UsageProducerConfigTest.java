package dev.llmux.usage;

import dev.llmux.IntegrationTest;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.ProducerFactory;

import static org.assertj.core.api.Assertions.assertThat;

public class UsageProducerConfigTest extends IntegrationTest {

    @Autowired
    ProducerFactory<?, ?> producerFactory;

    @Test
    void sendNeverBlocksARequestForLong(){
        // Kafka's default is 60 s: a client would wait that long whenever Kafka is down
        assertThat(producerFactory.getConfigurationProperties().get(ProducerConfig.MAX_BLOCK_MS_CONFIG))
                .hasToString("1000");
    }
}
